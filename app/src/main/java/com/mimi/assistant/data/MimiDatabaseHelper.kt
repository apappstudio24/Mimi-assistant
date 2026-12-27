package com.mimi.assistant.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Local SQLite database for Mimi Assistant (100% offline).
 * Stores:
 *  - memories (item locations & personal facts)
 *  - reminders (smart 3-stage reminders)
 *  - chat_messages (local conversation history)
 */
class MimiDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    companion object {
        private const val DB_NAME = "mimi_local.db"
        private const val DB_VERSION = 1

        private const val TBL_MEMORIES = "memories"
        private const val TBL_REMINDERS = "reminders"
        private const val TBL_CHAT = "chat_messages"
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TBL_MEMORIES (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                mem_key TEXT NOT NULL UNIQUE,
                mem_value TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TBL_REMINDERS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                target_time INTEGER NOT NULL,
                stage1_sent INTEGER NOT NULL DEFAULT 0,
                stage2_sent INTEGER NOT NULL DEFAULT 0,
                stage3_sent INTEGER NOT NULL DEFAULT 0,
                is_active INTEGER NOT NULL DEFAULT 1,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS $TBL_CHAT (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                sender TEXT NOT NULL,
                text TEXT NOT NULL,
                timestamp INTEGER NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Keep data safe across future migrations
        onCreate(db)
    }

    // ==================== MEMORIES ====================

    fun saveMemory(key: String, value: String): Long {
        val cleanKey = key.trim().lowercase()
        val cleanVal = value.trim()
        val values = ContentValues().apply {
            put("mem_key", cleanKey)
            put("mem_value", cleanVal)
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insertWithOnConflict(
            TBL_MEMORIES,
            null,
            values,
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun getAllMemories(): List<MemoryEntry> {
        val list = mutableListOf<MemoryEntry>()
        readableDatabase.rawQuery(
            "SELECT id, mem_key, mem_value, updated_at FROM $TBL_MEMORIES ORDER BY updated_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    MemoryEntry(
                        id = c.getLong(0),
                        key = c.getString(1),
                        value = c.getString(2),
                        updatedAt = c.getLong(3)
                    )
                )
            }
        }
        return list
    }

    fun searchMemories(query: String): List<MemoryEntry> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val all = getAllMemories()
        val words = q.split(Regex("\\s+")).filter { it.length >= 2 }
        return all.filter { entry ->
            val keyLower = entry.key.lowercase()
            val valLower = entry.value.lowercase()
            keyLower.contains(q) || q.contains(keyLower) ||
                words.any { w -> keyLower.contains(w) || valLower.contains(w) }
        }
    }

    fun deleteMemory(id: Long) {
        writableDatabase.delete(TBL_MEMORIES, "id = ?", arrayOf(id.toString()))
    }

    // ==================== REMINDERS ====================

    fun insertReminder(title: String, targetTimeMillis: Long): Long {
        val values = ContentValues().apply {
            put("title", title.trim())
            put("target_time", targetTimeMillis)
            put("stage1_sent", 0)
            put("stage2_sent", 0)
            put("stage3_sent", 0)
            put("is_active", 1)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert(TBL_REMINDERS, null, values)
    }

    fun getReminderById(id: Long): ReminderEntry? {
        readableDatabase.rawQuery(
            "SELECT id, title, target_time, stage1_sent, stage2_sent, stage3_sent, is_active, created_at FROM $TBL_REMINDERS WHERE id = ?",
            arrayOf(id.toString())
        ).use { c ->
            if (c.moveToFirst()) return readReminder(c)
        }
        return null
    }

    fun getActiveReminders(): List<ReminderEntry> {
        val list = mutableListOf<ReminderEntry>()
        readableDatabase.rawQuery(
            "SELECT id, title, target_time, stage1_sent, stage2_sent, stage3_sent, is_active, created_at FROM $TBL_REMINDERS WHERE is_active = 1 ORDER BY target_time ASC",
            null
        ).use { c ->
            while (c.moveToNext()) list.add(readReminder(c))
        }
        return list
    }

    fun markReminderStage(id: Long, stage: Int) {
        val values = ContentValues()
        when (stage) {
            1 -> values.put("stage1_sent", 1)
            2 -> values.put("stage2_sent", 1)
            3 -> {
                values.put("stage3_sent", 1)
                values.put("is_active", 0)
            }
        }
        if (values.size() > 0) {
            writableDatabase.update(TBL_REMINDERS, values, "id = ?", arrayOf(id.toString()))
        }
    }

    fun deleteReminder(id: Long) {
        writableDatabase.delete(TBL_REMINDERS, "id = ?", arrayOf(id.toString()))
    }

    private fun readReminder(c: android.database.Cursor): ReminderEntry {
        return ReminderEntry(
            id = c.getLong(0),
            title = c.getString(1),
            targetTimeMillis = c.getLong(2),
            stage1Sent = c.getInt(3) == 1,
            stage2Sent = c.getInt(4) == 1,
            stage3Sent = c.getInt(5) == 1,
            isActive = c.getInt(6) == 1,
            createdAt = c.getLong(7)
        )
    }

    // ==================== CHAT MESSAGES ====================

    fun insertChatMessage(sender: Sender, text: String, timestamp: Long = System.currentTimeMillis()): Long {
        val values = ContentValues().apply {
            put("sender", sender.name)
            put("text", text)
            put("timestamp", timestamp)
        }
        return writableDatabase.insert(TBL_CHAT, null, values)
    }

    fun getRecentChatMessages(limit: Int = 60): List<ChatMessage> {
        val list = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT id, sender, text, timestamp FROM $TBL_CHAT ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val sender = runCatching { Sender.valueOf(c.getString(1)) }.getOrDefault(Sender.SYSTEM)
                list.add(
                    ChatMessage(
                        id = c.getLong(0),
                        sender = sender,
                        text = c.getString(2),
                        timestamp = c.getLong(3)
                    )
                )
            }
        }
        return list.reversed()
    }

    fun clearChatHistory() {
        writableDatabase.delete(TBL_CHAT, null, null)
    }
}
