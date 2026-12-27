package com.mimi.assistant.core

import java.util.Calendar

/**
 * Parses natural Tamil, Tanglish, and English commands for:
 *  - Saving/recalling personal facts & item locations ("bike key is upstairs")
 *  - Setting smart 3-stage reminders ("tomorrow at 10:00 AM", "நாளைக்கு காலை 10 மணிக்கு")
 *  - Temporary Quiet commands ("மதியம் 1 மணி வரை பேசாத", "don't speak until 1 pm")
 */
object MemoryAndReminderParser {

    data class MemorySaveRequest(val key: String, val value: String)
    data class MemoryRecallRequest(val query: String)
    data class ReminderRequest(val title: String, val targetTimeMillis: Long)
    data class QuietUntilRequest(val untilMillis: Long)

    // ==================== TEMPORARY QUIET ====================

    fun parseQuietUntil(raw: String, nowMillis: Long = System.currentTimeMillis()): QuietUntilRequest? {
        val text = raw.trim().lowercase()
        val isQuietIntent = text.contains("பேசாத") ||
            text.contains("அமைதியா") ||
            text.contains("pesatha") ||
            text.contains("pesadha") ||
            text.contains("quiet until") ||
            text.contains("silent until") ||
            text.contains("don't speak until") ||
            text.contains("do not speak until") ||
            text.contains("mute until")

        if (!isQuietIntent) return null

        // Check duration forms: "30 minutes", "1 hour", "30 நிமிடம்"
        val minMatch = Regex("(\\d{1,3})\\s*(நிமிடம்|நிமிஷம்|min|mins|minute|minutes)").find(text)
        if (minMatch != null) {
            val mins = minMatch.groupValues[1].toLongOrNull() ?: return null
            return QuietUntilRequest(nowMillis + mins * 60_000L)
        }
        val hrMatch = Regex("(\\d{1,2})\\s*(மணி\\s*நேரம்|hour|hours|hr|hrs)").find(text)
        if (hrMatch != null) {
            val hrs = hrMatch.groupValues[1].toLongOrNull() ?: return null
            return QuietUntilRequest(nowMillis + hrs * 3_600_000L)
        }

        val parsed = parseClockTime(text, nowMillis, defaultNextOccurrence = true) ?: return null
        return QuietUntilRequest(parsed)
    }

    // ==================== MEMORY SAVE / RECALL ====================

