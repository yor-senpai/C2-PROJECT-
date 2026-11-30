package com.c2.companion.tasks

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.c2.companion.agent.C2AgentLoop
import com.c2.companion.agent.LlmClient
import com.c2.companion.agent.LlmConfig
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tools.C2ToolRegistry

class C2BackgroundWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        val goal = inputData.getString(KEY_GOAL) ?: return Result.failure()
        val store = C2EncryptedStore(applicationContext)
        val taskStore = C2TaskStore(store)
        val apiKey = store.getString("c2_api_key", "").orEmpty()
        if (apiKey.isBlank()) {
            taskStore.updateTask(taskId, status = "FAILED", currentAction = "Missing API key", progressPercent = 0)
            return Result.failure()
        }

        taskStore.updateTask(taskId, status = "RUNNING", currentAction = "Executing in background", progressPercent = 25)
        val agent = C2AgentLoop(
            llm = LlmClient(),
            tools = C2ToolRegistry(applicationContext),
            memoryRepo = C2MemoryRepository(store),
            skillRepo = C2SkillRepository(store),
        )
        val config = LlmConfig(
            provider = store.getString("c2_provider", "gemini") ?: "gemini",
            apiKey = apiKey,
            model = store.getString("c2_model", "gemini-2.5-flash") ?: "gemini-2.5-flash",
            baseUrl = store.getString("c2_base_url", "") ?: "",
        )

        val output = agent.runTurn(
            userInput = goal,
            config = config,
            onStatus = { status, detail ->
                taskStore.updateTask(taskId, status = "RUNNING", currentAction = "${status.label}: $detail", progressPercent = 60)
            },
            onConfirmRequired = { req -> req.onDecision(false) },
        )

        taskStore.updateTask(
            id = taskId,
            status = "COMPLETED",
            currentAction = "Done",
            progressPercent = 100,
            resultSummary = output.take(300),
        )
        return Result.success()
    }

    companion object {
        const val KEY_TASK_ID = "task_id"
        const val KEY_GOAL = "goal"

        fun enqueue(context: Context, taskId: String, goal: String) {
            val req = OneTimeWorkRequestBuilder<C2BackgroundWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(Data.Builder().putString(KEY_TASK_ID, taskId).putString(KEY_GOAL, goal).build())
                .addTag(taskId)
                .build()
            WorkManager.getInstance(context).enqueue(req)
        }
    }
}
