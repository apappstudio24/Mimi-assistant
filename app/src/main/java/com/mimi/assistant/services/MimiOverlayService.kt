package com.mimi.assistant.services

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
import android.widget.ImageView
import android.widget.LinearLayout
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
 * Floating assistant overlay with three visual modes:
 *  1. Compact top capsule (idle / punch-hole): mini robot + "Mimi ♥" + mic/status dot.
 *  2. Expanded top capsule (active / touch): "Listening..." / "Offline Assistant" + waveform.
 *  3. Minimal bottom voice overlay: robot + glowing cyan-to-pink wave + mic.
 * Windows are WRAP_CONTENT + FLAG_NOT_TOUCH_MODAL so touches outside the active regions pass through.
 * Falls back to OverlayPromptActivity when overlay permission is missing.
 */
class MimiOverlayService : Service() {

    companion object {
        private const val TAG = "MimiOverlayService"
        const val ACTION_SHOW = "com.mimi.assistant.OVERLAY_SHOW"
        const val ACTION_HIDE = "com.mimi.assistant.OVERLAY_HIDE"
        const val ACTION_COLLAPSE = "com.mimi.assistant.OVERLAY_COLLAPSE"

        fun show(context: Context) {
            if (!Settings.canDrawOverlays(context)) {
                val intent = Intent(context, OverlayPromptActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { context.startActivity(intent) }
                return
            }
            val intent = Intent(context, MimiOverlayService::class.java).apply {
                action = ACTION_SHOW
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.e(TAG, "Cannot start overlay service: ${it.message}") }
        }

        fun hide(context: Context) {
            runCatching { context.stopService(Intent(context, MimiOverlayService::class.java)) }
        }
    }

    private var windowManager: WindowManager? = null
    private var capsuleView: View? = null
    private var bottomView: View? = null
    private var scope: CoroutineScope? = null
    private var expanded = false
    private var capsuleWaveform: VoiceWaveformView? = null
    private var bottomWaveform: VoiceWaveformView? = null
    private var capsuleCompactText: TextView? = null
    private var capsuleExpandedText: LinearLayout? = null
    private var capsuleTitle: TextView? = null
    private var capsuleSubtitle: TextView? = null
    private var capsuleStatusIcon: ImageView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val notif = NotificationHelper.buildServiceNotification(
            this,
            "Mimi Overlay Active",
            "Mimi ♥ — tap the capsule or say \"Hey Mimi\""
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
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                stopVoiceIfNeeded()
                cleanupViews()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_COLLAPSE -> {
                setExpanded(false)
                bottomView?.visibility = View.GONE
                return START_STICKY
            }
        }

        if (!Settings.canDrawOverlays(this)) {
            val fallback = Intent(this, OverlayPromptActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            runCatching { startActivity(fallback) }
            stopSelf()
            return START_NOT_STICKY
        }

        val app = applicationContext as? MimiApp ?: run {
            stopSelf()
            return START_NOT_STICKY
        }
        showCapsule()
        setExpanded(true)
        showBottomOverlay()
        if (app.prefs.masterEnabled) {
            app.controller.startVoiceListening(continuous = app.prefs.handsFreeLoopEnabled)
        }
        return START_STICKY
    }

    // ==================== COMPACT / EXPANDED TOP CAPSULE ====================

    private fun showCapsule() {
        if (capsuleView != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val view = LayoutInflater.from(this).inflate(R.layout.view_overlay_capsule, null)
        capsuleView = view

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(44)
        }

        capsuleCompactText = view.findViewById(R.id.capsuleCompactText)
        capsuleExpandedText = view.findViewById(R.id.capsuleExpandedText)
        capsuleTitle = view.findViewById(R.id.capsuleTitle)
        capsuleSubtitle = view.findViewById(R.id.capsuleSubtitle)
        capsuleStatusIcon = view.findViewById(R.id.capsuleStatusIcon)
        capsuleWaveform = view.findViewById<VoiceWaveformView>(R.id.capsuleWaveform)

        view.findViewById<View>(R.id.capsuleContainer).setOnClickListener {
            val app = applicationContext as MimiApp
            if (!expanded) {
                setExpanded(true)
                showBottomOverlay()
                if (app.prefs.masterEnabled && app.controller.voiceState.value == VoiceState.IDLE) {
                    app.controller.startVoiceListening(continuous = app.prefs.handsFreeLoopEnabled)
                }
            } else {
                setExpanded(false)
            }
        }

        runCatching { wm.addView(view, params) }
            .onFailure {
                Log.e(TAG, "Capsule addView failed: ${it.message}")
                capsuleView = null
            }

        setExpanded(false)
        ensureScope()
    }

    private fun setExpanded(expand: Boolean) {
        expanded = expand
        capsuleCompactText?.visibility = if (expand) View.GONE else View.VISIBLE
        capsuleExpandedText?.visibility = if (expand) View.VISIBLE else View.GONE
        capsuleWaveform?.visibility = if (expand) View.VISIBLE else View.GONE
    }

    // ==================== MINIMAL BOTTOM VOICE OVERLAY ====================

    private fun showBottomOverlay() {
        if (bottomView != null) {
            bottomView?.visibility = View.VISIBLE
            return
        }
        val wm = windowManager ?: (getSystemService(Context.WINDOW_SERVICE) as WindowManager).also {
            windowManager = it
        }
        val view = LayoutInflater.from(this).inflate(R.layout.view_floating_overlay, null)
        bottomView = view
        bottomWaveform = view.findViewById(R.id.overlayWaveform)
        val txtReply = view.findViewById<TextView>(R.id.overlayReplyText)
        val txtTranscript = view.findViewById<TextView>(R.id.overlayTranscriptText)
        val btnMic = view.findViewById<ImageButton>(R.id.overlayMicButton)
        val btnClose = view.findViewById<ImageButton>(R.id.overlayCloseButton)
        val app = applicationContext as MimiApp

        btnMic.setOnClickListener {
            val state = app.controller.voiceState.value
            if (state == VoiceState.LISTENING || state == VoiceState.SPEAKING) {
                app.controller.stopVoiceAndGeneration()
            } else {
                app.controller.startVoiceListening(continuous = app.prefs.handsFreeLoopEnabled)
            }
        }

        btnClose.setOnClickListener {
            stopVoiceIfNeeded()
            bottomView?.visibility = View.GONE
            setExpanded(false)
            stopSelf()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(10)
        }

        runCatching { wm.addView(view, params) }
            .onFailure {
                Log.e(TAG, "Bottom overlay addView failed: ${it.message}")
                bottomView = null
                return
            }

        ensureScope()
        scope?.launch {
            app.controller.liveTranscript.collectLatest { text ->
                txtTranscript.text = if (text.isBlank()) "Listening... தமிழ்" else text
            }
        }
        scope?.launch {
            app.controller.liveReply.collectLatest { reply ->
                txtReply.text = if (reply.isBlank()) "சொல்லுங்க ${app.prefs.honorific}..." else reply
            }
        }
    }

    private fun ensureScope() {
        if (scope != null) return
        val app = applicationContext as MimiApp
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).also { s ->
            s.launch {
                app.controller.voiceState.collectLatest { state ->
                    capsuleWaveform?.setMode(state)
                    bottomWaveform?.setMode(state)
                    updateCapsuleForState(state)
                    if (bottomView != null && bottomView?.visibility == View.VISIBLE) {
                        // Keep bottom bar visible while thinking/speaking; hide after idle unless expanded by user.
                        if (state == VoiceState.IDLE && !expanded) {
                            bottomView?.visibility = View.GONE
                        }
                    }
                }
            }
            s.launch {
                app.controller.rmsLevel.collectLatest { rms ->
                    capsuleWaveform?.updateRms(rms)
                    bottomWaveform?.updateRms(rms)
                }
            }
        }
    }

