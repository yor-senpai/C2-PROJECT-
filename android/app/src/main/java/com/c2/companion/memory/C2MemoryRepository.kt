package com.c2.companion.memory

import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.model.C2BackupPayload
import com.c2.companion.model.C2MemoryItem
import com.c2.companion.model.C2SkillItem
import com.c2.companion.skills.C2SkillRepository
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

@Serializable
data class StoredHistoryMessage(
    val id: String,
    val role: String,
    val content: String,
    val timestampMs: Long,
)

data class BackupImportSummary(
    val importedMemories: Int,
    val importedSkills: Int,
    val userTitle: String,
)

class C2MemoryRepository(private val store: KeyValueStore) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    fun getMemories(): List<C2MemoryItem> {
        val raw = store.getString(MEMORIES_KEY, "[]")
        return runCatching { json.decodeFromString<List<C2MemoryItem>>(raw) }.getOrDefault(emptyList())
    }

    fun searchMemories(query: String): List<C2MemoryItem> {
        val q = query.trim().lowercase()
        val all = getMemories()
        if (q.isEmpty()) return all
        return all.filter {
            it.key.lowercase().contains(q) ||
                it.value.lowercase().contains(q) ||
                it.category.lowercase().contains(q)
        }
    }

    fun upsertMemory(category: String, key: String, value: String): C2MemoryItem {
        val cleanCategory = category.trim().ifBlank { "general" }
        val cleanKey = key.trim().take(80)
        val cleanValue = SecretPatterns.redact(value.trim()).take(400)
        require(cleanKey.isNotEmpty() && cleanValue.isNotEmpty()) {
            "Memory key and value cannot be empty."
        }

        val current = getMemories().toMutableList()
        val now = System.currentTimeMillis()
        val existingIdx = current.indexOfFirst {
            it.category.equals(cleanCategory, ignoreCase = true) &&
                it.key.equals(cleanKey, ignoreCase = true)
        }
        val item = if (existingIdx >= 0) {
            current[existingIdx].copy(value = cleanValue, timestampMs = now).also {
                current[existingIdx] = it
            }
        } else {
            C2MemoryItem(
                id = UUID.randomUUID().toString(),
                category = cleanCategory,
                key = cleanKey,
                value = cleanValue,
                timestampMs = now,
            ).also { current.add(0, it) }
        }
        saveMemories(current.take(MAX_MEMORIES))
        return item
    }

    fun deleteMemory(id: String): Boolean {
        val current = getMemories()
        val filtered = current.filterNot { it.id == id }
        if (filtered.size == current.size) return false
        saveMemories(filtered)
        return true
    }

    fun clearMemories() {
        saveMemories(emptyList())
    }

    fun buildMemoriesPromptBlock(): String {
        val list = getMemories()
        if (list.isEmpty()) return ""
        return buildString {
            appendLine("## User Memories")
            list.take(30).forEach { m ->
                appendLine("- [${m.category}] ${m.key}: ${m.value}")
            }
        }.trim()
    }

    fun getHistory(): List<StoredHistoryMessage> {
        val raw = store.getString(HISTORY_KEY, "[]")
        return runCatching { json.decodeFromString<List<StoredHistoryMessage>>(raw) }.getOrDefault(emptyList())
    }

    /**
     * Paginates stored chat history from the tail (`offsetFromEnd = 0` returns the latest `limit` messages)
     * so 2 GB RAM devices only inflate recent messages at startup.
     */
    fun getHistoryPage(offsetFromEnd: Int, limit: Int): Pair<List<StoredHistoryMessage>, Boolean> {
        val all = getHistory()
        if (all.isEmpty() || limit <= 0) return emptyList<StoredHistoryMessage>() to false
        val safeEnd = (all.size - offsetFromEnd.coerceAtLeast(0)).coerceAtLeast(0)
        val safeStart = (safeEnd - limit).coerceAtLeast(0)
        return all.subList(safeStart, safeEnd) to (safeStart > 0)
    }

    fun appendHistory(role: String, content: String, id: String = UUID.randomUUID().toString()) {
        val current = getHistory().toMutableList()
        current.add(
            StoredHistoryMessage(
                id = id,
                role = role,
                content = SecretPatterns.redact(content).take(4000),
                timestampMs = System.currentTimeMillis(),
            ),
        )
        store.putString(HISTORY_KEY, json.encodeToString(current.takeLast(MAX_HISTORY)))
    }

    fun clearHistory() {
        store.putString(HISTORY_KEY, "[]")
    }

    fun exportBackupJson(skills: List<C2SkillItem> = emptyList(), userTitle: String = "Master"): String {
        val payload = C2BackupPayload(
            schemaVersion = 2,
            exportedAtMs = System.currentTimeMillis(),
            memories = getMemories(),
            skills = skills,
            preferredUserTitle = userTitle,
        )
        return json.encodeToString(payload)
    }

    fun importBackupJson(
        rawJson: String,
        skillRepository: C2SkillRepository? = null,
    ): Result<BackupImportSummary> = runCatching {
        val trimmed = rawJson.trim()
        require(trimmed.isNotEmpty()) { "Backup JSON is empty." }

        // Support both v2 full payload and legacy raw List<C2MemoryItem> exports
        if (trimmed.startsWith("[")) {
            val legacyList = json.decodeFromString<List<C2MemoryItem>>(trimmed)
            var count = 0
            legacyList.forEach { m ->
                upsertMemory(m.category, m.key, m.value)
                count++
            }
            return@runCatching BackupImportSummary(count, 0, "Master")
        }

        val payload = json.decodeFromString<C2BackupPayload>(trimmed)
        var memCount = 0
        payload.memories.forEach { m ->
            if (m.key.isNotBlank() && m.value.isNotBlank()) {
                upsertMemory(m.category, m.key, m.value)
                memCount++
            }
        }
        var skillCount = 0
        if (skillRepository != null) {
            payload.skills.forEach { s ->
                if (s.name.isNotBlank() && s.instruction.isNotBlank()) {
                    skillRepository.addOrUpdateSkill(s.name, s.instruction, s.tools)
                    skillCount++
                }
            }
        }
        BackupImportSummary(memCount, skillCount, payload.preferredUserTitle.ifBlank { "Master" })
    }

    private fun saveMemories(list: List<C2MemoryItem>) {
        store.putString(MEMORIES_KEY, json.encodeToString(list))
    }

    companion object {
        private const val MEMORIES_KEY = "c2_memories_json"
        private const val HISTORY_KEY = "c2_history_json"
        private const val MAX_HISTORY = 40
        private const val MAX_MEMORIES = 120
    }
}
