package com.mimi.assistant.core

import android.content.Context
import com.mimi.assistant.core.LlamaLog
import com.mimi.assistant.data.AiProvider
import com.mimi.assistant.data.MimiDatabaseHelper
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.llm.CloudAiClient
import com.mimi.assistant.llm.LlamaEngine
import com.mimi.assistant.llm.PromptBuilder
import com.mimi.assistant.receivers.ReminderScheduler
import com.mimi.assistant.services.MimiAccessibilityService
import com.mimi.assistant.services.MimiNotificationListenerService
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Clean command router bridging user input (voice or chat) to:
 *  1. Active confirmation flows (Messaging / Calling / YouTube)
 *  2. Temporary quiet mode ("மதியம் 1 மணி வரை பேசாத")
 *  3. Smart 3-stage reminders (SQLite + AlarmManager)
 *  4. Local memory save / recall (SQLite)
 *  5. Accessibility automation (open apps, Reels/Shorts scroll, double-tap like, Settings)
 *  6. Notification reading in Tamil
 *  7. Offline Gemma 2B Q4 inference via LlamaEngine (with strict honesty fallback)
 */
class CommandRouter(
    private val context: Context,
    private val prefs: MimiPrefs,
    private val db: MimiDatabaseHelper,
    private val quietModeManager: QuietModeManager,
    private val actionFlow: ActionFlowStateMachine,
    private val llm: LlamaEngine,
    private val cloud: CloudAiClient? = null
) {

    data class RouteResult(
        val reply: String,
        val allowSpeak: Boolean = true,
        val handledLocally: Boolean = true
    )

    suspend fun route(userText: String, onStreamToken: ((String) -> Unit)? = null): RouteResult {
        val text = userText.trim()
        val lower = text.lowercase()
        val honorific = prefs.honorific

        if (text.isEmpty()) {
            return RouteResult("சொல்லுங்க $honorific, நான் கேக்குறேன்.")
        }

        // 1. Continue active multi-step confirmation flow if one is in progress
        if (actionFlow.isInFlow()) {
            val reply = actionFlow.handleTurn(text, honorific)
            return RouteResult(reply)
        }

        // 2. Temporary Quiet Command ("மதியம் 1 மணி வரை பேசாத")
        MemoryAndReminderParser.parseQuietUntil(text)?.let { req ->
            quietModeManager.setQuietUntil(req.untilMillis)
            val untilStr = quietModeManager.formatTime(req.untilMillis)
            return RouteResult(
                reply = "சரி $honorific, $untilStr வரை பேச மாட்டேன். முக்கியமான டாஸ்க் notifications மட்டும் அமைதியா அனுப்புறேன்.",
                allowSpeak = false
            )
        }

        // Resume speaking command
        if (lower.contains("இப்போ பேசலாம்") || lower.contains("பேசு மிமி") || lower.contains("unmute") || lower.contains("resume voice")) {
            quietModeManager.clearQuietUntil()
            return RouteResult("சூப்பர் $honorific! திரும்ப பேச ஆரம்பிச்சுட்டேன். என்ன பண்ணலாம்?")
        }

        // 3. Interactive Messaging / Calling / YouTube flows (mandatory confirmation)
        if (isMessageCommand(lower)) {
            val app = if (lower.contains("sms") || lower.contains("text message")) "sms" else "whatsapp"
            return RouteResult(actionFlow.startMessagingFlow(app))
        }
        if (isCallCommand(lower)) {
            return RouteResult(actionFlow.startCallingFlow())
        }
        if (isYouTubeSearchCommand(lower)) {
            val directQuery = extractDirectYouTubeQuery(text)
            return if (directQuery != null) {
                actionFlow.openYouTubeSearch(directQuery)
                RouteResult("YouTube-ல \"$directQuery\" சர்ச் பண்றேன் $honorific!")
            } else {
                RouteResult(actionFlow.startYouTubeFlow())
            }
        }

        // 4. Accessibility gesture automation (Shorts/Reels scroll, double-tap like, Settings, Open App)
        if (lower.contains("scroll") || lower.contains("next short") || lower.contains("next reel") ||
            lower.contains("அடுத்த ரீல்") || lower.contains("அடுத்த ஷார்ட்") || lower.contains("ஸ்க்ரோல்") ||
            lower.contains("கீழ தள்ளு")
        ) {
            val ok = MimiAccessibilityService.instance?.scrollNextShortOrReel() ?: false
            return RouteResult(
                if (ok) "அடுத்த வீடியோவுக்கு போயிட்டேன் $honorific!"
                else "இத பண்ண Settings-ல Mimi Accessibility Service ON பண்ணுங்க $honorific."
            )
        }

        if (lower.contains("previous reel") || lower.contains("previous short") || lower.contains("முந்தைய")) {
            val ok = MimiAccessibilityService.instance?.scrollPreviousShortOrReel() ?: false
            return RouteResult(
                if (ok) "முந்தைய வீடியோவுக்கு போயிட்டேன் $honorific."
                else "Accessibility Service ON பண்ணுங்க $honorific."
            )
        }

        if (lower.contains("double tap") || lower.contains("like podu") || lower.contains("லைக் போடு") ||
            lower.contains("like this") || lower.contains("லைக் பண்ணு")
        ) {
            val ok = MimiAccessibilityService.instance?.doubleTapLike() ?: false
            return RouteResult(
                if (ok) "டபுள் டேப் லைக் போட்டாச்சு $honorific!"
                else "லைக் போட Accessibility Service ON பண்ணுங்க $honorific."
            )
        }

        if (lower.contains("open settings") || lower.contains("செட்டிங்ஸ் ஓபன்") ||
            lower.contains("settings open") || lower.contains("வைஃபை செட்டிங்") || lower.contains("bluetooth settings")
        ) {
            val ok = MimiAccessibilityService.instance?.openSettingsPage(lower) ?: run {
                val intent = android.content.Intent(android.provider.Settings.ACTION_SETTINGS).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { context.startActivity(intent); true }.getOrDefault(false)
            }
            return RouteResult(if (ok) "Settings open பண்ணிட்டேன் $honorific." else "Settings open பண்ண முடியல $honorific. மறுபடி try பண்ணுங்க.")
        }

        extractOpenAppName(text)?.let { appName ->
            val ok = MimiAccessibilityService.instance?.openAppByName(appName)
                ?: openAppWithoutAccessibility(appName)
            return RouteResult(
                if (ok) "$appName open பண்ணிட்டேன் $honorific!"
                else "\"$appName\" ஆப் என் போன்ல கிடைக்கல $honorific."
            )
        }

        // 5. Notification reader (Tamil voice)
        if (lower.contains("notification") || lower.contains("நோட்டிபிகேஷன்") || lower.contains("புதிய மெசேஜ் இருக்கா")) {
            return if (!MimiNotificationListenerService.isPermissionGranted(context)) {
                RouteResult("நோட்டிபிகேஷன் படிக்க Settings-ல Notification Access ON பண்ணுங்க $honorific.")
            } else {
                RouteResult(MimiNotificationListenerService.buildTamilSummary(honorific))
            }
        }

        // 6. Smart 3-Stage Reminders
        MemoryAndReminderParser.parseReminder(text)?.let { req ->
            val id = db.insertReminder(req.title, req.targetTimeMillis)
            db.getReminderById(id)?.let { entry ->
                ReminderScheduler.scheduleThreeStageReminder(context, entry)
            }
            val timeStr = quietModeManager.formatTime(req.targetTimeMillis)
            return RouteResult(
                "சரி $honorific! \"${req.title}\" ரிமைண்டர் செட் பண்ணிட்டேன் ($timeStr).\n" +
                    "• 1 மணி நேரம் முன்னாடி: அமைதியான notification\n" +
                    "• 12 நிமிஷம் முன்னாடி: தமிழ்ல வாய்ஸ் அலர்ட்\n" +
                    "• $timeStr-க்கு: இறுதி அலர்ட்"
            )
        }

        // 7. Memory Recall
        MemoryAndReminderParser.parseMemoryRecall(text)?.let { req ->
            val hits = db.searchMemories(req.query)
            if (hits.isNotEmpty()) {
                val best = hits.first()
                return RouteResult("$honorific, நீங்க சொன்னபடி \"${best.key}\" — ${best.value}.")
            }
            // Nothing saved locally: let the active brain answer, or say it plainly.
            val cloudActive = prefs.aiProvider != AiProvider.LOCAL_GGUF
            if (!cloudActive && !llm.isLoaded) {
                return RouteResult("$honorific, அது என் ஞாபகத்துல இல்ல. \"ஞாபகம் வச்சுக்கோ ...\" னு சொன்னா save பண்ணுவேன்.")
            }
        }

        // 8. Memory Save (item locations & personal facts)
        MemoryAndReminderParser.parseMemorySave(text)?.let { req ->
            db.saveMemory(req.key, req.value)
            return RouteResult("நல்லது $honorific, ஞாபகம் வச்சுக்கிட்டேன்: \"${req.key}\" -> ${req.value}.")
        }

        val cloudActive = prefs.aiProvider != AiProvider.LOCAL_GGUF
        val forceEnglish = PromptBuilder.isExplicitEnglishRequested(text)

        // Quick caring greeting shortcuts when the local model isn't loaded yet
        if (!cloudActive && !llm.isLoaded) {
            return RouteResult(buildOfflineFallbackReply(text, lower, honorific))
        }

        val memories = db.getAllMemories()
        val history = db.getRecentChatMessages(limit = 8)

        // 10a. Optional cloud AI provider (user-chosen in Settings with their own saved key)
        if (cloudActive) {
            val provider = prefs.aiProvider
            val systemPrompt = PromptBuilder.buildSystemInstructions(honorific, forceEnglish, memories)
            if (cloud == null) {
                return RouteResult("Cloud AI client தயார் இல்ல. Settings-ல provider மறுபடி save பண்ணுங்க $honorific.", handledLocally = false)
            }
            val cloudResult = cloud.generateReply(systemPrompt, honorific, history, text, onStreamToken)
            return if (cloudResult.ok && cloudResult.text.isNotBlank()) {
                RouteResult(cloudResult.text, handledLocally = false)
            } else {
                val reason = cloudResult.error.ifBlank { "${provider.label} reply இல்ல" }
                RouteResult("$honorific, $reason", handledLocally = false)
            }
        }

        // 10b. Local Gemma 2B Q4 inference via llama.cpp (off-thread, with hard timeout)
        val prompt = PromptBuilder.buildGemmaPrompt(text, honorific, memories, history)
        val response = try {
            withTimeoutOrNull(LlamaEngine.DEFAULT_TIMEOUT_MS + 5_000L) {
                llm.generate(
                    prompt = prompt,
                    maxTokens = 220,
                    temperature = 0.65f,
                    topP = 0.9f,
                    onToken = onStreamToken
                )
            } ?: run {
                llm.cancelGeneration()
                LlamaLog.add("CommandRouter", "Local generation timed out")
                null
            }
        } catch (t: Throwable) {
            LlamaLog.add("CommandRouter", "Local generation error: ${t.message}")
            ""
        }
        val trimmed = response?.trim().orEmpty()

        return when {
            trimmed.isNotEmpty() -> RouteResult(trimmed, handledLocally = false)
            response == null -> RouteResult("$honorific, மாடல் யோசிக்க நேரம் ஆயிடுச்சு. சிறிய கேள்வியா மறுபடி கேளுங்க.", handledLocally = false)
            llm.lastError.isNotBlank() -> RouteResult("$honorific, மாடல் பதில் தரல: ${llm.lastError.take(120)}", handledLocally = false)
            else -> RouteResult("$honorific, மாடல் பதில் உருவாகல. மறுபடி கேட்டு பாருங்க.", handledLocally = false)
        }
    }

    private fun buildOfflineFallbackReply(text: String, lower: String, honorific: String): String {
        val forceEnglish = PromptBuilder.isExplicitEnglishRequested(text)
        return when {
            lower in listOf("hi", "hello", "hey", "hey mimi", "வணக்கம்", "ஹாய்", "ஹே மிமி") ->
                if (forceEnglish) "Hey $honorific! I'm ready — connect a Gemma 2B Q4 .gguf model in Settings for full chat."
                else "வணக்கம் $honorific! நான் இங்கே தான் இருக்கேன். முழு சாட் பேச Downloads/MimiModel-ல Gemma 2B Q4 .gguf மாடல் connect பண்ணுங்க!"

            lower.contains("தண்ணி") || lower.contains("water") ->
                ProactiveCheckInManager.nextWaterReminderMessage(honorific)

            lower.contains("எப்படி இருக்க") || lower.contains("how are you") ->
                "நான் சூப்பரா இருக்கேன் $honorific! நீங்க சாப்பிட்டீங்களா? தண்ணி குடிங்க."

            lower.contains("joke") || lower.contains("காமெடி") || lower.contains("சிரிக்க") ->
                "ஒரு குட்டி காமெடி $honorific: ஆஃப்லைன்ல இருக்கறதால எனக்கு Wi-Fi கவலையே இல்ல... உங்களுக்கு சார்ஜர் கவலை மட்டும்தான்!"

            else -> {
                if (!llm.hasRealBackend) {
                    "Gemma 2B Q4 மாடல் இன்னும் connect ஆகல $honorific. Settings-ல Downloads/MimiModel select பண்ணுங்க (Reminders, Memory, Accessibility, Notifications இப்பவே work ஆகும்!)."
                } else if (!llm.isLoaded) {
                    "Gemma 2B Q4 மாடல் இன்னும் load ஆகல $honorific. Settings-ல Re-scan பண்ணி மாடல் connect பண்ணுங்க."
                } else {
                    PromptBuilder.HONESTY_FALLBACK_TA
                }
            }
        }
    }

    private fun isMessageCommand(lower: String): Boolean {
        return lower.contains("send message") || lower.contains("send a message") ||
            lower.contains("whatsapp message") || lower.contains("sms") ||
            lower.contains("மெசேஜ் பண்ணு") || lower.contains("மெசேஜ் அனுப்பு") ||
            lower.contains("message pannu") || lower.contains("message anuppu")
    }

    private fun isCallCommand(lower: String): Boolean {
        return lower == "call" || lower.contains("call pannu") || lower.contains("make a call") ||
            lower.contains("கால் பண்ணு") || lower.contains("போன் பண்ணு") || lower.startsWith("call ")
    }

    private fun isYouTubeSearchCommand(lower: String): Boolean {
        return lower.contains("youtube") || lower.contains("யூடியூப்") ||
            lower.contains("சாங் சர்ச்") || lower.contains("song search") ||
            lower.contains("பாட்டு போடு") || lower.contains("paattu podu")
    }

    private fun extractDirectYouTubeQuery(text: String): String? {
        val patterns = listOf(
            Regex("(?i)(?:search|play)\\s+(.+?)\\s+(?:on|in)\\s+youtube"),
            Regex("(?i)youtube(?:-?ல| la| il)?\\s+(.+?)\\s*(?:search|சர்ச்|play|போடு|பண்ணு)?$")
        )
        for (p in patterns) {
            val m = p.find(text)
            if (m != null) {
                val q = m.groupValues[1].trim()
                if (q.length >= 2 && !q.equals("open", true) && !q.equals("ஓபன்", true)) {
                    return q
                }
            }
        }
        return null
    }

    private fun extractOpenAppName(text: String): String? {
        val en = Regex("(?i)^(?:open|launch)\\s+(.+)$").find(text.trim())
        if (en != null) return en.groupValues[1].trim()
        val ta = Regex("^(.+?)\\s*(?:ஓபன் பண்ணு|திற|open pannu)$", RegexOption.IGNORE_CASE).find(text.trim())
        if (ta != null) return ta.groupValues[1].trim()
        return null
    }

    private fun openAppWithoutAccessibility(appName: String): Boolean {
        val q = appName.trim().lowercase()
        val pkg = when {
            q.contains("youtube") || q.contains("யூடியூப்") -> "com.google.android.youtube"
            q.contains("instagram") || q.contains("insta") || q.contains("இன்ஸ்டா") -> "com.instagram.android"
            q.contains("whatsapp") || q.contains("வாட்ஸ்அப்") -> "com.whatsapp"
            q.contains("chrome") -> "com.android.chrome"
            q.contains("maps") -> "com.google.android.apps.maps"
            q.contains("spotify") -> "com.spotify.music"
            q.contains("telegram") -> "org.telegram.messenger"
            else -> {
                val pm = context.packageManager
                val apps = pm.getInstalledApplications(0)
                apps.firstOrNull {
                    pm.getApplicationLabel(it).toString().lowercase().contains(q)
                }?.packageName ?: return false
            }
        }
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
            addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        } ?: return false
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }
}
