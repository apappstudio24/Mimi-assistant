package com.mimi.assistant.services

import android.app.KeyguardManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.mimi.assistant.MimiApp
import com.mimi.assistant.R
import com.mimi.assistant.core.NotificationHelper
import com.mimi.assistant.data.VoiceState
import com.mimi.assistant.ui.OverlayPromptActivity
import com.mimi.assistant.ui.VoiceWaveformView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Floating bottom assistant overlay (Google Assistant style) for Home & Lock Screen:
 *  - Strictly docked at Gravity.BOTTOM
 *  - Animated up-and-down voice waveform bar
 *  - Compact live transcript / Tamil reply preview
 *  - Mic button & Cancel/Close button
 * Falls back cleanly to OverlayPromptActivity on lock screen or when overlay permission isn't granted.
 */
class MimiOverlayService : Service() {

    companion object {
        private const val TAG = "MimiOverlayService"
        const val ACTION_SHOW = "com.mimi.assistant.OVERLAY_SHOW"
        const val ACTION_HIDE = "com.mimi.assistant.OVERLAY_HIDE"

        fun show(context: Context) {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            if (km.isKeyguardLocked || !Settings.canDrawOverlays(context)) {
                val intent = Intent(context, OverlayPromptActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                context.startActivity(intent)
                return
            }
            val intent = Intent(context, MimiOverlayService::class.java).apply {
                action = ACTION_SHOW
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun hide(context: Context) {
            context.stopService(Intent(context, MimiOverlayService::class.java))
        }
    }

    private var windowManager: WindowManager? = null
    private var overlayView: View? = null
    private var scope: CoroutineScope? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val notif = NotificationHelper.buildServiceNotification(
            this,
            "Mimi Overlay Active",
            "கேட்டுட்டு இருக்கேன்..."
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NotificationHelper.ID_OVERLAY_SERVICE,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NotificationHelper.ID_OVERLAY_SERVICE, notif)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed startForeground: ${t.message}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE) {
            dismissOverlay()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            val fallback = Intent(this, OverlayPromptActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            startActivity(fallback)
            stopSelf()
            return START_NOT_STICKY
        }

        showOverlay()
        val app = applicationContext as MimiApp
        app.controller.startVoiceListening(continuous = app.prefs.handsFreeLoopEnabled)
        return START_NOT_STICKY
    }

    private fun showOverlay() {
        if (overlayView != null) return

        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = LayoutInflater.from(this).inflate(R.layout.view_floating_overlay, null)
        overlayView = view

        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = 24
        }

        val waveform = view.findViewById<VoiceWaveformView>(R.id.overlayWaveform)
        val txtReply = view.findViewById<TextView>(R.id.overlayReplyText)
        val txtTranscript = view.findViewById<TextView>(R.id.overlayTranscriptText)
        val btnMic = view.findViewById<ImageButton>(R.id.overlayMicButton)
        val btnClose = view.findViewById<ImageButton>(R.id.overlayCloseButton)

        val app = applicationContext as MimiApp
        btnMic.setOnClickListener {
            if (app.controller.voiceState.value == VoiceState.LISTENING ||
                app.controller.voiceState.value == VoiceState.SPEAKING
            ) {
                app.controller.stopVoiceAndGeneration()
            } else {
                app.controller.startVoiceListening(continuous = app.prefs.handsFreeLoopEnabled)
            }
        }

        btnClose.setOnClickListener {
            app.controller.stopVoiceAndGeneration()
            dismissOverlay()
            stopSelf()
        }

        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { s ->
            s.launch {
                app.controller.voiceState.collectLatest { state ->
                    waveform.setMode(state)
                }
            }
            s.launch {
                app.controller.rmsLevel.collectLatest { rms ->
                    waveform.updateRms(rms)
                }
            }
            s.launch {
                app.controller.liveTranscript.collectLatest { text ->
                    txtTranscript.text = if (text.isBlank()) "சொல்லுங்க ${app.prefs.honorific}..." else text
                }
            }
            s.launch {
                app.controller.liveReply.collectLatest { reply ->
                    txtReply.text = if (reply.isBlank()) "நான் கேக்குறேன்..." else reply
                }
            }
        }

        runCatching { windowManager?.addView(view, params) }
            .onFailure { Log.e(TAG, "Overlay addView failed: ${it.message}") }
    }

    private fun dismissOverlay() {
        scope?.cancel()
        scope = null
        overlayView?.let { v ->
            runCatching { windowManager?.removeView(v) }
        }
        overlayView = null
    }

    override fun onDestroy() {
        dismissOverlay()
        super.onDestroy()
    }
}
