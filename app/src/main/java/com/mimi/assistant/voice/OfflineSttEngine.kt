package com.mimi.assistant.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.mimi.assistant.data.SttStatus

/**
 * Offline Speech-to-Text engine (Tamil-first: ta-IN).
 * Prefers Android's on-device SpeechRecognizer on API 31+, checks RECORD_AUDIO permission,
 * and recovers from ERROR_RECOGNIZER_BUSY (12) by releasing/recreating the recognizer with backoff.
 */
class OfflineSttEngine(private val context: Context) {

    companion object {
        private const val TAG = "OfflineSttEngine"
        private const val LOCALE_TAMIL = "ta-IN"
        private const val MAX_BUSY_RETRIES = 2
    }

    interface Listener {
        fun onReady()
        fun onRmsChanged(rmsdB: Float)
        fun onPartialResult(text: String)
        fun onFinalResult(text: String)
        fun onError(errorMessage: String, code: Int)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var activeListener: Listener? = null
    private var isListening = false
    private var busyRetries = 0
    private var currentLanguageTag = LOCALE_TAMIL

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun checkStatus(): SttStatus {
        val onDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
        } else {
            false
        }
        val standardAvailable = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
        return when {
            !hasMicPermission() -> SttStatus(
                available = standardAvailable || onDevice,
                onDeviceSupported = onDevice,
                message = "Mic permission இல்ல — Settings-ல Mic permission ON பண்ணுங்க"
            )
            onDevice -> SttStatus(
                available = true,
                onDeviceSupported = true,
                message = "ஆன்-டிவைஸ் ஆஃப்லைன் STT தயார் (ta-IN) ✓"
            )
            standardAvailable -> SttStatus(
                available = true,
                onDeviceSupported = false,
                message = "Offline prefer STT available — Settings → Google → Speech → Offline speech recognition-ல Tamil (India) download பண்ணுங்க"
            )
            else -> SttStatus(
                available = false,
                onDeviceSupported = false,
                message = "Offline Tamil STT pack இல்ல — Google Speech / System speech pack install பண்ணுங்க"
            )
        }
    }

    fun startListening(listener: Listener, languageTag: String = LOCALE_TAMIL) {
        mainHandler.post {
            busyRetries = 0
            currentLanguageTag = languageTag
            if (!hasMicPermission()) {
                listener.onError("மைக் பெர்மிஷன் குடுங்க", SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS)
                return@post
            }
            activeListener = listener
            val status = checkStatus()
            if (!status.available) {
                listener.onError(status.message, -1)
                return@post
            }
            startAttempt(listener, languageTag)
        }
    }

    private fun startAttempt(listener: Listener, languageTag: String) {
        stopInternal()
        activeListener = listener
        val status = checkStatus()

        val created = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && status.onDeviceSupported) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to create SpeechRecognizer: ${t.message}")
            listener.onError("Mic recognizer start ஆகல: ${t.message}", -2)
            return
        }
        recognizer = created

        created.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (activeListener !== listener) return
                busyRetries = 0
                isListening = true
                listener.onReady()
            }

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) {
                if (activeListener === listener) listener.onRmsChanged(rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                isListening = false
            }

            override fun onError(error: Int) {
                isListening = false
                if (activeListener !== listener) return

                // Recover from ERROR_RECOGNIZER_BUSY (12) or transient client errors.
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                    error == SpeechRecognizer.ERROR_CLIENT
                ) {
                    if (busyRetries < MAX_BUSY_RETRIES) {
                        busyRetries++
                        val delay = 450L * busyRetries
                        Log.w(TAG, "STT busy/error $error — recreating recognizer in ${delay}ms (retry $busyRetries)")
                        stopInternal()
                        mainHandler.postDelayed({
                            if (activeListener === listener) startAttempt(listener, languageTag)
                        }, delay)
                        return
                    }
                }

                val msg = mapError(error)
                if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                    activeListener = null
                    listener.onError("$msg — மறுபடி மைக் தட்டுங்க", error)
                } else {
                    activeListener = null
                    listener.onError(msg, error)
                }
            }

            override fun onResults(results: Bundle?) {
                isListening = false
                if (activeListener !== listener) return
                activeListener = null
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = list?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    listener.onFinalResult(text)
                } else {
                    listener.onError("குரல் புரியல, திரும்ப சொல்லுங்க", SpeechRecognizer.ERROR_NO_MATCH)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (activeListener !== listener) return
                val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = list?.firstOrNull()?.trim().orEmpty()
                if (text.isNotEmpty()) listener.onPartialResult(text)
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, languageTag)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, languageTag)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        }

        try {
            created.startListening(intent)
        } catch (t: Throwable) {
            isListening = false
            activeListener = null
            listener.onError("Mic open பண்ண முடியல: ${t.message}", -3)
        }
    }

    fun stopListening() {
        mainHandler.post {
            activeListener = null
            busyRetries = 0
            stopInternal()
        }
    }

    private fun stopInternal() {
        isListening = false
        val r = recognizer
        recognizer = null
        if (r != null) {
            runCatching { r.stopListening() }
            runCatching { r.cancel() }
            runCatching { r.destroy() }
        }
    }

    fun isActive(): Boolean = isListening

    fun destroy() {
        mainHandler.post {
            activeListener = null
            stopInternal()
        }
    }

    private fun mapError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH -> "சரியா கேக்கல, திரும்ப சொல்லுங்க"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "சத்தம் கேக்கல"
        SpeechRecognizer.ERROR_AUDIO -> "மைக் ஆடியோ பிரச்சினை"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "மைக் பெர்மிஷன் குடுங்க"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "ஆஃப்லைன் தமிழ் STT pack இன்னும் install ஆகல — Google Speech → Offline Tamil (India) download பண்ணுங்க"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "மைக் இப்போ பிஸியா இருக்கு"
        SpeechRecognizer.ERROR_CLIENT -> "STT நிறுத்தப்பட்டது"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ->
            "Tamil (India) STT pack இல்ல — download பண்ணுங்க"
        else -> "வாய்ஸ் recognition error ($error)"
    }
}
