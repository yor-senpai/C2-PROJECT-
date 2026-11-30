package com.c2.companion.tasks

import com.c2.companion.memory.KeyValueStore
import com.c2.companion.model.C2TaskRecord
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

class C2TaskStore(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true }

    @Synchronized
    fun getTasks(): List<C2TaskRecord> {
        val raw = store.getString(TASKS_KEY, "[]")
        return runCatching { json.decodeFromString<List<C2TaskRecord>>(raw) }.getOrDefault(emptyList())
    }

    @Synchronized
    fun getTask(id: String): C2TaskRecord? = getTasks().firstOrNull { it.id == id }

    @Synchronized
    fun createTask(prompt: String): C2TaskRecord {
        val cleanPrompt = prompt.trim()
        require(cleanPrompt.isNotEmpty()) { "Task prompt cannot be empty." }
        val task = C2TaskRecord(
            id = UUID.randomUUID().toString(),
            prompt = cleanPrompt,
            status = "PENDING",
            progressPercent = 0,
        )
        val updated = listOf(task) + getTasks().take(MAX_TASKS - 1)
        save(updated)
        return task
    }

    @Synchronized
    fun updateTask(
        id: String,
        status: String? = null,
        progressPercent: Int? = null,
        resultSummary: String? = null,
        lastError: String? = null,
    ): C2TaskRecord? {
        val list = getTasks().toMutableList()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val updated = list[idx].copy(
            status = status ?: list[idx].status,
            progressPercent = progressPercent?.coerceIn(0, 100) ?: list[idx].progressPercent,
            resultSummary = resultSummary ?: list[idx].resultSummary,
            lastError = when (lastError) {
                "" -> null
                null -> list[idx].lastError
                else -> lastError
            },
            updatedAtMs = System.currentTimeMillis(),
        )
        list[idx] = updated
        save(list)
        return updated
    }

    @Synchronized
    fun pauseTask(id: String): C2TaskRecord? {
        val existing = getTask(id) ?: return null
        if (existing.isTerminal) return existing
        return updateTask(id, status = "PAUSED", resultSummary = existing.resultSummary ?: "Paused by user.")
    }

    @Synchronized
    fun resumeTask(id: String): C2TaskRecord? {
        val existing = getTask(id) ?: return null
        if (existing.status == "RUNNING") return existing
        return updateTask(
            id = id,
            status = "PENDING",
            progressPercent = if (existing.status == "COMPLETED") 0 else existing.progressPercent,
            lastError = "",
        )
    }

    @Synchronized
    fun cancelTask(id: String, reason: String = "Cancelled by user."): C2TaskRecord? {
        val existing = getTask(id) ?: return null
        return updateTask(id, status = "CANCELLED", resultSummary = reason)
    }

    @Synchronized
    fun deleteTask(id: String): Boolean {
        val current = getTasks()
        val filtered = current.filterNot { it.id == id }
        if (filtered.size == current.size) return false
        save(filtered)
        return true
    }

    @Synchronized
    fun clearTerminalTasks(): Int {
        val current = getTasks()
        val kept = current.filterNot { it.isTerminal }
        save(kept)
        return current.size - kept.size
    }

    /**
     * Converts any stale RUNNING tasks left behind by an OS process kill into PAUSED
     * so they can be resumed or retried cleanly without hanging UI status.
     */
    @Synchronized
    fun recoverInterruptedTasks(): Int {
        val list = getTasks().toMutableList()
        var recovered = 0
        val now = System.currentTimeMillis()
        for (i in list.indices) {
            if (list[i].status == "RUNNING") {
                list[i] = list[i].copy(
                    status = "PAUSED",
                    resultSummary = "Interrupted by process restart — tap Retry/Resume.",
                    updatedAtMs = now,
                )
                recovered++
            }
        }
        if (recovered > 0) save(list)
        return recovered
    }

    private fun save(tasks: List<C2TaskRecord>) {
        store.putString(TASKS_KEY, json.encodeToString(tasks))
    }

    companion object {
        private const val TASKS_KEY = "c2_background_tasks_json"
        private const val MAX_TASKS = 30
    }
}
