package com.mimi.assistant.services

import android.app.Notification
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import com.mimi.assistant.data.NotificationEntry
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Local-only NotificationListenerService.
 * Caches recent incoming notifications in memory so Mimi can read them aloud in Tamil when requested.
 * Never sends data anywhere.
 */
class MimiNotificationListenerService : NotificationListenerService() {

    companion object {
        private const val TAG = "MimiNotifListener"
        private const val MAX_CACHED = 20

        private val cachedNotifications = CopyOnWriteArrayList<NotificationEntry>()

        @Volatile
        var isConnected: Boolean = false
            private set

        fun isPermissionGranted(context: Context): Boolean {
            val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                ?: return false
            val flat = ComponentName(context, MimiNotificationListenerService::class.java).flattenToString()
            return enabled.contains(flat)
        }

        fun getRecentNotifications(limit: Int = 5): List<NotificationEntry> {
            return cachedNotifications.take(limit)
        }

        fun buildTamilSummary(honorific: String, limit: Int = 5): String {
            val items = getRecentNotifications(limit)
            if (items.isEmpty()) {
                return "புதிய நோட்டிபிகேஷன் எதுவும் இல்ல $honorific."
            }
            val sb = StringBuilder()
            sb.append("${items.size} நோட்டிபிகேஷன் இருக்கு $honorific. ")
            items.forEachIndexed { idx, n ->
                val textPart = if (n.text.isNotBlank()) n.text.take(90) else ""
                sb.append("${idx + 1}. ${n.appName}-ல இருந்து ${n.title}")
                if (textPart.isNotBlank()) sb.append(": $textPart")
                sb.append(". ")
            }
            return sb.toString().trim()
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
        Log.i(TAG, "NotificationListener connected")
    }

    override fun onListenerDisconnected() {
        isConnected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val statusBar = sbn ?: return
        if (statusBar.packageName == packageName) return
        if (statusBar.isOngoing) return

        val extras = statusBar.notification.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        val appName = runCatching {
            val appInfo = packageManager.getApplicationInfo(statusBar.packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        }.getOrDefault(statusBar.packageName.substringAfterLast('.'))

        val entry = NotificationEntry(
            key = statusBar.key,
            packageName = statusBar.packageName,
            appName = appName,
            title = title,
            text = text,
            timestamp = statusBar.postTime
        )

        cachedNotifications.removeAll { it.key == entry.key }
        cachedNotifications.add(0, entry)
        while (cachedNotifications.size > MAX_CACHED) {
            cachedNotifications.removeAt(cachedNotifications.lastIndex)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val key = sbn?.key ?: return
        cachedNotifications.removeAll { it.key == key }
    }
}
