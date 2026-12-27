package com.mimi.assistant.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.mimi.assistant.R
import com.mimi.assistant.ui.MainActivity
import com.mimi.assistant.ui.OverlayPromptActivity

/**
 * Creates notification channels and builds silent / alert / foreground service notifications.
 */
object NotificationHelper {

    const val CH_SILENT_REMINDERS = "mimi_silent_reminders"
    const val CH_ALERTS = "mimi_alerts"
    const val CH_PROACTIVE = "mimi_proactive"
    const val CH_SERVICE = "mimi_foreground_service"

    const val ID_OVERLAY_SERVICE = 1001
    const val ID_WAKE_SERVICE = 1002

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val silentChannel = NotificationChannel(
            CH_SILENT_REMINDERS,
            "Silent Task Reminders (Stage 1 / Quiet Mode)",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Silent top notifications for 1-hour-ahead reminders and Quiet/DND mode"
            setSound(null, null)
            enableVibration(false)
        }

        val alertChannel = NotificationChannel(
            CH_ALERTS,
            "Mimi Reminder Alerts",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "10–15 min spoken alerts and final reminder notifications"
            enableVibration(true)
        }

        val proactiveChannel = NotificationChannel(
            CH_PROACTIVE,
            "Care Check-ins & Water Reminders",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Friendly Tamil check-ins and water-drinking reminders"
        }

        val serviceChannel = NotificationChannel(
            CH_SERVICE,
            "Mimi Background Services",
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            description = "Wake-word listener and bottom floating overlay"
            setSound(null, null)
            enableVibration(false)
        }

        nm.createNotificationChannels(listOf(silentChannel, alertChannel, proactiveChannel, serviceChannel))
    }

    fun showNotification(
        context: Context,
        channelId: String,
        notificationId: Int,
        title: String,
        text: String,
        silent: Boolean = false
    ) {
        ensureChannels(context)
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            notificationId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_mimi_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(silent)
            .setSilent(silent)
            .setPriority(if (silent) NotificationCompat.PRIORITY_LOW else NotificationCompat.PRIORITY_HIGH)

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(notificationId, builder.build())
    }

    fun buildServiceNotification(context: Context, title: String, content: String): Notification {
        ensureChannels(context)
        val launchOverlay = Intent(context, OverlayPromptActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val overlayPi = PendingIntent.getActivity(
            context,
            901,
            launchOverlay,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openMain = Intent(context, MainActivity::class.java)
        val mainPi = PendingIntent.getActivity(
            context,
            902,
            openMain,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(context, CH_SERVICE)
            .setSmallIcon(R.drawable.ic_mimi_mic)
            .setContentTitle(title)
            .setContentText(content)
            .setContentIntent(mainPi)
            .addAction(R.drawable.ic_mimi_mic, "Ask Mimi", overlayPi)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }
}
