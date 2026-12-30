package com.mimi.assistant.services

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Part 2 — Android Control & Automation via AccessibilityService:
 *  - Open apps by name (Tamil/Tanglish/English aliases + installed app scan)
 *  - Scroll YouTube Shorts & Instagram Reels (gesture swipe up/down)
 *  - Double-tap like
 *  - Open Settings (and sub-pages)
 *  - Type into active input field & click Send (only invoked after user confirms OK)
 */
class MimiAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "MimiAccessibility"

        @Volatile
        var instance: MimiAccessibilityService? = null
            private set

        fun isConnected(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "Mimi AccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Lightweight; actions are triggered on explicit user command
    }

    override fun onInterrupt() {
        Log.w(TAG, "Mimi AccessibilityService interrupted")
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // ==================== GESTURE AUTOMATION ====================

    fun scrollNextShortOrReel(): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val startY = dm.heightPixels * 0.78f
        val endY = dm.heightPixels * 0.22f
        return performSwipe(x, startY, x, endY, 260L)
    }

    fun scrollPreviousShortOrReel(): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val startY = dm.heightPixels * 0.25f
        val endY = dm.heightPixels * 0.78f
        return performSwipe(x, startY, x, endY, 260L)
    }

    fun doubleTapLike(): Boolean {
        val dm = resources.displayMetrics
        val x = dm.widthPixels * 0.5f
        val y = dm.heightPixels * 0.48f

        val tapPath1 = Path().apply { moveTo(x, y) }
        val tapPath2 = Path().apply { moveTo(x, y) }
        val stroke1 = GestureDescription.StrokeDescription(tapPath1, 0L, 45L)
        val stroke2 = GestureDescription.StrokeDescription(tapPath2, 110L, 45L)

        val gesture = GestureDescription.Builder()
            .addStroke(stroke1)
            .addStroke(stroke2)
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    // ==================== UI INPUT & CONFIRMED SEND ====================

    fun typeTextInActiveField(text: String): Boolean {
        return runCatching {
            val root = rootInActiveWindow ?: return false
            val target = findEditableNode(root)
                ?: root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?: run {
                    // Last resort: put the text on the clipboard so the user can paste with one tap.
                    copyToClipboard(text)
                    return false
                }
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }.getOrDefault(false)
    }

    private fun copyToClipboard(text: String) {
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Mimi message", text))
        }
    }

    /**
     * Clicks the Send button ONLY after the user has explicitly confirmed OK in ActionFlowStateMachine.
     */
    fun clickSendButton(): Boolean {
        return runCatching {
            val root = rootInActiveWindow ?: return false
            val sendNode = findSendButton(root, 0) ?: return false
            sendNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }.getOrDefault(false)
    }

    /**
     * Best-effort WhatsApp draft: opens WhatsApp and types the recipient + message through UI.
     * Sending still requires explicit confirmation via clickSendButton().
     */
    fun openWhatsAppDraft(recipient: String, message: String): Boolean {
        val launch = packageManager.getLaunchIntentForPackage("com.whatsapp") ?: return false
        val started = runCatching {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launch)
            true
        }.getOrDefault(false)
        if (!started) return false

        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            runCatching {
                val root = rootInActiveWindow ?: return@postDelayed
                val search = findNodeByViewIdPart(root, "search") ?: findEditableNode(root)
                search?.let { node ->
                    node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                handler.postDelayed({
                    typeTextInActiveField(recipient)
                    handler.postDelayed({
                        runCatching {
                            val root2 = rootInActiveWindow ?: return@postDelayed
                            val result = findNodeByTextContains(root2, recipient, 0)
                            result?.let { it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                        }
                        handler.postDelayed({
                            typeTextInActiveField(message)
                        }, 900L)
                    }, 900L)
                }, 700L)
            }
        }, 900L)
        return true
    }

    private fun findNodeByViewIdPart(node: AccessibilityNodeInfo?, part: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val id = node.viewIdResourceName?.lowercase().orEmpty()
        if (id.contains(part) && node.isClickable && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val found = findNodeByViewIdPart(child, part)
            if (found != null) return found
        }
        return null
    }

    private fun findNodeByTextContains(node: AccessibilityNodeInfo?, part: String, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 25) return null
        val text = node.text?.toString()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        val needle = part.lowercase()
        if ((text.contains(needle) || desc.contains(needle)) && node.isClickable && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val found = findNodeByTextContains(child, part, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?, depth: Int = 0): AccessibilityNodeInfo? {
        if (node == null || depth > 25) return null
        if (node.isEditable && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val found = findEditableNode(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    private fun findSendButton(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 25) return null
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()
        val text = node.text?.toString()?.lowercase().orEmpty()
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()

        val matches = desc == "send" || desc.contains("send message") || desc.contains("அனுப்பு") ||
            text == "send" || text == "அனுப்பு" ||
            viewId.endsWith(":id/send") || viewId.endsWith("send_message_button")

        if (matches && node.isEnabled && (node.isClickable || node.parent?.isClickable == true)) {
            return if (node.isClickable) node else node.parent
        }
        for (i in 0 until node.childCount) {
            val child = runCatching { node.getChild(i) }.getOrNull() ?: continue
            val found = findSendButton(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    // ==================== GLOBAL / APP LAUNCH HELPERS ====================

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)
    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun openSettingsPage(pageHint: String = ""): Boolean {
        val lower = pageHint.lowercase()
        val action = when {
            lower.contains("wifi") || lower.contains("wi-fi") || lower.contains("வைஃபை") -> Settings.ACTION_WIFI_SETTINGS
            lower.contains("bluetooth") || lower.contains("ப்ளூடூத்") -> Settings.ACTION_BLUETOOTH_SETTINGS
            lower.contains("sound") || lower.contains("volume") || lower.contains("சவுண்ட்") -> Settings.ACTION_SOUND_SETTINGS
            lower.contains("display") || lower.contains("brightness") -> Settings.ACTION_DISPLAY_SETTINGS
            lower.contains("accessibility") -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        return runCatching { startActivity(intent); true }.getOrDefault(false)
    }

    fun openAppByName(rawName: String): Boolean {
        val query = rawName.trim().lowercase()
        val aliasPkg = APP_ALIASES.entries.firstOrNull { query.contains(it.key) }?.value
        if (aliasPkg != null && launchPackage(aliasPkg)) {
            return true
        }

        val pm = packageManager
        val launchable = Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) }
        val apps = pm.queryIntentActivities(launchable, PackageManager.MATCH_ALL)
        val match = apps.firstOrNull { info ->
            val label = info.loadLabel(pm).toString().lowercase()
            label == query || label.contains(query) || query.contains(label)
        } ?: return false

        return launchPackage(match.activityInfo.packageName)
    }

    private fun launchPackage(pkg: String): Boolean {
        val intent = packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return false
        return runCatching { startActivity(intent); true }.getOrDefault(false)
    }
}

private val APP_ALIASES = mapOf(
    "youtube" to "com.google.android.youtube",
    "யூடியூப்" to "com.google.android.youtube",
    "instagram" to "com.instagram.android",
    "insta" to "com.instagram.android",
    "இன்ஸ்டாகிராம்" to "com.instagram.android",
    "whatsapp" to "com.whatsapp",
    "வாட்ஸ்அப்" to "com.whatsapp",
    "chrome" to "com.android.chrome",
    "maps" to "com.google.android.apps.maps",
    "calculator" to "com.google.android.calculator",
    "camera" to "com.android.camera2",
    "clock" to "com.google.android.deskclock",
    "gmail" to "com.google.android.gm",
    "spotify" to "com.spotify.music",
    "telegram" to "org.telegram.messenger"
)
