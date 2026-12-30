package com.mimi.assistant.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import com.mimi.assistant.core.LlamaLog
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.data.TtsStatus
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Offline-first Text-to-Speech engine (Tamil-first).
 * - Selects offline voices (!voice.isNetworkConnectionRequired), preferring ta-IN / ta.
 * - Requests audio focus for every utterance and abandons it when done.
 * - Tracks per-utterance callbacks so queued reminders never steal a conversation callback.
 * - Honours the "Speak even in Silent mode" override with accessibility audio usage.
 */
class OfflineTtsEngine(
    private val context: Context,
    private val prefs: MimiPrefs
) : TextToSpeech.OnInitListener {

    companion object {
        private const val TAG = "OfflineTtsEngine"
        private val TAMIL_INDIA = Locale("ta", "IN")
        private val TAMIL_GENERIC = Locale("ta")
        private const val UTTERANCE_TIMEOUT_MS = 90_000L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var tts: TextToSpeech? = null
    private var initialized = false
    private var hasOfflineTamil = false
    private var activeVoiceName = ""
    private val pendingDone = ConcurrentHashMap<String, () -> Unit>()
    private val pendingStart = ConcurrentHashMap<String, () -> Unit>()
    private var pendingCallbacks = mutableListOf<(TtsStatus) -> Unit>()
    private var focusRequest: AudioFocusRequest? = null
    private var hasAudioFocus = false
    private val watchdog = Runnable {
        // Never leave the voice loop stuck in SPEAKING if the TTS engine silently drops onDone.
        val stale = pendingDone.keys.toList()
        if (stale.isNotEmpty() && !isSpeaking()) {
            stale.forEach { id ->
                val cb = pendingDone.remove(id)
                pendingStart.remove(id)
                cb?.invoke()
            }
        }
    }

    init {
        initEngine()
    }

    private fun initEngine() {
        runCatching {
            tts = TextToSpeech(context.applicationContext, this)
        }.onFailure {
            Log.e(TAG, "TTS creation failed: ${it.message}")
            LlamaLog.add(TAG, "TTS creation failed: ${it.message}")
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
                if (utteranceId == null) return
                val cb = pendingStart.remove(utteranceId)
                mainHandler.post { cb?.invoke() }
            }

            override fun onDone(utteranceId: String?) {
                finishUtterance(utteranceId)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                finishUtterance(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                Log.w(TAG, "TTS utterance error $errorCode for $utteranceId")
                finishUtterance(utteranceId)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                finishUtterance(utteranceId)
            }
        })

        applyPreferredVoiceAndSettings()
        notifyStatusCallbacks()
    }

    private fun finishUtterance(utteranceId: String?) {
        val id = utteranceId ?: return
        val cb = pendingDone.remove(id)
        pendingStart.remove(id)
        mainHandler.post {
            cb?.invoke()
            if (pendingDone.isEmpty()) {
                mainHandler.removeCallbacks(watchdog)
                abandonFocusIfIdle()
            }
        }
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

        runCatching {
            engine.setSpeechRate(prefs.ttsRate)
            engine.setPitch(prefs.ttsPitch)

            // Prefer accessibility usage when the user asked to speak even in silent mode.
            val attrs = AudioAttributes.Builder()
                .setUsage(
                    if (prefs.speakEvenInSilent) AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                    else AudioAttributes.USAGE_MEDIA
                )
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            engine.setAudioAttributes(attrs)
        }

        val offlineTamilVoices = getAvailableOfflineTamilVoices()
        val savedName = prefs.ttsVoiceName
        val chosen = offlineTamilVoices.firstOrNull { it.name == savedName }
            ?: offlineTamilVoices.firstOrNull { it.locale.country.equals("IN", ignoreCase = true) }
            ?: offlineTamilVoices.firstOrNull()

        if (chosen != null) {
            runCatching {
                engine.voice = chosen
                hasOfflineTamil = true
                activeVoiceName = chosen.name
            }.onFailure {
                Log.w(TAG, "Voice apply failed: ${it.message}")
                hasOfflineTamil = false
            }
            Log.i(TAG, "Selected offline Tamil voice: ${chosen.name} (${chosen.locale})")
        } else {
            val langResult = runCatching { engine.isLanguageAvailable(TAMIL_INDIA) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (langResult >= TextToSpeech.LANG_AVAILABLE) {
                runCatching { engine.language = TAMIL_INDIA }
            } else if (runCatching { engine.isLanguageAvailable(TAMIL_GENERIC) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED) >= TextToSpeech.LANG_AVAILABLE) {
                runCatching { engine.language = TAMIL_GENERIC }
            }
            hasOfflineTamil = false
            activeVoiceName = runCatching { engine.voice?.name }.getOrNull() ?: "default"
            Log.w(TAG, "No offline Tamil voice pack detected; current=$activeVoiceName")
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
        mainHandler.post { copy.forEach { it(status) } }
    }

    private fun requestAudioFocus(): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(
                        if (prefs.speakEvenInSilent) AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                        else AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setWillPauseWhenDucked(false)
                    .setOnAudioFocusChangeListener { }
                    .build()
                focusRequest = req
                val res = audioManager.requestAudioFocus(req)
                hasAudioFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                val res = audioManager.requestAudioFocus(
                    null,
                    AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
                )
                hasAudioFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
            hasAudioFocus
        }.getOrDefault(false)
    }

    private fun abandonFocusIfIdle() {
        if (!hasAudioFocus) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                audioManager.abandonAudioFocus(null)
            }
        }
        hasAudioFocus = false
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
            Log.w(TAG, "TTS not initialized; cannot speak")
            onDone?.invoke()
            return
        }

        runCatching {
            engine.setSpeechRate(prefs.ttsRate)
            engine.setPitch(prefs.ttsPitch)
        }
        requestAudioFocus()

        if (flush) {
            // Flushing drops queued utterances: release their callbacks so the UI never hangs.
            val staleDone = pendingDone.values.toList()
            pendingDone.clear()
            pendingStart.clear()
            if (staleDone.isNotEmpty()) {
                mainHandler.post { staleDone.forEach { runCatching { it.invoke() } } }
            }
        }

        val utteranceId = UUID.randomUUID().toString()
        if (onStart != null) pendingStart[utteranceId] = onStart
        if (onDone != null) pendingDone[utteranceId] = onDone

        val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, utteranceId)
        }
        val result = runCatching {
            engine.speak(clean, queueMode, params, utteranceId)
        }.getOrElse { t ->
            Log.e(TAG, "TTS speak exception: ${t.message}")
            TextToSpeech.ERROR
        }
        if (result != TextToSpeech.SUCCESS) {
            Log.w(TAG, "TTS speak failed with code=$result")
            pendingStart.remove(utteranceId)
            val cb = pendingDone.remove(utteranceId)
            abandonFocusIfIdle()
            mainHandler.post { cb?.invoke() }
            return
        }
        mainHandler.removeCallbacks(watchdog)
        mainHandler.postDelayed(watchdog, UTTERANCE_TIMEOUT_MS)
    }

    fun stop() {
        mainHandler.removeCallbacks(watchdog)
        pendingDone.clear()
        pendingStart.clear()
        runCatching { tts?.stop() }
        abandonFocusIfIdle()
    }

    fun isSpeaking(): Boolean = runCatching { tts?.isSpeaking == true }.getOrDefault(false)

    fun destroy() {
        stop()
        pendingCallbacks.clear()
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
