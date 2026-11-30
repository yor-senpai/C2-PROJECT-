package com.c2.companion.tasks

import com.c2.companion.memory.KeyValueStore
import com.c2.companion.model.BackgroundTaskRecord
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

class C2TaskStore(private val store: KeyValueStore) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun getTasks(): List<BackgroundTaskRecord> {
        val raw = store.getString(KEY_TASKS) ?: return emptyList()
        return runCatching { json.decodeFromString<List<BackgroundTaskRecord>>(raw) }.getOrElse { emptyList() }
    }

    fun createTask(goal: String): BackgroundTaskRecord {
        val task = BackgroundTaskRecord(
            id = "task_${UUID.randomUUID().toString().take(8)}",
            goal = goal.trim(),
            status = "PENDING",
            currentAction = "Queued",
            progressPercent = 0,
        )
        val updated = (listOf(task) + getTasks()).take(MAX_TASKS)
        store.putString(KEY_TASKS, json.encodeToString(updated))
        return task
    }

    fun updateTask(
        id: String,
        status: String? = null,
        currentAction: String? = null,
        progressPercent: Int? = null,
        resultSummary: String? = null,
    ): BackgroundTaskRecord? {
        var found: BackgroundTaskRecord? = null
        val updated = getTasks().map { t ->
            if (t.id == id) {
                t.copy(
                    status = status ?: t.status,
                    currentAction = currentAction ?: t.currentAction,
                    progressPercent = progressPercent ?: t.progressPercent,
                    resultSummary = resultSummary ?: t.resultSummary,
                    updatedAtMs = System.currentTimeMillis(),
                ).also { found = it }
            } else t
        }
        if (found != null) store.putString(KEY_TASKS, json.encodeToString(updated))
        return found
    }

    companion object {
        private const val KEY_TASKS = "c2_tasks_json"
        private const val MAX_TASKS = 25
    }
}
