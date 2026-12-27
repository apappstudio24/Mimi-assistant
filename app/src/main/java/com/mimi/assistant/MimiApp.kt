package com.mimi.assistant

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import com.mimi.assistant.core.MimiAssistantController
import com.mimi.assistant.core.NotificationHelper
import com.mimi.assistant.core.QuietModeManager
import com.mimi.assistant.data.MimiDatabaseHelper
import com.mimi.assistant.data.MimiPrefs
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
    lateinit var llamaBridge: LlamaBridge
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
        NotificationHelper.ensureChannels(this)

        prefs = MimiPrefs(this)
        database = MimiDatabaseHelper(this)
        llamaBridge = LlamaBridge(this)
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
            quietMode = quietModeManager
        )

        // Track screen on/off for auto-silent inactivity rule
        screenReceiver = ScreenStateReceiver(quietModeManager).also { rx ->
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                rx,
                filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }

        // Schedule proactive check-ins & water reminders
        ReminderScheduler.scheduleProactiveAndWater(this, prefs)
    }

    override fun onTerminate() {
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        ttsEngine.destroy()
        sttEngine.destroy()
        llamaBridge.unloadModel()
        super.onTerminate()
    }
}
