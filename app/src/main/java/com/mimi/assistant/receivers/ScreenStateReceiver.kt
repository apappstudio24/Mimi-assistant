package com.mimi.assistant.receivers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mimi.assistant.core.QuietModeManager

/**
 * Tracks screen off/on to enforce auto-silent inactivity timer and resume cleanly on wake.
 */
class ScreenStateReceiver(private val quietModeManager: QuietModeManager) : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_SCREEN_OFF -> quietModeManager.onScreenOff()
            Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> quietModeManager.onScreenOn()
        }
    }
}
