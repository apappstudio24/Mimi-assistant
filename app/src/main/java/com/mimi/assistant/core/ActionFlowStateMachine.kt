package com.mimi.assistant.core

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import androidx.core.content.ContextCompat
import com.mimi.assistant.data.ActionFlowState
import com.mimi.assistant.services.MimiAccessibilityService

/**
 * Interactive Voice/Chat State Machine with MANDATORY CONFIRMATION:
 *  - Messaging: "யாருக்கு மெசேஜ் பண்ணனும்?" -> "என்ன மெசேஜ் பண்ணனும்?" -> type it -> "சென்ட் பண்ணவா?" -> send ONLY after OK
 *  - Calling:   "யாருக்கு கால் பண்ணனும்?" -> confirm before dialing
 *  - YouTube:   "என்ன சாங் சர்ச் பண்ணனும்?" -> open YouTube and search
 */
class ActionFlowStateMachine(private val context: Context) {

    var state: ActionFlowState = ActionFlowState.Idle
        private set

    fun reset() {
        state = ActionFlowState.Idle
    }

    fun isInFlow(): Boolean = state !is ActionFlowState.Idle

    fun startMessagingFlow(preferredApp: String = "whatsapp"): String {
        state = ActionFlowState.MessagingAskRecipient(preferredApp)
        return "யாருக்கு மெசேஜ் பண்ணனும்?"
    }

    fun startCallingFlow(): String {
        state = ActionFlowState.CallingAskRecipient
        return "யாருக்கு கால் பண்ணனும்?"
    }

    fun startYouTubeFlow(): String {
        state = ActionFlowState.YouTubeAskQuery
        return "என்ன சாங் சர்ச் பண்ணனும்?"
    }

    /**
     * Handles the next user utterance when an interactive flow is active.
     * Returns Mimi's Tamil reply.
     */
    fun handleTurn(userText: String, honorific: String): String {
        val text = userText.trim()
        val lower = text.lowercase()

        if (isCancel(lower)) {
            reset()
            return "சரி $honorific, கேன்சல் பண்ணிட்டேன்."
        }

        return when (val current = state) {
            is ActionFlowState.Idle -> ""

            is ActionFlowState.MessagingAskRecipient -> {
                val recipient = text.replace(Regex("(?i)(க்கு|ku|to)\\s*$"), "").trim()
                state = ActionFlowState.MessagingAskText(recipient, current.preferredApp)
                "$recipient-க்கு என்ன மெசேஜ் பண்ணனும்?"
            }

            is ActionFlowState.MessagingAskText -> {
                val message = text
                // Open target messaging app / prefill text (never auto-send!)
                prepareMessageInApp(current.recipient, message, current.preferredApp)
                state = ActionFlowState.MessagingConfirmSend(current.recipient, message, current.preferredApp)
                "\"$message\" னு ${current.recipient}-க்கு டைப் பண்ணிட்டேன். சென்ட் பண்ணவா?"
            }

            is ActionFlowState.MessagingConfirmSend -> {
                if (isConfirm(lower)) {
                    val sentViaAccessibility = MimiAccessibilityService.instance?.clickSendButton() ?: false
                    reset()
                    if (sentViaAccessibility) {
                        "அனுப்பிட்டேன் $honorific! ${current.recipient}-க்கு மெசேஜ் போயிடுச்சு."
                    } else {
                        "சென்ட் பட்டனை நீங்க ஒரு தட்டல் பண்ணிடுங்க $honorific — Accessibility ON பண்ணா நானே அனுப்புவேன்."
                    }
                } else if (isCancel(lower) || isNo(lower)) {
                    reset()
                    "சரி $honorific, மெசேஜ் சென்ட் பண்ணல."
                } else {
                    "சென்ட் பண்ணவா? 'ஓகே' இல்லன்னா 'வேண்டாம்' னு சொல்லுங்க $honorific."
                }
            }

            is ActionFlowState.CallingAskRecipient -> {
                val recipient = text.replace(Regex("(?i)(க்கு|ku|to)\\s*$"), "").trim()
                val number = lookupPhoneNumber(recipient)
                state = ActionFlowState.CallingConfirm(recipient, number)
                if (number != null) {
                    "$recipient ($number)-க்கு கால் பண்ணவா?"
                } else {
                    "$recipient-க்கு கால் பண்ணவா? (கான்டாக்ட் நம்பர் கிடைக்கலன்னா Dialer open பண்ணுவேன்)"
                }
            }

            is ActionFlowState.CallingConfirm -> {
                if (isConfirm(lower)) {
                    val result = placeOrOpenCall(current.phoneNumber)
                    reset()
                    if (result) {
                        "${current.recipientName}-க்கு கால் கனெக்ட் பண்றேன் $honorific."
                    } else {
                        "Dialer open பண்ணிட்டேன் $honorific, கால் பட்டன் தட்டுங்க."
                    }
                } else if (isCancel(lower) || isNo(lower)) {
                    reset()
                    "சரி $honorific, கால் பண்ணல."
                } else {
                    "${current.recipientName}-க்கு கால் பண்ணவா? 'ஓகே' அல்லது 'வேண்டாம்' சொல்லுங்க."
                }
            }

            is ActionFlowState.YouTubeAskQuery -> {
                val query = text
                openYouTubeSearch(query)
                reset()
                "YouTube-ல \"$query\" சர்ச் பண்றேன் $honorific!"
            }
        }
    }