    private fun updateCapsuleForState(state: VoiceState) {
        when (state) {
            VoiceState.LISTENING -> {
                capsuleTitle?.text = "Listening..."
                capsuleSubtitle?.text = "Offline Assistant"
                capsuleStatusIcon?.alpha = 1f
                setExpanded(true)
                if (bottomView != null) bottomView?.visibility = View.VISIBLE
            }
            VoiceState.THINKING -> {
                capsuleTitle?.text = "Thinking..."
                capsuleSubtitle?.text = "Offline Assistant"
            }
            VoiceState.SPEAKING -> {
                capsuleTitle?.text = "Speaking..."
                capsuleSubtitle?.text = "Offline Assistant"
            }
            VoiceState.IDLE -> {
                capsuleTitle?.text = "Offline Assistant"
                capsuleSubtitle?.text = "tap to ask"
                if (!expanded) capsuleStatusIcon?.alpha = 0.75f
            }
        }
    }

    private fun stopVoiceIfNeeded() {
        runCatching {
            (applicationContext as MimiApp).controller.stopVoiceAndGeneration()
        }
    }

    private fun cleanupViews() {
        scope?.cancel()
        scope = null
        capsuleWaveform = null
        bottomWaveform = null
        capsuleCompactText = null
        capsuleExpandedText = null
        capsuleTitle = null
        capsuleSubtitle = null
        capsuleStatusIcon = null
        capsuleView?.let { v -> runCatching { windowManager?.removeView(v) } }
        bottomView?.let { v -> runCatching { windowManager?.removeView(v) } }
        capsuleView = null
        bottomView = null
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        cleanupViews()
        super.onDestroy()
    }
}
