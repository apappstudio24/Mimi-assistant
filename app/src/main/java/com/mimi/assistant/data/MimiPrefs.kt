package com.mimi.assistant.data

import android.content.Context
import android.content.SharedPreferences

/**
 * Local SharedPreferences store for Mimi Assistant settings.
 * 100% offline, device-local only.
 */
class MimiPrefs(context: Context) {

    companion object {
        private const val PREFS_NAME = "mimi_assistant_prefs"

        private const val KEY_MASTER_ENABLED = "master_enabled"
        private const val KEY_HONORIFIC = "honorific"
        private const val KEY_MODEL_PATH = "model_path"
        private const val KEY_MODEL_TREE_URI = "model_tree_uri"
        private const val KEY_CONTEXT_SIZE = "context_size"

        private const val KEY_SPEAK_IN_SILENT = "speak_in_silent"
        private const val KEY_QUIET_UNTIL = "quiet_until"
        private const val KEY_AUTO_SILENT_MINUTES = "auto_silent_minutes"
        private const val KEY_AUTO_SILENT_ACTIVE = "auto_silent_active"
        private const val KEY_LAST_INTERACTION = "last_interaction"
        private const val KEY_SCREEN_OFF_AT = "screen_off_at"

        private const val KEY_TTS_VOICE_NAME = "tts_voice_name"
        private const val KEY_TTS_RATE = "tts_rate"
        private const val KEY_TTS_PITCH = "tts_pitch"
        private const val KEY_HANDS_FREE_LOOP = "hands_free_loop"
        private const val KEY_WAKE_WORD_ENABLED = "wake_word_enabled"

        private const val KEY_PROACTIVE_CHECKIN = "proactive_checkin"
        private const val KEY_WATER_REMINDER = "water_reminder"
        private const val KEY_WATER_INTERVAL_MIN = "water_interval_min"

        private const val KEY_AI_PROVIDER = "ai_provider"
        private const val KEY_CLOUD_MODEL = "cloud_model"
        private const val KEY_CLOUD_BASE_URL = "cloud_base_url"

        val HONORIFIC_OPTIONS = listOf("பாஸ்", "அப்துல்", "சார்")

        fun defaultCloudModel(provider: AiProvider): String = when (provider) {
            AiProvider.GEMINI -> "gemini-2.0-flash"
            AiProvider.OPENAI_COMPATIBLE -> "gpt-4o-mini"
            AiProvider.ANTHROPIC -> "claude-3-5-haiku-latest"
            AiProvider.LOCAL_GGUF -> ""
        }

        fun defaultCloudBaseUrl(provider: AiProvider): String = when (provider) {
            AiProvider.OPENAI_COMPATIBLE -> "https://api.openai.com/v1"
            AiProvider.GEMINI -> "https://generativelanguage.googleapis.com"
            AiProvider.ANTHROPIC -> "https://api.anthropic.com"
            AiProvider.LOCAL_GGUF -> ""
        }
    }

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var masterEnabled: Boolean
        get() = prefs.getBoolean(KEY_MASTER_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_MASTER_ENABLED, value).apply()

    var honorific: String
        get() = prefs.getString(KEY_HONORIFIC, "பாஸ்") ?: "பாஸ்"
        set(value) = prefs.edit().putString(KEY_HONORIFIC, value).apply()

    var modelPath: String?
        get() = prefs.getString(KEY_MODEL_PATH, null)
        set(value) = prefs.edit().putString(KEY_MODEL_PATH, value).apply()

    var modelTreeUri: String?
        get() = prefs.getString(KEY_MODEL_TREE_URI, null)
        set(value) = prefs.edit().putString(KEY_MODEL_TREE_URI, value).apply()

    var contextSize: Int
        get() = prefs.getInt(KEY_CONTEXT_SIZE, 2048)
        set(value) = prefs.edit().putInt(KEY_CONTEXT_SIZE, value.coerceIn(512, 4096)).apply()

