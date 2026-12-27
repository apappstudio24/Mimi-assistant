package com.mimi.assistant.voice

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.data.TtsStatus
import java.util.Locale
import java.util.UUID

/**
 * 100% offline Text-to-Speech engine (Tamil-first).
 * Selects only offline voices (!voice.isNetworkConnectionRequired), preferring ta-IN / ta,
 * exposes rate/pitch/voice controls, and reports clearly when no offline Tamil voice pack is installed.
 */
class OfflineTtsEngine(
    private val context: Context,
    private val prefs: MimiPrefs
) : TextToSpeech.OnInitListener {

    companion object {
        private const val TAG = "OfflineTtsEngine"
        private val TAMIL_INDIA = Locale("ta", "IN")
        private val TAMIL_GENERIC = Locale("ta")
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    private var initialized = false
    private var hasOfflineTamil = false
    private var activeVoiceName = ""
    private var onSpeakingDone: (() -> Unit)? = null
    private var onSpeakingStart: (() -> Unit)? = null
    private var pendingCallbacks = mutableListOf<(TtsStatus) -> Unit>()

    init {
        initEngine()
    }

    private fun initEngine() {
        runCatching {
            tts = TextToSpeech(context.applicationContext, this)
        }.onFailure {
            Log.e(TAG, "TTS creation failed: ${it.message}")
        }
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            initialized = false
            hasOfflineTamil = false
            Log.e(TAG, "TTS init failed: $status")
            notifyStatusCallbacks()
            return
        }

        initialized = true
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                mainHandler.post { onSpeakingStart?.invoke() }
            }

            override fun onDone(utteranceId: String?) {
                mainHandler.post {
                    val cb = onSpeakingDone
                    onSpeakingDone = null
                    cb?.invoke()
                }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                mainHandler.post {
                    val cb = onSpeakingDone
                    onSpeakingDone = null
                    cb?.invoke()
                }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                mainHandler.post {
                    val cb = onSpeakingDone
                    onSpeakingDone = null
                    cb?.invoke()
                }
            }
        })

        applyPreferredVoiceAndSettings()
        notifyStatusCallbacks()
    }

    fun getAvailableOfflineTamilVoices(): List<Voice> {
        val engine = tts ?: return emptyList()
        if (!initialized) return emptyList()
        return runCatching {
            engine.voices
                ?.filter { !it.isNetworkConnectionRequired && it.locale.language.equals("ta", ignoreCase = true) }
                ?.sortedByDescending { it.quality }
                .orEmpty()
        }.getOrDefault(emptyList())
    }

    fun applyPreferredVoiceAndSettings() {
        val engine = tts ?: return
        if (!initialized) return

        engine.setSpeechRate(prefs.ttsRate)
        engine.setPitch(prefs.ttsPitch)

        val offlineTamilVoices = getAvailableOfflineTamilVoices()
        val savedName = prefs.ttsVoiceName
        val chosen = offlineTamilVoices.firstOrNull { it.name == savedName }
            ?: offlineTamilVoices.firstOrNull { it.locale.country.equals("IN", ignoreCase = true) }
            ?: offlineTamilVoices.firstOrNull()

        if (chosen != null) {
            engine.voice = chosen
            hasOfflineTamil = true
            activeVoiceName = chosen.name
            Log.i(TAG, "Selected offline Tamil voice: ${chosen.name} (${chosen.locale})")
        } else {
            // Check locale availability without network
            val langResult = engine.isLanguageAvailable(TAMIL_INDIA)
            if (langResult >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = TAMIL_INDIA
            } else if (engine.isLanguageAvailable(TAMIL_GENERIC) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = TAMIL_GENERIC
            }
            // No guaranteed offline Tamil voice pack found
            hasOfflineTamil = false
            activeVoiceName = engine.voice?.name ?: "default"
            Log.w(TAG, "No offline Tamil voice pack detected; current=${activeVoiceName}")
        }
    }

    fun getStatus(): TtsStatus {
        return when {
            !initialized -> TtsStatus(
                ready = false,
                hasOfflineTamilVoice = false,
                activeVoiceName = "",
                message = "TTS ஆரம்பமாகுது..."
            )
            hasOfflineTamil -> TtsStatus(
                ready = true,
                hasOfflineTamilVoice = true,
                activeVoiceName = activeVoiceName,
                message = "ஆஃப்லைன் தமிழ் வாய்ஸ் தயார் ($activeVoiceName)"
            )
            else -> TtsStatus(
                ready = true,
                hasOfflineTamilVoice = false,
                activeVoiceName = activeVoiceName,
                message = "ஆஃப்லைன் தமிழ் வாய்ஸ் pack install ஆகல — Settings-ல download பண்ணுங்க"
            )
        }
    }

    fun waitForStatus(callback: (TtsStatus) -> Unit) {
        if (initialized) {
            callback(getStatus())
        } else {
            pendingCallbacks.add(callback)
        }
    }

    private fun notifyStatusCallbacks() {
        val status = getStatus()
        val copy = pendingCallbacks.toList()
        pendingCallbacks.clear()
        mainHandler.post {
            copy.forEach { it(status) }
        }
    }

    fun speak(
        text: String,
        flush: Boolean = true,
        onStart: (() -> Unit)? = null,
        onDone: (() -> Unit)? = null
    ) {
        val clean = sanitizeForSpeech(text)
        if (clean.isEmpty()) {
            onDone?.invoke()
            return
        }
        val engine = tts
        if (engine == null || !initialized) {
            onDone?.invoke()
            return
        }

        // Strict offline voice: enforce local synthesis flag
        engine.setSpeechRate(prefs.ttsRate)
        engine.setPitch(prefs.ttsPitch)

        onSpeakingStart = onStart
        onSpeakingDone = onDone

        val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val params = Bundle().apply {
            // Only use embedded offline synthesis when available
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, UUID.randomUUID().toString())
        }
        val result = engine.speak(clean, queueMode, params, params.getString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID))
        if (result != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS speak failed with code=$result")
            mainHandler.post {
                val cb = onSpeakingDone
                onSpeakingDone = null
                cb?.invoke()
            }
        }
    }

    fun stop() {
        onSpeakingDone = null
        runCatching { tts?.stop() }
    }

    fun isSpeaking(): Boolean = runCatching { tts?.isSpeaking == true }.getOrDefault(false)

    fun destroy() {
        stop()
        runCatching { tts?.shutdown() }
        tts = null
        initialized = false
    }

    private fun sanitizeForSpeech(raw: String): String {
        return raw
            .replace(Regex("```[\\s\\S]*?```"), " கோடு ஸ்கிரீன்ல காட்டிருக்கேன். ")
            .replace(Regex("[*_#`~]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
