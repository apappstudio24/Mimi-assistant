package com.mimi.assistant.data

enum class Sender {
    USER,
    MIMI,
    SYSTEM
}

/**
 * AI brain choice. LOCAL_GGUF is the default (100% offline). Cloud providers are optional
 * and use a user-supplied API key stored encrypted on the device.
 */
enum class AiProvider(val label: String) {
    LOCAL_GGUF("Local GGUF (100% offline llama.cpp)"),
    GEMINI("Google Gemini API"),
    OPENAI_COMPATIBLE("OpenAI-compatible API"),
    ANTHROPIC("Anthropic Claude API")
}

data class ChatMessage(
    val id: Long = 0,
    val sender: Sender,
    val text: String,
    val timestamp: Long = System.currentTimeMillis()
)

data class MemoryEntry(
    val id: Long = 0,
    val key: String,
    val value: String,
    val updatedAt: Long = System.currentTimeMillis()
)

data class ReminderEntry(
    val id: Long = 0,
    val title: String,
    val targetTimeMillis: Long,
    val stage1Sent: Boolean = false,
    val stage2Sent: Boolean = false,
    val stage3Sent: Boolean = false,
    val isActive: Boolean = true,
    val createdAt: Long = System.currentTimeMillis()
)

data class NotificationEntry(
    val key: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val text: String,
    val timestamp: Long
)

data class QuietStatus(
    val canSpeak: Boolean,
    val reason: String,
    val quietUntilMillis: Long = 0L,
    val isPhoneSilentOrDnd: Boolean = false,
    val isAutoSilentActive: Boolean = false
)

enum class VoiceState {
    IDLE,
    LISTENING,
    THINKING,
    SPEAKING
}

data class TtsStatus(
    val ready: Boolean,
    val hasOfflineTamilVoice: Boolean,
    val activeVoiceName: String,
    val message: String
)

data class SttStatus(
    val available: Boolean,
    val onDeviceSupported: Boolean,
    val message: String
)

sealed class ActionFlowState {
    data object Idle : ActionFlowState()

    // Messaging flow: recipient -> message -> confirmSend
    data class MessagingAskRecipient(val preferredApp: String = "whatsapp") : ActionFlowState()
    data class MessagingAskText(val recipient: String, val preferredApp: String = "whatsapp") : ActionFlowState()
    data class MessagingConfirmSend(
        val recipient: String,
        val message: String,
        val preferredApp: String = "whatsapp"
    ) : ActionFlowState()

    // Calling flow: recipient -> confirmCall
    data object CallingAskRecipient : ActionFlowState()
    data class CallingConfirm(val recipientName: String, val phoneNumber: String?) : ActionFlowState()

    // YouTube flow: query -> open & search
    data object YouTubeAskQuery : ActionFlowState()
}
