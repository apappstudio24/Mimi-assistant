package com.mimi.assistant.services

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import androidx.core.content.ContextCompat
import com.mimi.assistant.MimiApp
import com.mimi.assistant.core.LlamaLog
import com.mimi.assistant.core.NotificationHelper

/**
 * Offline foreground microphone service listening for the wake word "Hey Mimi" / "ஹே மிமி".
 * Pauses cleanly while the main STT conversation loop holds the microphone.
 * Recovers from ERROR_RECOGNIZER_BUSY (12) by releasing/recreating the recognizer with backoff.
 * Triggers MimiOverlayService (or lock-screen OverlayPromptActivity fallback).
 */
class WakeWordService : Service() {

    companion object {
        private const val TAG = "WakeWordService"

        @Volatile
        private var instance: WakeWordService? = null

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        private var paused: Boolean = false

        fun setPaused(pause: Boolean) {
            paused = pause
            instance?.let { svc ->
                if (pause) svc.stopRecognizer() else svc.scheduleRestart(600L)
            }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var busyRetries = 0
    private var consecutiveErrors = 0
    private val restartRunnable = Runnable { startWakeListening() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        isRunning = true

        val notif = NotificationHelper.buildServiceNotification(
            this,
            "Mimi Assistant (Offline Wake Word)",
            "\"Hey Mimi\" / \"ஹே மிமி\" சொல்லுங்க"
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NotificationHelper.ID_WAKE_SERVICE,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                )
            } else {
                startForeground(NotificationHelper.ID_WAKE_SERVICE, notif)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Cannot start foreground mic service: ${t.message}")
            LlamaLog.add(TAG, "Cannot start foreground mic service: ${t.message}")
            stopSelf()
            return
        }

        scheduleRestart(300L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Re-arm if the system restarted the service.
        scheduleRestart(200L)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep listening for "Hey Mimi" after the app is swiped away (if still enabled).
        scheduleRestart(800L)
        super.onTaskRemoved(rootIntent)
    }

    private fun scheduleRestart(delayMs: Long) {
        handler.removeCallbacks(restartRunnable)
        val app = applicationContext as? MimiApp ?: return
        if (!paused && app.prefs.masterEnabled && app.prefs.wakeWordEnabled) {
            handler.postDelayed(restartRunnable, delayMs)
        }
    }

    private fun startWakeListening() {
        val app = applicationContext as? MimiApp ?: return
        if (paused || !app.prefs.masterEnabled || !app.prefs.wakeWordEnabled) return

        val micGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!micGranted) {
            Log.w(TAG, "No mic permission; stopping wake-word service")
            stopSelf()
            return
        }

        stopRecognizerInternal()

        val status = app.sttEngine.checkStatus()
        if (!status.available) {
            Log.w(TAG, "No STT available for offline wake-word")
            scheduleRestart(5000L)
            return
        }

        try {
            val created = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && status.onDeviceSupported) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            } else {
                SpeechRecognizer.createSpeechRecognizer(this)
            }
            recognizer = created

            created.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    busyRetries = 0
                }
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onError(error: Int) {
                    Log.w(TAG, "Wake recognizer error $error")
                    when (error) {
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY, SpeechRecognizer.ERROR_CLIENT -> {
                            // Backoff + release/recreate to break out of busy state 12.
                            busyRetries++
                            val delay = (500L * busyRetries).coerceAtMost(4000L)
                            stopRecognizerInternal()
                            scheduleRestart(delay)
                        }
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> stopSelf()
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            consecutiveErrors = 0
                            stopRecognizerInternal()
                            scheduleRestart(300L)
                        }
                        else -> {
                            consecutiveErrors++
                            stopRecognizerInternal()
                            scheduleRestart((800L + consecutiveErrors * 400L).coerceAtMost(6000L))
                        }
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    checkResults(partialResults)
                }

                override fun onResults(results: Bundle?) {
                    val triggered = checkResults(results)
                    if (!triggered) {
                        stopRecognizerInternal()
                        scheduleRestart(500L)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ta-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ta-IN")
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }
            created.startListening(intent)
        } catch (t: Throwable) {
            Log.w(TAG, "Wake recognizer error: ${t.message}")
            stopRecognizerInternal()
            scheduleRestart(2000L)
        }
    }

    private fun checkResults(bundle: Bundle?): Boolean {
        val phrases = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
        val hit = phrases.any { raw ->
            val p = raw.lowercase()
            p.contains("hey mimi") || p.contains("hi mimi") || p.contains("ok mimi") ||
                p.contains("mimi") || p.contains("ஹே மிமி") || p.contains("மிமி")
        }
        if (hit) {
            Log.i(TAG, "Wake word detected!")
            LlamaLog.add(TAG, "Wake word detected")
            paused = true
            stopRecognizerInternal()
            val app = applicationContext as? MimiApp
            if (app != null && app.prefs.masterEnabled) {
                MimiOverlayService.show(this)
            } else {
                paused = false
                scheduleRestart(600L)
            }
            return true
        }
        return false
    }

    private fun stopRecognizer() {
        handler.post {
            stopRecognizerInternal()
        }
    }

    private fun stopRecognizerInternal() {
        val r = recognizer
        recognizer = null
        if (r != null) {
            runCatching { r.stopListening() }
            runCatching { r.cancel() }
            runCatching { r.destroy() }
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(restartRunnable)
        stopRecognizerInternal()
        isRunning = false
        instance = null
        super.onDestroy()
    }
}
