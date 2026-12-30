package com.mimi.assistant.voice

import android.os.Handler
import android.os.Looper
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.data.VoiceState

/**
 * Full-duplex hands-free voice loop:
 * listen -> transcribe -> handle input (route / Gemma 2B) -> speak Tamil reply -> optionally re-listen.
 * Uses echo suppression by waiting for TTS onDone before re-opening the microphone.
 */
class ConversationManager(
    private val stt: OfflineSttEngine,
    private val tts: OfflineTtsEngine,
    private val prefs: MimiPrefs
) {

    interface Callbacks {
        fun onVoiceStateChanged(state: VoiceState)
        fun onRmsChanged(rmsdB: Float)
        fun onPartialTranscript(text: String)
        fun onUserSpoken(text: String)
        fun onVoiceError(message: String)
        fun canSpeakNow(): Boolean
        fun onWakeWordPauseRequested(paused: Boolean)
    }

    private val handler = Handler(Looper.getMainLooper())
    private var callbacks: Callbacks? = null
    private var loopActive = false
    private var currentState: VoiceState = VoiceState.IDLE

    fun setCallbacks(cb: Callbacks?) {
        callbacks = cb
    }

    fun getState(): VoiceState = currentState

    private fun setState(state: VoiceState) {
        currentState = state
        handler.post { callbacks?.onVoiceStateChanged(state) }
    }

    fun startListeningOnce(continuous: Boolean = prefs.handsFreeLoopEnabled) {
        loopActive = continuous
        runCatching { tts.stop() }
        callbacks?.onWakeWordPauseRequested(true)
        setState(VoiceState.LISTENING)
        try {
            stt.startListening(createListener())
        } catch (t: Throwable) {
            callbacks?.onVoiceError("மைக் ஆரம்பிக்க முடியல: ${t.message}")
            setState(VoiceState.IDLE)
            callbacks?.onWakeWordPauseRequested(false)
        }
    }

    private fun createListener(): OfflineSttEngine.Listener {
        return object : OfflineSttEngine.Listener {
            override fun onReady() {
                setState(VoiceState.LISTENING)
            }

            override fun onRmsChanged(rmsdB: Float) {
                callbacks?.onRmsChanged(rmsdB)
            }

            override fun onPartialResult(text: String) {
                callbacks?.onPartialTranscript(text)
            }

            override fun onFinalResult(text: String) {
                setState(VoiceState.THINKING)
                callbacks?.onUserSpoken(text)
            }

            override fun onError(errorMessage: String, code: Int) {
                callbacks?.onVoiceError(errorMessage)
                setState(VoiceState.IDLE)
                callbacks?.onWakeWordPauseRequested(false)
            }
        }
    }

    fun speakReply(
        reply: String,
        allowFollowUpListen: Boolean = true,
        onComplete: (() -> Unit)? = null
    ) {
        val canSpeak = callbacks?.canSpeakNow() ?: true
        if (!canSpeak) {
            setState(VoiceState.IDLE)
            callbacks?.onWakeWordPauseRequested(false)
            onComplete?.invoke()
            return
        }

        tts.speak(
            text = reply,
            flush = true,
            onStart = {
                setState(VoiceState.SPEAKING)
            },
            onDone = {
                setState(VoiceState.IDLE)
                onComplete?.invoke()
                if (allowFollowUpListen && loopActive && prefs.masterEnabled) {
                    // Brief pause after TTS finishes to prevent mic picking up speaker tail
                    handler.postDelayed({
                        if (loopActive && prefs.masterEnabled) {
                            startListeningOnce(continuous = true)
                        }
                    }, 350L)
                } else {
                    callbacks?.onWakeWordPauseRequested(false)
                }
            }
        )
    }

    fun stopAll() {
        loopActive = false
        stt.stopListening()
        tts.stop()
        setState(VoiceState.IDLE)
        callbacks?.onWakeWordPauseRequested(false)
    }

    fun isLoopActive(): Boolean = loopActive
}
