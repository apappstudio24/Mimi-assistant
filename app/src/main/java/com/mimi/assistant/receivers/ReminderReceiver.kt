package com.mimi.assistant.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.mimi.assistant.MimiApp
import com.mimi.assistant.core.NotificationHelper
import com.mimi.assistant.core.ProactiveCheckInManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Handles 3-stage reminder alarms, proactive check-ins, and water reminders.
 * Strictly obeys DND / Silent / Quiet Until / Auto-Silent rules.
 * SQLite work runs on a worker thread via goAsync().
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                handle(appContext, intent)
            } catch (t: Throwable) {
                Log.e("ReminderReceiver", "Reminder handling failed: ${t.message}", t)
            } finally {
                runCatching { pending.finish() }
            }
        }.start()
    }

    private fun handle(context: Context, intent: Intent) {
        val app = context.applicationContext as? MimiApp ?: return
        val prefs = app.prefs
        if (!prefs.masterEnabled) return

        val quietStatus = runCatching { app.quietModeManager.evaluateQuietStatus() }
            .getOrDefault(com.mimi.assistant.data.QuietStatus(canSpeak = false, reason = "quiet check failed"))
        val honorific = prefs.honorific

        when (intent.action) {
            ReminderScheduler.ACTION_REMINDER_STAGE -> {
                val reminderId = intent.getLongExtra(ReminderScheduler.EXTRA_REMINDER_ID, -1L)
                val stage = intent.getIntExtra(ReminderScheduler.EXTRA_STAGE, 0)
                if (reminderId <= 0L || stage !in 1..3) return

                val reminder = app.database.getReminderById(reminderId) ?: return
                app.database.markReminderStage(reminderId, stage)

                val timeStr = SimpleDateFormat("hh:mm a", Locale.getDefault())
                    .format(Date(reminder.targetTimeMillis))

                when (stage) {
                    1 -> {
                        NotificationHelper.showNotification(
                            context = context,
                            channelId = NotificationHelper.CH_SILENT_REMINDERS,
                            notificationId = (reminderId * 10 + 1).toInt(),
                            title = "Mimi — இன்னும் 1 மணி நேரம் ($timeStr)",
                            text = reminder.title,
                            silent = true
                        )
                    }

                    2 -> {
                        val spoken = "நீங்க ஞாபகப்படுத்த சொன்ன டாஸ்க் இருக்கு $honorific: ${reminder.title}. இன்னும் 12 நிமிஷம் தான்."
                        NotificationHelper.showNotification(
                            context = context,
                            channelId = if (quietStatus.canSpeak) NotificationHelper.CH_ALERTS else NotificationHelper.CH_SILENT_REMINDERS,
                            notificationId = (reminderId * 10 + 2).toInt(),
                            title = "Mimi — இன்னும் 12 நிமிஷம்!",
                            text = "${reminder.title} ($timeStr)",
                            silent = !quietStatus.canSpeak
                        )
                        if (quietStatus.canSpeak) {
                            app.ttsEngine.speak(spoken, flush = false)
                        }
                    }

                    3 -> {
                        val spoken = "$honorific, இப்போ நேரம் ஆயிடுச்சு! ${reminder.title}"
                        NotificationHelper.showNotification(
                            context = context,
                            channelId = if (quietStatus.canSpeak) NotificationHelper.CH_ALERTS else NotificationHelper.CH_SILENT_REMINDERS,
                            notificationId = (reminderId * 10 + 3).toInt(),
                            title = "Mimi — ரிமைண்டர் ($timeStr)",
                            text = reminder.title,
                            silent = !quietStatus.canSpeak
                        )
                        if (quietStatus.canSpeak) {
                            app.ttsEngine.speak(spoken, flush = false)
                        }
                    }
                }
            }

            ReminderScheduler.ACTION_PROACTIVE_CHECKIN -> {
                if (prefs.proactiveCheckInEnabled) {
                    val msg = ProactiveCheckInManager.nextCheckInMessage(honorific)
                    NotificationHelper.showNotification(
                        context = context,
                        channelId = if (quietStatus.canSpeak) NotificationHelper.CH_PROACTIVE else NotificationHelper.CH_SILENT_REMINDERS,
                        notificationId = 7101,
                        title = "Mimi",
                        text = msg,
                        silent = !quietStatus.canSpeak
                    )
                    if (quietStatus.canSpeak) {
                        app.ttsEngine.speak(msg, flush = false)
                    }
                    ReminderScheduler.scheduleProactiveAndWater(context, prefs)
                }
            }

            ReminderScheduler.ACTION_WATER_REMINDER -> {
                if (prefs.waterReminderEnabled) {
                    val msg = ProactiveCheckInManager.nextWaterReminderMessage(honorific)
                    NotificationHelper.showNotification(
                        context = context,
                        channelId = if (quietStatus.canSpeak) NotificationHelper.CH_PROACTIVE else NotificationHelper.CH_SILENT_REMINDERS,
                        notificationId = 7102,
                        title = "Mimi — தண்ணி குடிங்க",
                        text = msg,
                        silent = !quietStatus.canSpeak
                    )
                    if (quietStatus.canSpeak) {
                        app.ttsEngine.speak(msg, flush = false)
                    }
                    ReminderScheduler.scheduleProactiveAndWater(context, prefs)
                }
            }
        }
    }
}