    private fun prepareMessageInApp(recipient: String, message: String, preferredApp: String) {
        val number = lookupPhoneNumber(recipient)?.replace(Regex("[^+\\d]"), "")

        if (preferredApp == "sms" && !number.isNullOrBlank()) {
            val smsIntent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number")).apply {
                putExtra("sms_body", message)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(smsIntent) }
            return
        }

        // Try WhatsApp direct draft first (never auto-sends)
        if (preferredApp == "whatsapp" && !number.isNullOrBlank()) {
            val waNumber = number.removePrefix("+").filter { it.isDigit() }
            val waIntent = Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse("https://wa.me/$waNumber?text=${Uri.encode(message)}")
                setPackage("com.whatsapp")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val opened = runCatching { context.startActivity(waIntent); true }.getOrDefault(false)
            if (opened) return
            // WhatsApp installed but deep link blocked: try plain chat deep link.
            val fallbackIntent = Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse("whatsapp://send?phone=$waNumber&text=${Uri.encode(message)}")
                setPackage("com.whatsapp")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (runCatching { context.startActivity(fallbackIntent); true }.getOrDefault(false)) return
        }

        // WhatsApp without a phone number: best-effort UI automation (search contact -> type message)
        if (preferredApp == "whatsapp") {
            val uiOpened = runCatching {
                MimiAccessibilityService.instance?.openWhatsAppDraft(recipient, message) == true
            }.getOrDefault(false)
            if (uiOpened) return
        }

        // Fallback: try share intent to WhatsApp/SMS, then Accessibility typing
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, message)
            if (preferredApp == "whatsapp") setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val shared = runCatching { context.startActivity(shareIntent); true }.getOrDefault(false)
        if (!shared) {
            val typed = MimiAccessibilityService.instance?.typeTextInActiveField(message) == true
            if (!typed) {
                // Final fallback: open WhatsApp home so the user can pick the chat manually.
                runCatching {
                    val pkgIntent = context.packageManager.getLaunchIntentForPackage("com.whatsapp")?.apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    if (pkgIntent != null) context.startActivity(pkgIntent)
                }
            }
        }
    }

    private fun placeOrOpenCall(phoneNumber: String?): Boolean {
        val targetUri = if (!phoneNumber.isNullOrBlank()) {
            Uri.parse("tel:$phoneNumber")
        } else {
            Uri.parse("tel:")
        }
        val hasCallPerm = ContextCompat.checkSelfPermission(
            context, Manifest.permission.CALL_PHONE
        ) == PackageManager.PERMISSION_GRANTED

        if (hasCallPerm && !phoneNumber.isNullOrBlank()) {
            val callIntent = Intent(Intent.ACTION_CALL, targetUri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching { context.startActivity(callIntent); true }.getOrDefault(false)
        }

        val dialIntent = Intent(Intent.ACTION_DIAL, targetUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(dialIntent) }
        return false
    }

    fun openYouTubeSearch(query: String) {
        val ytIntent = Intent(Intent.ACTION_SEARCH).apply {
            setPackage("com.google.android.youtube")
            putExtra("query", query)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val launched = runCatching { context.startActivity(ytIntent); true }.getOrDefault(false)
        if (!launched) {
            val viewIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://www.youtube.com/results?search_query=${Uri.encode(query)}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(viewIntent) }
        }
    }

    private fun lookupPhoneNumber(queryName: String): String? {
        val cleaned = queryName.trim()
        if (cleaned.isEmpty()) return null
        if (cleaned.matches(Regex("[+\\d\\s-]{7,}"))) return cleaned

        val granted = ContextCompat.checkSelfPermission(
            context, Manifest.permission.READ_CONTACTS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) return null

        return runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$cleaned%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(1) else null
            }
        }.getOrNull()
    }

    private fun isConfirm(lower: String): Boolean {
        val tokens = listOf("ok", "okay", "yes", "send", "call", "confirm", "ஓகே", "சரி", "அனுப்பு", "பண்ணு", "ஆமா", "சென்ட்")
        return tokens.any { lower == it || lower.contains(it) }
    }

    private fun isNo(lower: String): Boolean {
        val tokens = listOf("no", "nope", "வேண்டாம்", "இல்ல", "வேணாம்", "don't", "dont")
        return tokens.any { lower == it || lower.contains(it) }
    }

    private fun isCancel(lower: String): Boolean {
        val tokens = listOf("cancel", "stop", "abort", "கேன்சல்", "நிறுத்து", "வேண்டாம் விட்டுடு", "விடு")
        return tokens.any { lower == it || lower.contains(it) }
    }
}
