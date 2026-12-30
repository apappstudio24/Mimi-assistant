package com.mimi.assistant.llm

import com.mimi.assistant.core.LlamaLog
import com.mimi.assistant.core.SecureKeyStore
import com.mimi.assistant.data.AiProvider
import com.mimi.assistant.data.ChatMessage
import com.mimi.assistant.data.MimiPrefs
import com.mimi.assistant.data.Sender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

/**
 * Optional cloud AI providers. Used ONLY when the user selects a cloud provider in Settings
 * and saves their own API key (stored encrypted via SecureKeyStore).
 * Default provider remains 100% offline Local GGUF (llama.cpp).
 */
class CloudAiClient(
    private val prefs: MimiPrefs,
    private val keyStore: SecureKeyStore
) {

    data class CloudResult(
        val ok: Boolean,
        val text: String,
        val error: String = ""
    )

    fun keyAlias(provider: AiProvider): String = "ai_key_${provider.name.lowercase()}"

    fun hasApiKey(provider: AiProvider): Boolean = keyStore.hasKey(keyAlias(provider))

    fun saveApiKey(provider: AiProvider, key: String) = keyStore.saveKey(keyAlias(provider), key)

    suspend fun generateReply(
        systemPrompt: String,
        honorific: String,
        history: List<ChatMessage>,
        userText: String,
        onToken: ((String) -> Unit)? = null
    ): CloudResult = withContext(Dispatchers.IO) {
        val provider = prefs.aiProvider
        if (provider == AiProvider.LOCAL_GGUF) {
            return@withContext CloudResult(false, "", "Local GGUF selected")
        }
        val apiKey = keyStore.getKey(keyAlias(provider))
        if (apiKey.isBlank()) {
            return@withContext CloudResult(
                false, "",
                "${provider.label} API key இல்ல. Settings-ல உங்க key save பண்ணுங்க."
            )
        }
        val model = prefs.cloudModelFor(provider)
        val baseUrl = prefs.cloudBaseUrlFor(provider)
        try {
            val text = when (provider) {
                AiProvider.GEMINI -> callGemini(apiKey, model, systemPrompt, userText)
                AiProvider.OPENAI_COMPATIBLE -> callOpenAiCompatible(apiKey, model, baseUrl, systemPrompt, history, userText)
                AiProvider.ANTHROPIC -> callAnthropic(apiKey, model, systemPrompt, history, userText)
                AiProvider.LOCAL_GGUF -> ""
            }.trim()
            if (text.isBlank()) {
                CloudResult(false, "", "${provider.label} empty reply")
            } else {
                if (onToken != null) runCatching { onToken(text) }
                CloudResult(true, text)
            }
        } catch (t: Throwable) {
            val msg = "${provider.label} error: ${t.message ?: t.javaClass.simpleName}"
            LlamaLog.add("CloudAI", msg)
            CloudResult(false, "", msg)
        }
    }

    private fun callGemini(apiKey: String, model: String, systemPrompt: String, userText: String): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${apiKey.trim()}"
        val body = JSONObject().apply {
            put("system_instruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", userText)))
                )
            )
            put("generationConfig", JSONObject().put("maxOutputTokens", 300).put("temperature", 0.65))
        }
        val raw = postJson(url, body.toString(), mapOf("Content-Type" to "application/json"))
        val root = JSONObject(raw)
        val candidates = root.optJSONArray("candidates")
        val parts = candidates?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                sb.append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
        return sb.toString()
    }

    private fun callOpenAiCompatible(
        apiKey: String,
        model: String,
        baseUrl: String,
        systemPrompt: String,
        history: List<ChatMessage>,
        userText: String
    ): String {
        val cleanBase = baseUrl.trimEnd('/').ifBlank { "https://api.openai.com/v1" }
        val url = if (cleanBase.endsWith("/chat/completions")) cleanBase else "$cleanBase/chat/completions"
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        history.filter { it.sender == Sender.USER || it.sender == Sender.MIMI }
            .takeLast(6)
            .forEach { msg ->
                messages.put(
                    JSONObject()
                        .put("role", if (msg.sender == Sender.USER) "user" else "assistant")
                        .put("content", msg.text)
                )
            }
        messages.put(JSONObject().put("role", "user").put("content", userText))
        val body = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            put("max_tokens", 300)
            put("temperature", 0.65)
            put("stream", false)
        }
        val raw = postJson(url, body.toString(), mapOf("Content-Type" to "application/json", "Authorization" to "Bearer ${apiKey.trim()}"))
        val root = JSONObject(raw)
        val choice = root.optJSONArray("choices")?.optJSONObject(0)
        return choice?.optJSONObject("message")?.optString("content").orEmpty()
    }

    private fun callAnthropic(
        apiKey: String,
        model: String,
        systemPrompt: String,
        history: List<ChatMessage>,
        userText: String
    ): String {
        val url = "https://api.anthropic.com/v1/messages"
        val messages = JSONArray()
        history.filter { it.sender == Sender.USER || it.sender == Sender.MIMI }
            .takeLast(6)
            .forEach { msg ->
                messages.put(
                    JSONObject()
                        .put("role", if (msg.sender == Sender.USER) "user" else "assistant")
                        .put("content", msg.text)
                )
            }
        messages.put(JSONObject().put("role", "user").put("content", userText))
        val body = JSONObject().apply {
            put("model", model)
            put("max_tokens", 300)
            put("system", systemPrompt)
            put("messages", messages)
        }
        val raw = postJson(
            url,
            body.toString(),
            mapOf(
                "Content-Type" to "application/json",
                "x-api-key" to apiKey.trim(),
                "anthropic-version" to "2023-06-01"
            )
        )
        val root = JSONObject(raw)
        val content = root.optJSONArray("content")
        val sb = StringBuilder()
        if (content != null) {
            for (i in 0 until content.length()) {
                sb.append(content.optJSONObject(i)?.optString("text").orEmpty())
            }
        }
        return sb.toString()
    }

    private fun postJson(url: String, body: String, headers: Map<String, String>): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Accept", "application/json")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.use { input ->
                BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
            }.orEmpty()
            if (code !in 200..299) {
                val brief = runCatching {
                    JSONObject(responseText).optJSONObject("error")?.optString("message").orEmpty()
                }.getOrDefault("")
                throw IllegalStateException("HTTP $code ${brief.take(160)}".trim())
            }
            return responseText
        } finally {
            conn.disconnect()
        }
    }
}
