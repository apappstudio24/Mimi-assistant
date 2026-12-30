package com.mimi.assistant.ui

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.LayoutInflater
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.mimi.assistant.MimiApp
import com.mimi.assistant.R
import com.mimi.assistant.core.LlamaLog
import com.mimi.assistant.data.AiProvider
import com.mimi.assistant.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.mimi.assistant.receivers.ReminderScheduler
import com.mimi.assistant.services.MimiAccessibilityService
import com.mimi.assistant.services.MimiNotificationListenerService
import com.mimi.assistant.services.WakeWordService
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var app: MimiApp

    private val pickModelFile = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            app.controller.importAndLoadModelUri(uri)
            Toast.makeText(this, "Model importing...", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickModelFolder = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri: Uri? ->
        if (treeUri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            app.prefs.modelTreeUri = treeUri.toString()
            val found = app.llamaBridge.findGgufInTreeUri(treeUri)
            if (found != null) {
                app.controller.importAndLoadModelUri(found.uri)
                Toast.makeText(this, "Found ${found.name}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "இந்த folder-ல .gguf file இல்ல", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val runtimePerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        Toast.makeText(this, "Permissions updated", Toast.LENGTH_SHORT).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as MimiApp
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener { finish() }

        setupHonorific()
        setupModelSection()
        setupProviderSection()
        setupVoiceSection()
        setupQuietSection()
        setupPermissionButtons()
        setupSystemSection()
        renderMemories()
        renderReminders()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionLabels()
        refreshQuietStatus()
        refreshVoiceStatus()
        binding.txtSettingsModelStatus.text = app.controller.modelStatus.value
    }

    private fun setupHonorific() {
        when (app.prefs.honorific) {
            "அப்துல்" -> binding.rbAbdul.isChecked = true
            "சார்" -> binding.rbSir.isChecked = true
            else -> binding.rbBoss.isChecked = true
        }
        binding.radioHonorific.setOnCheckedChangeListener { _, checkedId ->
            app.prefs.honorific = when (checkedId) {
                R.id.rbAbdul -> "அப்துல்"
                R.id.rbSir -> "சார்"
                else -> "பாஸ்"
            }
        }
    }

    private fun setupModelSection() {
        binding.txtSettingsModelStatus.text = app.controller.modelStatus.value
        binding.btnPickModelFile.setOnClickListener {
            pickModelFile.launch(arrayOf("application/octet-stream", "*/*"))
        }
        binding.btnPickModelFolder.setOnClickListener {
            pickModelFolder.launch(null)
        }
        binding.btnRescanDownloads.setOnClickListener {
            app.controller.autoScanAndLoadModel(forceRescan = true)
            binding.txtSettingsModelStatus.text = "Re-scanning Downloads/MimiModel..."
        }
    }

    private fun setupProviderSection() {
        val providers = AiProvider.entries
        val labels = providers.map { it.label }
        val spinner = binding.spProvider
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        spinner.setSelection(providers.indexOf(app.prefs.aiProvider).coerceAtLeast(0))

        refreshProviderFields(app.prefs.aiProvider)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshProviderFields(providers.getOrNull(position) ?: AiProvider.LOCAL_GGUF)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnSaveProvider.setOnClickListener {
            val selected = providers.getOrNull(spinner.selectedItemPosition) ?: AiProvider.LOCAL_GGUF
            val baseUrl = binding.editCloudBaseUrl.text?.toString()?.trim().orEmpty()
            val model = binding.editCloudModel.text?.toString()?.trim().orEmpty()
            val typedKey = binding.editApiKey.text?.toString()?.trim().orEmpty()

            if (selected != AiProvider.LOCAL_GGUF) {
                if (typedKey.isNotBlank()) {
                    app.cloudAiClient.saveApiKey(selected, typedKey)
                }
                if (!app.cloudAiClient.hasApiKey(selected)) {
                    Toast.makeText(this, "API key save பண்ணுங்க", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
            }
            app.prefs.aiProvider = selected
            app.prefs.cloudModel = model
            app.prefs.cloudBaseUrl = baseUrl
            binding.editApiKey.setText("")
            app.controller.autoScanAndLoadModel(forceRescan = true)
            refreshProviderFields(selected)
            Toast.makeText(this, "AI provider saved", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshProviderFields(provider: AiProvider) {
        val isCloud = provider != AiProvider.LOCAL_GGUF
        binding.editCloudModel.isEnabled = isCloud
        binding.editCloudBaseUrl.isEnabled = provider == AiProvider.OPENAI_COMPATIBLE
        binding.editApiKey.isEnabled = isCloud
        if (isCloud) {
            binding.editCloudModel.setText(app.prefs.cloudModel.ifBlank { com.mimi.assistant.data.MimiPrefs.defaultCloudModel(provider) })
            binding.editCloudBaseUrl.setText(
                if (provider == AiProvider.OPENAI_COMPATIBLE) app.prefs.cloudBaseUrl.ifBlank { com.mimi.assistant.data.MimiPrefs.defaultCloudBaseUrl(provider) }
                else com.mimi.assistant.data.MimiPrefs.defaultCloudBaseUrl(provider)
            )
            val keySaved = app.cloudAiClient.hasApiKey(provider)
            binding.txtProviderStatus.text = if (app.prefs.aiProvider == provider) {
                "Provider: ${provider.label} • key ${if (keySaved) "saved ✓" else "not saved"}"
            } else {
                "Selected: ${provider.label} (not saved yet)"
            }
        } else {
            binding.editCloudModel.setText("")
            binding.editCloudBaseUrl.setText("")
            binding.txtProviderStatus.text = if (app.prefs.aiProvider == AiProvider.LOCAL_GGUF) {
                "Provider: Local GGUF (100% offline)"
            } else {
                "Selected: Local GGUF (not saved yet)"
            }
        }
    }

    private fun setupSystemSection() {
        binding.btnViewLogs.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("llama.cpp / AI Logs")
                .setMessage(LlamaLog.dump())
                .setPositiveButton("Close", null)
                .show()
        }
        binding.btnResetContext.setOnClickListener {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { app.database.clearChatHistory() }
                Toast.makeText(this@SettingsActivity, "Chat context reset", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun setupVoiceSection() {
        refreshVoiceStatus()

        val rateProgress = ((app.prefs.ttsRate - 0.6f) * 100f).toInt().coerceIn(0, 100)
        binding.seekTtsRate.progress = rateProgress
        binding.txtTtsRate.text = String.format(Locale.US, "Speech Rate: %.2fx", app.prefs.ttsRate)
        binding.seekTtsRate.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                val valRate = 0.6f + p / 100f
                binding.txtTtsRate.text = String.format(Locale.US, "Speech Rate: %.2fx", valRate)
                if (fromUser) {
                    app.prefs.ttsRate = valRate
                    app.ttsEngine.applyPreferredVoiceAndSettings()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        val pitchProgress = ((app.prefs.ttsPitch - 0.6f) * 100f).toInt().coerceIn(0, 90)
        binding.seekTtsPitch.progress = pitchProgress
        binding.txtTtsPitch.text = String.format(Locale.US, "Pitch: %.2fx", app.prefs.ttsPitch)
        binding.seekTtsPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                val valPitch = 0.6f + p / 100f
                binding.txtTtsPitch.text = String.format(Locale.US, "Pitch: %.2fx", valPitch)
                if (fromUser) {
                    app.prefs.ttsPitch = valPitch
                    app.ttsEngine.applyPreferredVoiceAndSettings()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        binding.btnTestVoice.setOnClickListener {
            app.ttsEngine.speak("வணக்கம் ${app.prefs.honorific}! நான் மிமி, 100% ஆஃப்லைன் தமிழ் வாய்ஸ் டெஸ்ட் நல்லா கேக்குதா?")
        }

        binding.btnOpenTtsSettings.setOnClickListener {
            val installIntent = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)
            val fallback = Intent("com.android.settings.TTS_SETTINGS")
            runCatching { startActivity(installIntent) }
                .onFailure { runCatching { startActivity(fallback) } }
        }

        binding.switchHandsFree.isChecked = app.prefs.handsFreeLoopEnabled
        binding.switchHandsFree.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.handsFreeLoopEnabled = isChecked
        }

        binding.switchWakeWord.isChecked = app.prefs.wakeWordEnabled
        binding.switchWakeWord.setOnCheckedChangeListener { _, isChecked ->
            app.prefs.wakeWordEnabled = isChecked
            val svcIntent = Intent(this, WakeWordService::class.java)
            if (isChecked && app.prefs.masterEnabled) {
                runCatching { ContextCompat.startForegroundService(this, svcIntent) }
                    .onFailure { Toast.makeText(this, "Mic permission grant பண்ணுங்க", Toast.LENGTH_SHORT).show() }
            } else {
                stopService(svcIntent)
            }
        }
    }

    private fun refreshVoiceStatus() {
        val sttStatus = app.sttEngine.checkStatus()
        binding.txtSttStatus.text = "STT: ${sttStatus.message}"

        app.ttsEngine.waitForStatus { ttsStatus ->
            if (isFinishing || isDestroyed) return@waitForStatus
            binding.txtTtsStatus.text = "TTS: ${ttsStatus.message}"
            val voices = app.ttsEngine.getAvailableOfflineTamilVoices()
            val names = if (voices.isEmpty()) listOf("No offline Tamil voice installed") else voices.map { it.name }
            val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, names)
            binding.spinnerVoices.adapter = adapter
            if (voices.isNotEmpty()) {
                val idx = voices.indexOfFirst { it.name == app.prefs.ttsVoiceName }.coerceAtLeast(0)
                binding.spinnerVoices.setSelection(idx)
                binding.spinnerVoices.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                        val chosen = voices.getOrNull(position) ?: return
                        app.prefs.ttsVoiceName = chosen.name
                        app.ttsEngine.applyPreferredVoiceAndSettings()
                    }
                    override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                }
            }
        }
    }

    private fun setupQuietSection() {
        binding.switchSpeakInSilent.isChecked = app.prefs.speakEvenInSilent
        binding.switchSpeakInSilent.setOnCheckedChangeListener { _, checked ->
            app.prefs.speakEvenInSilent = checked
            refreshQuietStatus()
        }

        binding.btnPickQuietUntil.setOnClickListener {
            val cal = Calendar.getInstance()
            TimePickerDialog(this, { _, hour, minute ->
                val target = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                    if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
                }
                app.quietModeManager.setQuietUntil(target.timeInMillis)
                refreshQuietStatus()
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), false).show()
        }

        binding.btnClearQuiet.setOnClickListener {
            app.quietModeManager.clearQuietUntil()
            refreshQuietStatus()
        }

        binding.seekAutoSilent.progress = (app.prefs.autoSilentMinutes - 30).coerceIn(0, 30)
        binding.txtAutoSilent.text = "Auto-silent after inactivity: ${app.prefs.autoSilentMinutes} min (screen off)"
        binding.seekAutoSilent.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                val mins = 30 + p
                binding.txtAutoSilent.text = "Auto-silent after inactivity: $mins min (screen off)"
                if (fromUser) app.prefs.autoSilentMinutes = mins
            }
            override fun onStartTrackingTouch(sb: SeekBar?) = Unit
            override fun onStopTrackingTouch(sb: SeekBar?) = Unit
        })

        binding.switchProactive.isChecked = app.prefs.proactiveCheckInEnabled
        binding.switchProactive.setOnCheckedChangeListener { _, checked ->
            app.prefs.proactiveCheckInEnabled = checked
            ReminderScheduler.scheduleProactiveAndWater(this, app.prefs)
        }

        binding.switchWater.isChecked = app.prefs.waterReminderEnabled
        binding.switchWater.setOnCheckedChangeListener { _, checked ->
            app.prefs.waterReminderEnabled = checked
            ReminderScheduler.scheduleProactiveAndWater(this, app.prefs)
        }
    }

    private fun refreshQuietStatus() {
        val status = app.quietModeManager.evaluateQuietStatus()
        binding.txtQuietUntilStatus.text = status.reason
    }

    private fun setupPermissionButtons() {
        binding.btnPermAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.btnPermNotification.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        binding.btnPermOverlay.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }
        binding.btnPermRuntime.setOnClickListener {
            val list = mutableListOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.READ_CONTACTS,
                Manifest.permission.CALL_PHONE
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                list.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            runtimePerms.launch(list.toTypedArray())
        }
        binding.btnPermStorage.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                runCatching { startActivity(intent) }.onFailure {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            } else {
                runtimePerms.launch(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE))
            }
        }
    }

    private fun refreshPermissionLabels() {
        binding.btnPermAccessibility.text = if (MimiAccessibilityService.isConnected()) {
            "Accessibility Service: ON ✓"
        } else {
            "Enable Accessibility Service"
        }
        binding.btnPermNotification.text = if (MimiNotificationListenerService.isPermissionGranted(this)) {
            "Notification Access: ON ✓"
        } else {
            "Enable Notification Access"
        }
        binding.btnPermOverlay.text = if (Settings.canDrawOverlays(this)) {
            "Draw Over Apps (Overlay): ON ✓"
        } else {
            "Enable Draw Over Apps (Overlay)"
        }
        val storageOk = Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
        binding.btnPermStorage.text = if (storageOk) {
            "Downloads/MimiModel Auto-Scan Access: ON ✓"
        } else {
            "Grant All Files Access (Downloads/MimiModel)"
        }
    }

    private fun renderMemories() {
        lifecycleScope.launch {
            val memories = withContext(Dispatchers.IO) { app.database.getAllMemories() }
            renderMemoriesList(memories)
        }
    }

    private fun renderMemoriesList(memories: List<com.mimi.assistant.data.MemoryEntry>) {
        val container = binding.containerMemories
        container.removeAllViews()
        if (memories.isEmpty()) {
            val empty = TextView(this).apply {
                text = "இன்னும் memory save ஆகல. எ.கா: \"பைக் கீ மாடியில இருக்கு\""
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.mimi_text_muted))
                textSize = 12f
            }
            container.addView(empty)
            return
        }
        val inflater = LayoutInflater.from(this)
        memories.forEach { entry ->
            val row = inflater.inflate(R.layout.item_memory, container, false)
            row.findViewById<TextView>(R.id.txtMemKey).text = entry.key
            row.findViewById<TextView>(R.id.txtMemVal).text = entry.value
            row.findViewById<ImageButton>(R.id.btnDeleteMemory).setOnClickListener {
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { app.database.deleteMemory(entry.id) }
                    renderMemories()
                }
            }
            container.addView(row)
        }
    }

    private fun renderReminders() {
        lifecycleScope.launch {
            val reminders = withContext(Dispatchers.IO) { app.database.getActiveReminders() }
            renderRemindersList(reminders)
        }
    }

    private fun renderRemindersList(reminders: List<com.mimi.assistant.data.ReminderEntry>) {
        val container = binding.containerReminders
        container.removeAllViews()
        if (reminders.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Active ரிமைண்டர் இல்ல. எ.கா: \"remind me tomorrow at 10:00 AM\""
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.mimi_text_muted))
                textSize = 12f
            }
            container.addView(empty)
            return
        }
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
        val inflater = LayoutInflater.from(this)
        reminders.forEach { entry ->
            val row = inflater.inflate(R.layout.item_reminder, container, false)
            row.findViewById<TextView>(R.id.txtRemTitle).text = entry.title
            row.findViewById<TextView>(R.id.txtRemTime).text =
                "${fmt.format(Date(entry.targetTimeMillis))} • 3-stage alert"
            row.findViewById<ImageButton>(R.id.btnDeleteReminder).setOnClickListener {
                ReminderScheduler.cancelReminder(this, entry.id)
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { app.database.deleteReminder(entry.id) }
                    renderReminders()
                }
            }
            container.addView(row)
        }
    }
}
