package com.mimi.assistant.ui

import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.mimi.assistant.MimiApp
import com.mimi.assistant.R
import com.mimi.assistant.data.VoiceState
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Lock-screen friendly bottom assistant overlay Activity.
 * Used when the screen is locked or overlay permission isn't granted yet.
 */
class OverlayPromptActivity : AppCompatActivity() {

    private lateinit var app: MimiApp

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }

        app = application as MimiApp
        setContentView(R.layout.activity_overlay_prompt)

        val root = findViewById<FrameLayout>(R.id.overlayPromptRoot)
        val waveform = findViewById<VoiceWaveformView>(R.id.overlayWaveform)
        val txtReply = findViewById<TextView>(R.id.overlayReplyText)
        val txtTranscript = findViewById<TextView>(R.id.overlayTranscriptText)
        val btnMic = findViewById<ImageButton>(R.id.overlayMicButton)
        val btnClose = findViewById<ImageButton>(R.id.overlayCloseButton)

        root.setOnClickListener {
            app.controller.stopVoiceAndGeneration()
            finish()
        }

        btnClose.setOnClickListener {
            app.controller.stopVoiceAndGeneration()
            finish()
        }

        btnMic.setOnClickListener {
            if (app.controller.voiceState.value == VoiceState.LISTENING ||
                app.controller.voiceState.value == VoiceState.SPEAKING
            ) {
                app.controller.stopVoiceAndGeneration()
            } else {
                app.controller.startVoiceListening(continuous = app.prefs.handsFreeLoopEnabled)
            }
        }

        lifecycleScope.launch {
            app.controller.voiceState.collectLatest { waveform.setMode(it) }
        }
        lifecycleScope.launch {
            app.controller.rmsLevel.collectLatest { waveform.updateRms(it) }
        }
        lifecycleScope.launch {
            app.controller.liveTranscript.collectLatest { text ->
                txtTranscript.text = if (text.isBlank()) "சொல்லுங்க ${app.prefs.honorific}..." else text
            }
        }
        lifecycleScope.launch {
            app.controller.liveReply.collectLatest { reply ->
                txtReply.text = if (reply.isBlank()) "நான் கேக்குறேன்..." else reply
            }
        }

        app.controller.startVoiceListening(continuous = app.prefs.handsFreeLoopEnabled)
    }

    override fun onDestroy() {
        if (::app.isInitialized) {
            runCatching { app.controller.stopVoiceAndGeneration() }
        }
        super.onDestroy()
    }
}
