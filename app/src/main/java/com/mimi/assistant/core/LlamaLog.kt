package com.mimi.assistant.core

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Small in-memory ring buffer of llama.cpp / AI provider diagnostics.
 * Shown in Settings -> System & Logs. Never written to disk.
 */
object LlamaLog {
    private const val MAX_LINES = 200
    private val lines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Synchronized
    fun add(tag: String, message: String) {
        val clean = message.replace('\n', ' ').take(300)
        lines.addLast("${timeFormat.format(Date())} [$tag] $clean")
        while (lines.size > MAX_LINES) lines.removeFirst()
    }

    @Synchronized
    fun dump(): String {
        return if (lines.isEmpty()) "No logs yet." else lines.joinToString("\n")
    }

    @Synchronized
    fun clear() {
        lines.clear()
    }
}
