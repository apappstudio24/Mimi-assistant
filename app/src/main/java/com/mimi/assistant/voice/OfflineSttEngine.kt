package com.mimi.assistant.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import com.mimi.assistant.data.SttStatus

/**
 * 100% offline Speech-to-Text engine (Tamil-first: ta-IN).
 * Prefers Android's on-device SpeechRecognizer on API 31+, with clean fallback handling
 * and EXTRA_PREFER_OFFLINE = true on older versions.
 */
class OfflineSttEngine(private val context: Context) {

    companion object {
        private const val TAG = "OfflineSttEngine"
        private const val LOCALE_TAMIL = "ta-IN"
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

    fun checkStatus(): SttStatus {
        val onDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { SpeechRecognizer.isOnDeviceRecognitionAvailable(context) }.getOrDefault(false)
        } else {
            false
        }
        val standardAvailable = runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
        return when {
            onDevice -> SttStatus(
                available = true,
                onDeviceSupported = true,
                message = "ஆன்-டிவைஸ் ஆஃப்லைன் STT தயார் (ta-IN)"
            )
            standardAvailable -> SttStatus(
                available = true,
                onDeviceSupported = false,
                message = "Offline prefer STT available (Tamil pack install செஞ்சா இன்னும் சூப்பரா இருக்கும்)"
            )
            else -> SttStatus(
                available = false,
                onDeviceSupported = false,
                message = "Offline STT engine இல்ல — Google/System speech pack check பண்ணுங்க"
            )
        }
    }

    fun startListening(listener: Listener, languageTag: String = LOCALE_TAMIL) {
        mainHandler.post {
            stopInternal()
            activeListener = listener

            val status = checkStatus()
            if (!status.available) {
                listener.onError(status.message, -1)
                return@post
            }

            try {
                recognizer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && status.onDeviceSupported) {
                    SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(context)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to create SpeechRecognizer: ${t.message}")
                listener.onError("Mic recognizer start ஆகல: ${t.message}", -2)
                return@post
            }

            recognizer?.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    isListening = true
                    activeListener?.onReady()
                }

                override fun onBeginningOfSpeech() = Unit

                override fun onRmsChanged(rmsdB: Float) {
                    activeListener?.onRmsChanged(rmsdB)
                }

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEndOfSpeech() {
                    isListening = false
                }

                override fun onError(error: Int) {
                    isListening = false
                    val msg = mapError(error)
                    Log.w(TAG, "STT error ($error): $msg")
                    activeListener?.onError(msg, error)
                }

                override fun onResults(results: Bundle?) {
                    isListening = false
                    val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = list?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        activeListener?.onFinalResult(text)
                    } else {
                        activeListener?.onError("குரல் புரியல, திரும்ப சொல்லுங்க", SpeechRecognizer.ERROR_NO_MATCH)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val text = list?.firstOrNull()?.trim().orEmpty()
                    if (text.isNotEmpty()) {
                        activeListener?.onPartialResult(text)
                    }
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
                recognizer?.startListening(intent)
            } catch (t: Throwable) {
                isListening = false
                listener.onError("Mic open பண்ண முடியல: ${t.message}", -3)
            }
        }
    }

    fun stopListening() {
        mainHandler.post { stopInternal() }
    }

    private fun stopInternal() {
        isListening = false
        try {
            recognizer?.stopListening()
            recognizer?.cancel()
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        recognizer = null
    }

    fun isActive(): Boolean = isListening

    fun destroy() {
        stopListening()
        activeListener = null
    }

    private fun mapError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NO_MATCH -> "சரியா கேக்கல, திரும்ப சொல்லுங்க"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "சத்தம் கேக்கல"
        SpeechRecognizer.ERROR_AUDIO -> "மைக் ஆடியோ பிரச்சினை"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "மைக் பெர்மிஷன் குடுங்க"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT ->
            "ஆஃப்லைன் தமிழ் STT pack இன்னும் install ஆகல"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "மைக் இப்போ பிஸியா இருக்கு"
        SpeechRecognizer.ERROR_CLIENT -> "STT நிறுத்தப்பட்டது"
        else -> "வாய்ஸ் recognition error ($error)"
    }
}
