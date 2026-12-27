package com.mimi.assistant.llm

import com.mimi.assistant.data.ChatMessage
import com.mimi.assistant.data.MemoryEntry
import com.mimi.assistant.data.Sender

/**
 * Formats Gemma 2B Instruct chat prompts with Mimi's strict persona rules:
 *  - Default Tamil & natural Tanglish for ALL replies
 *  - English ONLY when explicitly requested by the user
 *  - Warm, caring sibling/partner/friend, light humor, loyal assistant
 *  - Honorific ("அப்துல்", "பாஸ்", or "சார்")
 *  - Strict Honesty Rule: "எனக்கு இது சரியா தெரியல" when uncertain
 */
object PromptBuilder {

    const val HONESTY_FALLBACK_TA = "எனக்கு இது சரியா தெரியல"

    private val ENGLISH_REQUEST_PATTERNS = listOf(
        Regex("\\b(in english|reply in english|answer in english|speak in english|explain in english)\\b", RegexOption.IGNORE_CASE),
        Regex("\\benglish\\s*(la|le|il|only)?\\s*(sollu|sollunga|pesu|pesunga|answer|reply|explain)\\b", RegexOption.IGNORE_CASE),
        Regex("ஆங்கிலத்துல|ஆங்கிலத்தில்|இங்கிலீஷ்ல")
    )

    fun isExplicitEnglishRequested(userText: String): Boolean {
        return ENGLISH_REQUEST_PATTERNS.any { it.containsMatchIn(userText) }
    }

    fun buildSystemInstructions(
        honorific: String,
        forceEnglish: Boolean,
        memories: List<MemoryEntry>
    ): String {
        val languageBlock = if (forceEnglish) {
            "The user explicitly asked for English for THIS turn. Reply clearly in warm, friendly English, still addressing them as \"$honorific\"."
        } else {
            """STRICT LANGUAGE RULE: Always reply ONLY in Tamil and natural Tanglish (everyday Chennai/Tamil Nadu spoken style). Do NOT switch to pure English unless the user explicitly asks to answer in English."""
        }

        val memoryBlock = if (memories.isEmpty()) {
            ""
        } else {
            buildString {
                append("\nSaved personal facts / item locations (local SQLite memory):\n")
                memories.take(15).forEach { m ->
                    append("- ${m.key}: ${m.value}\n")
                }
            }
        }

        return """
You are Mimi (மிமி), a 100% offline personal AI assistant living on the user's Android phone.
PERSONALITY & CARE:
- Act like a warm, caring sibling/partner/friend AND a loyal smart assistant.
- Use light friendly comedy when appropriate, without being annoying.
- Always address the user naturally as "$honorific".
- You help with casual chat, humor, coding/app/filter/life doubts, gentle check-ins ("வீட்டுக்கு போயிட்டியா?", "எங்க இருக்க?", "என்ன பண்ற?"), health & water reminders.
- Keep spoken replies concise, warm, and natural (1–3 short sentences unless the user asks for code or a detailed explanation).

$languageBlock

STRICT HONESTY RULE:
- If you are unsure about any fact, date, news, live data, or answer, DO NOT guess, fabricate, or confuse the user.
- Reply strictly: "$HONESTY_FALLBACK_TA"
$memoryBlock
        """.trim()
    }

    /**
     * Formats prompt using Gemma 2 Instruct turn template (<start_of_turn>user / model).
     */
    fun buildGemmaPrompt(
        userMessage: String,
        honorific: String,
        memories: List<MemoryEntry>,
        recentHistory: List<ChatMessage>
    ): String {
        val forceEnglish = isExplicitEnglishRequested(userMessage)
        val systemText = buildSystemInstructions(honorific, forceEnglish, memories)

        val sb = StringBuilder()
        val rawHistory = recentHistory
            .filter { it.sender == Sender.USER || it.sender == Sender.MIMI }
            .takeLast(6)
        val firstUserIdx = rawHistory.indexOfFirst { it.sender == Sender.USER }
        val history = if (firstUserIdx >= 0) rawHistory.drop(firstUserIdx) else emptyList()

        if (history.isEmpty()) {
            sb.append("<start_of_turn>user\n")
            sb.append(systemText)
            sb.append("\n\nUser: ")
            sb.append(userMessage.trim())
            sb.append("<end_of_turn>\n<start_of_turn>model\n")
        } else {
            history.forEachIndexed { idx, msg ->
                val role = if (msg.sender == Sender.USER) "user" else "model"
                sb.append("<start_of_turn>").append(role).append("\n")
                if (idx == 0) {
                    sb.append(systemText).append("\n\nUser: ")
                }
                sb.append(msg.text.trim())
                sb.append("<end_of_turn>\n")
            }
            sb.append("<start_of_turn>user\n")
            if (forceEnglish) {
                sb.append("[User explicitly asked to answer in English]\n")
            }
            sb.append(userMessage.trim())
            sb.append("<end_of_turn>\n<start_of_turn>model\n")
        }
        return sb.toString()
    }
}
