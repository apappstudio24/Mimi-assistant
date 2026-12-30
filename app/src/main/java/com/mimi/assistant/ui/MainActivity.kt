package com.mimi.assistant.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.mimi.assistant.MimiApp
import com.mimi.assistant.R
import com.mimi.assistant.data.AiProvider
import com.mimi.assistant.data.ChatMessage
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.data.Sender
import com.mimi.assistant.data.VoiceState
import com.mimi.assistant.databinding.ActivityMainBinding
import com.mimi.assistant.services.MimiAccessibilityService
import com.mimi.assistant.services.MimiNotificationListenerService
import com.mimi.assistant.services.MimiOverlayService
import com.mimi.assistant.services.WakeWordService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: MimiApp
    private val chatAdapter = ChatAdapter()
    private val prefs get() = app.prefs

    private val requestPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        updateStatusPills()
        if (grants[Manifest.permission.RECORD_AUDIO] == true && prefs.wakeWordEnabled && prefs.masterEnabled) {
            startWakeServiceIfPermitted()
        }
    }

    private val pickModelFile = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            app.controller.importAndLoadModelUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as MimiApp
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupChatList()
        setupControls()
        observeController()
        requestInitialPermissions()

        // Auto-check Downloads/MimiModel once per app process (guarded by the controller)
        app.controller.autoScanAndLoadModel()
    }

    override fun onResume() {
        super.onResume()
        runCatching { app.quietModeManager.recordUserInteraction() }
        updateStatusPills()
        updateMasterToggleUi()
        // Refresh the visible chat history in case the overlay or a reminder added messages.
        lifecycleScope.launch {
            val history = withContext(Dispatchers.IO) { app.database.getRecentChatMessages(60) }
            if (history.isNotEmpty() && history.size > chatAdapter.itemCount) {
                chatAdapter.submitAll(history)
                binding.recyclerChat.scrollToPosition(history.lastIndex)
            }
        }
    }

    private fun setupChatList() {
        val lm = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.recyclerChat.layoutManager = lm
        binding.recyclerChat.adapter = chatAdapter

        lifecycleScope.launch {
            val history = withContext(Dispatchers.IO) {
                app.database.getRecentChatMessages(60)
            }
            if (history.isEmpty()) {
                val greeting = "வணக்கம் ${prefs.honorific}! நான் மிமி (100% offline). " +
                    "Downloads/MimiModel-ல Gemma 2B Q4 .gguf connect பண்ணா முழு சாட் ஆரம்பிக்கலாம். " +
                    "Reminders, memory, app control, notifications இப்பவே ready!"
                chatAdapter.submitAll(listOf(ChatMessage(sender = Sender.MIMI, text = greeting)))
            } else {
                chatAdapter.submitAll(history)
                binding.recyclerChat.scrollToPosition(history.lastIndex)
            }
        }
    }

    private fun setupControls() {
        updateMasterToggleUi()
        binding.pillToggle.setOnClickListener {
            val newState = !prefs.masterEnabled
            prefs.masterEnabled = newState
            if (!newState) {
                app.controller.stopVoiceAndGeneration()
                stopService(Intent(this, WakeWordService::class.java))
            } else if (prefs.wakeWordEnabled) {
                startWakeServiceIfPermitted()
            }
            updateMasterToggleUi()
            updateStatusPills()
        }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnOpenOverlay.setOnClickListener {
            if (!hasMicPermission()) {
                requestPerms.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                return@setOnClickListener
            }
            MimiOverlayService.show(this)
        }

        binding.pillModel.setOnClickListener {
            pickModelFile.launch(arrayOf("application/octet-stream", "*/*"))
        }

        binding.pillVoice.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.pillQuiet.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.pillPermissions.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        binding.btnSend.setOnClickListener { sendTextMessage() }

        binding.editMessage.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendTextMessage()
                true
            } else false
        }

        binding.btnMic.setOnClickListener {
            if (!hasMicPermission()) {
                requestPerms.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                return@setOnClickListener
            }
            if (app.controller.voiceState.value == VoiceState.LISTENING) {
                app.controller.stopVoiceAndGeneration()
            } else {
                app.controller.startVoiceListening(continuous = prefs.handsFreeLoopEnabled)
            }
        }

        binding.btnStopVoice.setOnClickListener {
            app.controller.stopVoiceAndGeneration()
        }
    }

    private fun updateMasterToggleUi() {
        val on = prefs.masterEnabled
        // FIX: explicit state labels — "Active" when ON, "Idle" when OFF (never "Actno").
        binding.pillToggle.text = if (on) "Active" else "Idle"
        binding.pillToggle.setTextColor(
            ContextCompat.getColor(this, if (on) R.color.mimi_on_primary else R.color.mimi_text_secondary)
        )
        binding.pillToggle.setBackgroundResource(
            if (on) R.drawable.bg_pill_active else R.drawable.bg_pill
        )
        binding.btnSettings.alpha = if (on) 1f else 0.5f
    }

    private fun sendTextMessage() {
        val text = binding.editMessage.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        binding.editMessage.setText("")
        app.controller.processUserInput(text, speakBack = true, fromVoice = false)
    }

    private fun observeController() {
        lifecycleScope.launch {
            app.controller.chatEvents.collectLatest { msg ->
                chatAdapter.addMessage(msg)
                if (chatAdapter.itemCount > 0) {
                    binding.recyclerChat.scrollToPosition(chatAdapter.itemCount - 1)
                }
            }
        }

        lifecycleScope.launch {
            app.controller.modelStatus.collectLatest { status ->
                binding.txtModelBanner.text = status
                val modelName = when {
                    prefs.aiProvider != AiProvider.LOCAL_GGUF -> prefs.aiProvider.label
                    else -> Regex("Connected: ([^\\s•]+)").find(status)?.groupValues?.getOrNull(1)
                }
                binding.pillModel.text = if (modelName != null) {
                    "AI: $modelName"
                } else {
                    "Pick Downloaded AI model"
                }
            }
        }

        lifecycleScope.launch {
            app.controller.voiceState.collectLatest { state ->
                binding.inlineWaveform.setMode(state)
                binding.voiceBanner.visibility = if (state == VoiceState.IDLE) View.GONE else View.VISIBLE
                binding.txtLiveVoice.text = when (state) {
                    VoiceState.LISTENING -> "கேட்டுட்டு இருக்கேன் (${prefs.honorific})..."
                    VoiceState.THINKING -> "யோசிக்கிறேன்..."
                    VoiceState.SPEAKING -> "பேசுறேன்..."
                    VoiceState.IDLE -> ""
                }
            }
        }

        lifecycleScope.launch {
            app.controller.rmsLevel.collectLatest { rms ->
                binding.inlineWaveform.updateRms(rms)
            }
        }

        lifecycleScope.launch {
            app.controller.liveTranscript.collectLatest { text ->
                if (app.controller.voiceState.value == VoiceState.LISTENING && text.isNotBlank()) {
                    binding.txtLiveVoice.text = text
                }
            }
        }
    }

    private fun updateStatusPills() {
        app.ttsEngine.waitForStatus { ttsStatus ->
            if (isFinishing || isDestroyed) return@waitForStatus
            binding.pillVoice.text = if (ttsStatus.hasOfflineTamilVoice) {
                "Tamil TTS ✓"
            } else {
                "No Offline Tamil TTS"
            }
        }

        val quiet = app.quietModeManager.evaluateQuietStatus()
        binding.pillQuiet.text = if (quiet.canSpeak) "Voice Ready" else "Quiet / Silent"

        val accOk = MimiAccessibilityService.isConnected()
        val notifOk = MimiNotificationListenerService.isPermissionGranted(this)
        binding.pillPermissions.text = when {
            accOk && notifOk -> "Permissions ✓"
            !accOk && !notifOk -> "Enable Access & Notif"
            !accOk -> "Enable Accessibility"
            else -> "Enable Notifications"
        }

        binding.txtModelBanner.text = app.controller.modelStatus.value
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestInitialPermissions() {
        val needed = mutableListOf<String>()
        if (!hasMicPermission()) needed.add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            requestPerms.launch(needed.toTypedArray())
        }
    }

    private fun startWakeServiceIfPermitted() {
        if (!hasMicPermission()) {
            Toast.makeText(this, "Mic permission குடுங்க", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val intent = Intent(this, WakeWordService::class.java)
            ContextCompat.startForegroundService(this, intent)
        }.onFailure {
            Toast.makeText(this, "Wake-word service start ஆகல", Toast.LENGTH_SHORT).show()
        }
    }
}
