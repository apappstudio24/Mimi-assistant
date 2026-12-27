package com.mimi.assistant.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mimi.assistant.MimiApp

/**
 * Reschedules active 3-stage reminders, proactive check-ins, and water reminders after device reboot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return

        val app = context.applicationContext as MimiApp
        app.database.getActiveReminders().forEach { reminder ->
            ReminderScheduler.scheduleThreeStageReminder(context, reminder)
        }
        ReminderScheduler.scheduleProactiveAndWater(context, app.prefs)
    }
}
