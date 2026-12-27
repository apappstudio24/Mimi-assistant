package com.mimi.assistant.core

import android.app.NotificationManager
import android.content.Context
import android.media.AudioManager
import android.os.PowerManager
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.data.QuietStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Enforces DND, Silent, Temporary Quiet ("மதியம் 1 மணி வரை பேசாத"),
 * and Auto-Silent Inactivity (30–60 min configurable while screen is off).
 */
class QuietModeManager(
    private val context: Context,
    private val prefs: MimiPrefs
) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    fun evaluateQuietStatus(now: Long = System.currentTimeMillis()): QuietStatus {
        if (!prefs.masterEnabled) {
            return QuietStatus(canSpeak = false, reason = "Mimi OFF-ல இருக்கு")
        }

        // 1. Check temporary "Quiet until [time]" command
        val quietUntil = prefs.quietUntilMillis
        if (quietUntil > now) {
            val timeStr = formatTime(quietUntil)
            return QuietStatus(
                canSpeak = false,
                reason = "$timeStr வரை அமைதி மோடு (notifications மட்டும்)",
                quietUntilMillis = quietUntil
            )
        } else if (quietUntil > 0L) {
            // Expired — clear automatically
            prefs.quietUntilMillis = 0L
        }

        // 2. Evaluate auto-silent inactivity while screen is off
        val screenInteractive = runCatching { powerManager.isInteractive }.getOrDefault(true)
        if (!screenInteractive) {
            val inactiveMs = now - prefs.lastInteractionMillis
            val thresholdMs = prefs.autoSilentMinutes * 60_000L
            if (inactiveMs >= thresholdMs) {
                prefs.isAutoSilentActive = true
            }
        } else if (prefs.isAutoSilentActive) {
            // Resume cleanly when screen wakes
            prefs.isAutoSilentActive = false
        }

        if (prefs.isAutoSilentActive && !screenInteractive) {
            return QuietStatus(
                canSpeak = false,
                reason = "${prefs.autoSilentMinutes} நிமிடம் inactive — ஆட்டோ அமைதி",
                isAutoSilentActive = true
            )
        }

        // 3. Check DND or Silent / Vibrate mode (respecting "Speak even in Silent mode" override)
        val silentOrDnd = isPhoneInSilentOrDnd()
        if (silentOrDnd && !prefs.speakEvenInSilent) {
            return QuietStatus(
                canSpeak = false,
                reason = "போன் Silent / DND மோடு — notification மட்டும்",
                isPhoneSilentOrDnd = true
            )
        }

        return QuietStatus(canSpeak = true, reason = "பேசத் தயார்")
    }

    fun isPhoneInSilentOrDnd(): Boolean {
        val ringerSilent = when (audioManager.ringerMode) {
            AudioManager.RINGER_MODE_SILENT,
            AudioManager.RINGER_MODE_VIBRATE -> true
            else -> false
        }

        val dndActive = when (notificationManager.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_ALARMS -> true
            else -> false
        }

        return ringerSilent || dndActive
    }

    fun setQuietUntil(targetMillis: Long) {
        prefs.quietUntilMillis = targetMillis
    }

    fun clearQuietUntil() {
        prefs.quietUntilMillis = 0L
    }

    fun recordUserInteraction() {
        prefs.lastInteractionMillis = System.currentTimeMillis()
        prefs.isAutoSilentActive = false
    }

    fun onScreenOff() {
        prefs.screenOffAtMillis = System.currentTimeMillis()
    }

    fun onScreenOn() {
        prefs.screenOffAtMillis = 0L
        if (prefs.isAutoSilentActive) {
            prefs.isAutoSilentActive = false
        }
    }

    fun formatTime(millis: Long): String {
        return SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date(millis))
    }
}