    var speakEvenInSilent: Boolean
        get() = prefs.getBoolean(KEY_SPEAK_IN_SILENT, false)
        set(value) = prefs.edit().putBoolean(KEY_SPEAK_IN_SILENT, value).apply()

    var quietUntilMillis: Long
        get() = prefs.getLong(KEY_QUIET_UNTIL, 0L)
        set(value) = prefs.edit().putLong(KEY_QUIET_UNTIL, value).apply()

    var autoSilentMinutes: Int
        get() = prefs.getInt(KEY_AUTO_SILENT_MINUTES, 45)
        set(value) = prefs.edit().putInt(KEY_AUTO_SILENT_MINUTES, value.coerceIn(30, 60)).apply()

    var isAutoSilentActive: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SILENT_ACTIVE, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SILENT_ACTIVE, value).apply()

    var lastInteractionMillis: Long
        get() = prefs.getLong(KEY_LAST_INTERACTION, System.currentTimeMillis())
        set(value) = prefs.edit().putLong(KEY_LAST_INTERACTION, value).apply()

    var screenOffAtMillis: Long
        get() = prefs.getLong(KEY_SCREEN_OFF_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_SCREEN_OFF_AT, value).apply()

    var ttsVoiceName: String?
        get() = prefs.getString(KEY_TTS_VOICE_NAME, null)
        set(value) = prefs.edit().putString(KEY_TTS_VOICE_NAME, value).apply()

    var ttsRate: Float
        get() = prefs.getFloat(KEY_TTS_RATE, 0.98f)
        set(value) = prefs.edit().putFloat(KEY_TTS_RATE, value.coerceIn(0.6f, 1.6f)).apply()

    var ttsPitch: Float
        get() = prefs.getFloat(KEY_TTS_PITCH, 1.05f)
        set(value) = prefs.edit().putFloat(KEY_TTS_PITCH, value.coerceIn(0.6f, 1.5f)).apply()

    var handsFreeLoopEnabled: Boolean
        get() = prefs.getBoolean(KEY_HANDS_FREE_LOOP, false)
        set(value) = prefs.edit().putBoolean(KEY_HANDS_FREE_LOOP, value).apply()

    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean(KEY_WAKE_WORD_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_WAKE_WORD_ENABLED, value).apply()

    var proactiveCheckInEnabled: Boolean
        get() = prefs.getBoolean(KEY_PROACTIVE_CHECKIN, true)
        set(value) = prefs.edit().putBoolean(KEY_PROACTIVE_CHECKIN, value).apply()

    var waterReminderEnabled: Boolean
        get() = prefs.getBoolean(KEY_WATER_REMINDER, true)
        set(value) = prefs.edit().putBoolean(KEY_WATER_REMINDER, value).apply()

    var waterIntervalMinutes: Int
        get() = prefs.getInt(KEY_WATER_INTERVAL_MIN, 90)
        set(value) = prefs.edit().putInt(KEY_WATER_INTERVAL_MIN, value.coerceIn(30, 240)).apply()

    var aiProvider: AiProvider
        get() = runCatching {
            AiProvider.valueOf(prefs.getString(KEY_AI_PROVIDER, AiProvider.LOCAL_GGUF.name) ?: AiProvider.LOCAL_GGUF.name)
        }.getOrDefault(AiProvider.LOCAL_GGUF)
        set(value) = prefs.edit().putString(KEY_AI_PROVIDER, value.name).apply()

    var cloudModel: String
        get() = prefs.getString(KEY_CLOUD_MODEL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CLOUD_MODEL, value.trim()).apply()

    var cloudBaseUrl: String
        get() = prefs.getString(KEY_CLOUD_BASE_URL, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CLOUD_BASE_URL, value.trim()).apply()

    fun cloudModelFor(provider: AiProvider): String =
        cloudModel.ifBlank { defaultCloudModel(provider) }

    fun cloudBaseUrlFor(provider: AiProvider): String =
        cloudBaseUrl.ifBlank { defaultCloudBaseUrl(provider) }

    fun isCloudProviderActive(): Boolean = aiProvider != AiProvider.LOCAL_GGUF
}
