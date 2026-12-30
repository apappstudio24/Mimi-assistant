package com.mimi.assistant

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import com.mimi.assistant.core.LlamaLog
import com.mimi.assistant.core.MimiAssistantController
import com.mimi.assistant.core.NotificationHelper
import com.mimi.assistant.core.QuietModeManager
import com.mimi.assistant.core.SecureKeyStore
import com.mimi.assistant.data.MimiDatabaseHelper
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.llm.CloudAiClient
import com.mimi.assistant.llm.LlamaBridge
import com.mimi.assistant.receivers.ReminderScheduler
import com.mimi.assistant.receivers.ScreenStateReceiver
import com.mimi.assistant.voice.OfflineSttEngine
import com.mimi.assistant.voice.OfflineTtsEngine

class MimiApp : Application() {

    lateinit var prefs: MimiPrefs
        private set
    lateinit var database: MimiDatabaseHelper
        private set
    lateinit var secureKeyStore: SecureKeyStore
        private set
    lateinit var llamaBridge: LlamaBridge
        private set
    lateinit var cloudAiClient: CloudAiClient
        private set
    lateinit var sttEngine: OfflineSttEngine
        private set
    lateinit var ttsEngine: OfflineTtsEngine
        private set
    lateinit var quietModeManager: QuietModeManager
        private set
    lateinit var controller: MimiAssistantController
        private set

    private var screenReceiver: ScreenStateReceiver? = null

    override fun onCreate() {
        super.onCreate()
        try {
            NotificationHelper.ensureChannels(this)

            prefs = MimiPrefs(this)
            database = MimiDatabaseHelper(this)
            secureKeyStore = SecureKeyStore(this)
            llamaBridge = LlamaBridge(this)
            cloudAiClient = CloudAiClient(prefs, secureKeyStore)
            sttEngine = OfflineSttEngine(this)
            ttsEngine = OfflineTtsEngine(this, prefs)
            quietModeManager = QuietModeManager(this, prefs)
            controller = MimiAssistantController(
                context = this,
                prefs = prefs,
                db = database,
                llm = llamaBridge,
                stt = sttEngine,
                tts = ttsEngine,
                quietMode = quietModeManager,
                cloud = cloudAiClient
            )

            // Track screen on/off for auto-silent inactivity rule
            screenReceiver = ScreenStateReceiver(quietModeManager).also { rx ->
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_OFF)
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_USER_PRESENT)
                }
                runCatching {
                    androidx.core.content.ContextCompat.registerReceiver(
                        this,
                        rx,
                        filter,
                        androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
                    )
                }.onFailure { Log.w("MimiApp", "Screen receiver register failed: ${it.message}") }
            }

            // Schedule proactive check-ins & water reminders
            runCatching { ReminderScheduler.scheduleProactiveAndWater(this, prefs) }
                .onFailure { Log.w("MimiApp", "Reminder schedule failed: ${it.message}") }
        } catch (t: Throwable) {
            Log.e("MimiApp", "Startup error: ${t.message}", t)
            LlamaLog.add("MimiApp", "Startup error: ${t.message}")
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && ::controller.isInitialized) {
            controller.onLowMemory()
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::controller.isInitialized) controller.onLowMemory()
    }

    override fun onTerminate() {
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        if (::ttsEngine.isInitialized) ttsEngine.destroy()
        if (::sttEngine.isInitialized) sttEngine.destroy()
        if (::llamaBridge.isInitialized) llamaBridge.unloadModel()
        super.onTerminate()
    }
}
