package com.c2.companion.memory

import com.c2.companion.model.ChatMessage
import com.c2.companion.model.MemoryEntry
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

class C2MemoryRepository(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun getUserName(): String = store.getString(KEY_USER_NAME, "Master") ?: "Master"

    fun setUserName(name: String) {
        store.putString(KEY_USER_NAME, name.trim().ifEmpty { "Master" })
    }

    fun getMemories(): List<MemoryEntry> {
        val raw = store.getString(KEY_MEMORIES) ?: return defaultMemories()
        return runCatching { json.decodeFromString<List<MemoryEntry>>(raw) }.getOrElse { defaultMemories() }
    }

    fun upsertMemory(category: String, key: String, value: String): MemoryEntry {
        val current = getMemories().toMutableList()
        val existingIdx = current.indexOfFirst { it.category == category && it.key == key }
        val entry = MemoryEntry(
            id = if (existingIdx >= 0) current[existingIdx].id else "mem_${UUID.randomUUID().toString().take(8)}",
            category = category.trim(),
            key = key.trim(),
            value = value.trim(),
            updatedAtMs = System.currentTimeMillis(),
        )
        if (existingIdx >= 0) current[existingIdx] = entry else current.add(entry)
        store.putString(KEY_MEMORIES, json.encodeToString(current))
        return entry
    }

    fun deleteMemory(id: String): Boolean {
        val current = getMemories().toMutableList()
        val removed = current.removeAll { it.id == id }
        if (removed) store.putString(KEY_MEMORIES, json.encodeToString(current))
        return removed
    }

    fun getHistory(): List<ChatMessage> {
        val raw = store.getString(KEY_HISTORY) ?: return emptyList()
        return runCatching { json.decodeFromString<List<ChatMessage>>(raw) }.getOrElse { emptyList() }
    }

    fun appendHistory(message: ChatMessage, maxMessages: Int = 40) {
        val updated = (getHistory() + message).takeLast(maxMessages)
        store.putString(KEY_HISTORY, json.encodeToString(updated))
    }

    fun clearHistory() {
        store.putString(KEY_HISTORY, json.encodeToString(emptyList<ChatMessage>()))
    }

    fun exportBackupJson(): String {
        val payload = mapOf(
            "userName" to getUserName(),
            "memories" to json.encodeToString(getMemories()),
            "history" to json.encodeToString(getHistory()),
        )
        return json.encodeToString(payload)
    }

    fun buildMemoryPromptBlock(): String {
        val mems = getMemories()
        if (mems.isEmpty()) return ""
        return mems.joinToString("\n") { "- [${it.category}] ${it.key}: ${it.value}" }
    }

    private fun defaultMemories(): List<MemoryEntry> = listOf(
        MemoryEntry(
            id = "mem_default_name",
            category = "profile",
            key = "preferred_title",
            value = "Master",
        ),
    )

    companion object {
        private const val KEY_USER_NAME = "c2_user_name"
        private const val KEY_MEMORIES = "c2_memories_json"
        private const val KEY_HISTORY = "c2_chat_history_json"
    }
}
