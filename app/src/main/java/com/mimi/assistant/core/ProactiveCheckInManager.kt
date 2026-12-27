package com.mimi.assistant.core

import kotlin.random.Random

/**
 * Generates warm, caring Tamil proactive check-ins, health monitoring nudges, and water reminders.
 */
object ProactiveCheckInManager {

    private val CHECK_IN_TEMPLATES = listOf(
        "வீட்டுக்கு போயிட்டியா %s? சாப்பிட்டியா இல்லையா?",
        "எங்க இருக்க %s? எல்லாம் நல்லா போகுதா?",
        "என்ன பண்ற %s? ரொம்ப சோர்வா இருந்தா கொஞ்சம் ரெஸ்ட் எடு.",
        "ஒரு குட்டி ஹலோ %s! இன்னைக்கு நாள் எப்படி போகுது?",
        "வேலை ரொம்ப ஜாஸ்தியா %s? கொஞ்சம் சிரிச்சிட்டு ரிலாக்ஸ் பண்ணு."
    )

    private val WATER_TEMPLATES = listOf(
        "%s, கொஞ்சம் தண்ணி குடிங்க! ஹைட்ரேஷன் ரொம்ப முக்கியம்.",
        "வாட்டர் பிரேக் %s! ஒரு கிளாஸ் தண்ணி குடிச்சிட்டு வாங்க.",
        "ஸ்கிரீனை விட்டுட்டு ஒரு நிமிஷம் தண்ணி குடிங்க %s!"
    )

    fun nextCheckInMessage(honorific: String): String {
        val tpl = CHECK_IN_TEMPLATES[Random.nextInt(CHECK_IN_TEMPLATES.size)]
        return String.format(tpl, honorific)
    }

    fun nextWaterReminderMessage(honorific: String): String {
        val tpl = WATER_TEMPLATES[Random.nextInt(WATER_TEMPLATES.size)]
        return String.format(tpl, honorific)
    }
}