    fun parseMemorySave(raw: String): MemorySaveRequest? {
        val text = raw.trim()
        val lower = text.lowercase()

        // Explicit English: "remember (that) X is Y"
        val enRegex = Regex("^(?:please\\s+)?remember(?:\\s+that)?\\s+(?:my\\s+)?(.+?)\\s+(?:is|are|was)\\s+(.+)$", RegexOption.IGNORE_CASE)
        enRegex.find(text)?.let {
            return MemorySaveRequest(it.groupValues[1].trim(), it.groupValues[2].trim())
        }

        // Tanglish / Tamil: "nyabagam vachiko my bike key upstairs la irukku"
        val explicitPrefix = listOf("ஞாபகம் வச்சுக்கோ", "ஞாபகம் வச்சுக்க", "save pannu", "note panniko", "save this")
        for (prefix in explicitPrefix) {
            if (lower.startsWith(prefix)) {
                val body = text.substring(prefix.length).trim().trimStart(':', '-', ' ')
                return splitFact(body)
            }
        }

        // Natural Tamil/Tanglish location statement: "என் பைக் கீ மாடியில் இருக்கு" / "bike key madiyila irukku"
        if ((lower.contains("இருக்கு") || lower.contains("வச்சிருக்கேன்") || lower.contains("irukku") || lower.contains("vechirukken")) &&
            !lower.contains("?") && !lower.contains("எங்க") && !lower.contains("enga")
        ) {
            val cleaned = text
                .replace(Regex("^(என்|என்னோட|en|ennoda|my)\\s+", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s*(இருக்கு|வச்சிருக்கேன்|இருக்கிறது|irukku|vechirukken)\\.?$", RegexOption.IGNORE_CASE), "")
                .trim()
            val parts = cleaned.split(Regex("\\s+"), limit = 4)
            if (parts.size >= 2) {
                // e.g. "பைக் கீ மாடியில" -> key="பைக் கீ", value="மாடியில இருக்கு"
                val key = if (parts.size >= 3) parts.take(2).joinToString(" ") else parts.first()
                val value = if (parts.size >= 3) parts.drop(2).joinToString(" ") + " இருக்கு" else parts.last() + " இருக்கு"
                return MemorySaveRequest(key, value)
            }
        }

        return null
    }

    private fun splitFact(body: String): MemorySaveRequest? {
        if (body.isBlank()) return null
        val isMatch = Regex("^(.+?)\\s+(?:is|are|=|:)\\s+(.+)$", RegexOption.IGNORE_CASE).find(body)
        if (isMatch != null) {
            return MemorySaveRequest(isMatch.groupValues[1].trim(), isMatch.groupValues[2].trim())
        }
        val words = body.split(Regex("\\s+"))
        return if (words.size >= 3) {
            MemorySaveRequest(words.take(2).joinToString(" "), words.drop(2).joinToString(" "))
        } else {
            MemorySaveRequest(body, body)
        }
    }

    fun parseMemoryRecall(raw: String): MemoryRecallRequest? {
        val text = raw.trim()
        val lower = text.lowercase()

        val enMatch = Regex("(?:where is|where's|what is|recall|find)\\s+(?:my\\s+)?(.+?)\\??$", RegexOption.IGNORE_CASE).find(text)
        if (enMatch != null) {
            return MemoryRecallRequest(enMatch.groupValues[1].trim())
        }

        if (lower.contains("எங்க இருக்கு") || lower.contains("எங்கே இருக்கு") || lower.contains("enga irukku") || lower.contains("where")) {
            val cleaned = text
                .replace(Regex("(என்|என்னோட|en|ennoda|my)\\s+", RegexOption.IGNORE_CASE), "")
                .replace(Regex("(எங்க|எங்கே|enga|engae|irukku|இருக்கு|where|is|\\?)", RegexOption.IGNORE_CASE), "")
                .trim()
            if (cleaned.length >= 2) {
                return MemoryRecallRequest(cleaned)
            }
        }
        return null
    }

    // ==================== 3-STAGE REMINDER PARSING ====================

    fun parseReminder(raw: String, nowMillis: Long = System.currentTimeMillis()): ReminderRequest? {
        val text = raw.trim()
        val lower = text.lowercase()

        val isReminder = lower.contains("remind") ||
            lower.contains("reminder") ||
            lower.contains("alarm") ||
            lower.contains("ஞாபகப்படுத்து") ||
            lower.contains("ரிமைண்டர்") ||
            lower.contains("nyabagam") ||
            lower.contains("nyabagapaduthu") ||
            lower.contains("நினைவுபடுத்து")

        if (!isReminder) return null

        val targetMillis = parseClockTime(lower, nowMillis, defaultNextOccurrence = true)
            ?: parseRelativeDuration(lower, nowMillis)
            ?: return null

        var title = text
            .replace(Regex("(?i)(remind me to|remind me|set a?\\s*reminder(?:\\s+for|\\s+to)?|ஞாபகப்படுத்து|ரிமைண்டர்\\s*(வை|செட் பண்ணு)?|நினைவுபடுத்து|nyabagapaduthu|tomorrow|today|நாளைக்கு|நாளை|இன்னைக்கு|இன்று|at|மணிக்கு|மணி|காலை|மதியம்|மாலை|இரவு|\\d{1,2}(?::\\d{2})?\\s*(?:am|pm|a\\.m\\.|p\\.m\\.)?)"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (title.isBlank()) title = "நீங்க சொன்ன டாஸ்க்"
        return ReminderRequest(title = title, targetTimeMillis = targetMillis)
    }

    private fun parseRelativeDuration(lower: String, nowMillis: Long): Long? {
        val minMatch = Regex("(?:in|after)?\\s*(\\d{1,3})\\s*(நிமிடம்|நிமிஷம்|min|mins|minute|minutes)").find(lower)
        if (minMatch != null) {
            val mins = minMatch.groupValues[1].toLongOrNull() ?: return null
            return nowMillis + mins * 60_000L
        }
        val hrMatch = Regex("(?:in|after)?\\s*(\\d{1,2})\\s*(மணி\\s*நேரம்|hour|hours|hr|hrs)").find(lower)
        if (hrMatch != null) {
            val hrs = hrMatch.groupValues[1].toLongOrNull() ?: return null
            return nowMillis + hrs * 3_600_000L
        }
        return null
    }

    private fun parseClockTime(lower: String, nowMillis: Long, defaultNextOccurrence: Boolean): Long? {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }

        val isTomorrow = lower.contains("tomorrow") || lower.contains("நாளைக்கு") || lower.contains("நாளை") || lower.contains("nalaikku") || lower.contains("naalai")
        if (isTomorrow) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }

        val timeRegex = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|a\\.m\\.|p\\.m\\.|மணிக்கு|மணி)?", RegexOption.IGNORE_CASE)
        val match = timeRegex.findAll(lower).firstOrNull { m ->
            val hasPeriod = m.groupValues[3].isNotBlank()
            val hasColon = m.groupValues[2].isNotBlank()
            val h = m.groupValues[1].toIntOrNull() ?: 99
            (hasPeriod || hasColon) && h in 0..23
        } ?: return null

        var hour = match.groupValues[1].toIntOrNull() ?: return null
        val minute = match.groupValues[2].toIntOrNull() ?: 0
        val suffix = match.groupValues[3].lowercase()

        val hasTamilAfternoon = lower.contains("மதியம்") || lower.contains("மாலை") || lower.contains("இரவு") ||
            lower.contains("madhiyam") || lower.contains("saayangaalam") || lower.contains("night") || lower.contains("evening")
        val hasTamilMorning = lower.contains("காலை") || lower.contains("kaalai") || lower.contains("morning")

        when {
            suffix.startsWith("p") -> if (hour in 1..11) hour += 12
            suffix.startsWith("a") -> if (hour == 12) hour = 0
            hasTamilAfternoon -> if (hour in 1..11) hour += 12
            hasTamilMorning -> if (hour == 12) hour = 0
        }

        cal.set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
        cal.set(Calendar.MINUTE, minute.coerceIn(0, 59))
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)

        if (!isTomorrow && defaultNextOccurrence && cal.timeInMillis <= nowMillis) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        return cal.timeInMillis
    }
}
