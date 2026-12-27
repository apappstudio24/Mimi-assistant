package com.mimi.assistant.receivers

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.data.ReminderEntry

/**
 * Schedules Smart 3-Stage Reminders via AlarmManager:
 *  - Stage 1: 1 hour before target -> silent top notification
 *  - Stage 2: 12 minutes before target (10–15 min window) -> spoken Tamil voice alert
 *  - Stage 3: Exact target time -> final reminder alert
 * Also schedules periodic proactive check-ins and water-drinking reminders.
 */
object ReminderScheduler {

    private const val TAG = "ReminderScheduler"

    const val ACTION_REMINDER_STAGE = "com.mimi.assistant.ACTION_REMINDER_STAGE"
    const val ACTION_PROACTIVE_CHECKIN = "com.mimi.assistant.ACTION_PROACTIVE_CHECKIN"
    const val ACTION_WATER_REMINDER = "com.mimi.assistant.ACTION_WATER_REMINDER"

    const val EXTRA_REMINDER_ID = "extra_reminder_id"
    const val EXTRA_STAGE = "extra_stage"

    private const val ONE_HOUR_MS = 60 * 60_000L
    private const val STAGE2_LEAD_MS = 12 * 60_000L // Within 10–15 min window

    private const val REQ_CHECKIN = 800001
    private const val REQ_WATER = 800002

    fun scheduleThreeStageReminder(context: Context, reminder: ReminderEntry) {
        val now = System.currentTimeMillis()
        val target = reminder.targetTimeMillis

        // Stage 1: 1 hour before
        val stage1Time = target - ONE_HOUR_MS
        if (!reminder.stage1Sent && stage1Time > now + 5_000L) {
            scheduleStageAlarm(context, reminder.id, 1, stage1Time)
        }

        // Stage 2: 12 minutes before
        val stage2Time = target - STAGE2_LEAD_MS
        if (!reminder.stage2Sent && stage2Time > now + 5_000L) {
            scheduleStageAlarm(context, reminder.id, 2, stage2Time)
        }

        // Stage 3: Exact time
        if (!reminder.stage3Sent && target > now + 1_000L) {
            scheduleStageAlarm(context, reminder.id, 3, target)
        }
    }

    fun cancelReminder(context: Context, reminderId: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        for (stage in 1..3) {
            val pi = buildStagePendingIntent(context, reminderId, stage)
            am.cancel(pi)
        }
    }

    private fun scheduleStageAlarm(context: Context, reminderId: Long, stage: Int, triggerAt: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = buildStagePendingIntent(context, reminderId, stage)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            Log.i(TAG, "Scheduled reminder #$reminderId stage $stage at $triggerAt")
        } catch (t: Throwable) {
            Log.w(TAG, "Falling back to inexact alarm for reminder #$reminderId stage $stage: ${t.message}")
            am.set(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    private fun buildStagePendingIntent(context: Context, reminderId: Long, stage: Int): PendingIntent {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_REMINDER_STAGE
            putExtra(EXTRA_REMINDER_ID, reminderId)
            putExtra(EXTRA_STAGE, stage)
        }
        val reqCode = ((reminderId % 100_000L) * 10 + stage).toInt()
        return PendingIntent.getBroadcast(
            context,
            reqCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun scheduleProactiveAndWater(context: Context, prefs: MimiPrefs) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

        // Proactive check-in every ~3 hours
        val checkInPi = PendingIntent.getBroadcast(
            context,
            REQ_CHECKIN,
            Intent(context, ReminderReceiver::class.java).apply { action = ACTION_PROACTIVE_CHECKIN },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(checkInPi)
        if (prefs.masterEnabled && prefs.proactiveCheckInEnabled) {
            val triggerAt = System.currentTimeMillis() + 3 * 60 * 60_000L
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, checkInPi)
        }

        // Water reminder at configured interval
        val waterPi = PendingIntent.getBroadcast(
            context,
            REQ_WATER,
            Intent(context, ReminderReceiver::class.java).apply { action = ACTION_WATER_REMINDER },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        am.cancel(waterPi)
        if (prefs.masterEnabled && prefs.waterReminderEnabled) {
            val triggerAt = System.currentTimeMillis() + prefs.waterIntervalMinutes * 60_000L
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, waterPi)
        }
    }
}
