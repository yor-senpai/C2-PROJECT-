package com.c2.companion.tasks

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.c2.companion.agent.C2AgentLoop
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.services.C2ForegroundService
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tools.C2ToolRegistry
import kotlinx.coroutines.CancellationException
import java.util.concurrent.TimeUnit

class C2BackgroundWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val taskId = inputData.getString(KEY_TASK_ID) ?: return Result.failure()
        val prompt = inputData.getString(KEY_PROMPT)?.takeIf { it.isNotBlank() } ?: return Result.failure()

        val store = C2EncryptedStore(applicationContext)
        val taskStore = C2TaskStore(store)
        val existing = taskStore.getTask(taskId) ?: return Result.failure()

        if (existing.status == "CANCELLED" || existing.status == "PAUSED") {
            return Result.success()
        }

        taskStore.updateTask(taskId, status = "RUNNING", progressPercent = 20, lastError = "")

        return try {
            val memRepo = C2MemoryRepository(store)
            val skillRepo = C2SkillRepository(store)
            val tools = C2ToolRegistry(applicationContext, store, memRepo)
            val agent = C2AgentLoop(store, memRepo, skillRepo, tools)

            val result = agent.runTurn(
                userPrompt = prompt,
                recentHistory = emptyList(),
                readOnlyMode = true,
                onStep = { step ->
                    if (!isStopped) {
                        taskStore.updateTask(
                            taskId,
                            status = "RUNNING",
                            progressPercent = 65,
                            resultSummary = "${step.label}: ${step.detail}",
                        )
                    }
                },
                requestConfirmation = { _ -> false },
            )

            if (isStopped) {
                taskStore.pauseTask(taskId)
                return Result.retry()
            }

            if (result.reply.startsWith("Error:")) {
                taskStore.updateTask(
                    taskId,
                    status = "FAILED",
                    progressPercent = 100,
                    resultSummary = result.reply,
                    lastError = result.reply,
                )
                C2ForegroundService.postTaskNotification(applicationContext, "C2 Task Failed", result.reply, taskId)
                return Result.failure()
            }

            taskStore.updateTask(
                taskId,
                status = "COMPLETED",
                progressPercent = 100,
                resultSummary = result.reply,
                lastError = "",
            )
            C2ForegroundService.postTaskNotification(applicationContext, "C2 Task Finished", result.reply, taskId)
            Result.success()
        } catch (ce: CancellationException) {
            val current = taskStore.getTask(taskId)
            if (current != null && current.status != "CANCELLED") {
                taskStore.pauseTask(taskId)
            }
            Result.failure()
        } catch (e: Exception) {
            val errMsg = e.message ?: "Unexpected worker error"
            taskStore.updateTask(
                taskId,
                status = "FAILED",
                progressPercent = 0,
                resultSummary = "Failed: $errMsg",
                lastError = errMsg,
            )
            C2ForegroundService.postTaskNotification(applicationContext, "C2 Task Error", errMsg, taskId)
            Result.failure()
        }
    }

    companion object {
        private const val KEY_TASK_ID = "task_id"
        private const val KEY_PROMPT = "prompt"

        fun uniqueWorkName(taskId: String): String = "c2_bg_task_$taskId"

        fun enqueue(context: Context, taskId: String, prompt: String) {
            val req = OneTimeWorkRequestBuilder<C2BackgroundWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build(),
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(
                    Data.Builder()
                        .putString(KEY_TASK_ID, taskId)
                        .putString(KEY_PROMPT, prompt)
                        .build(),
                )
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(uniqueWorkName(taskId), ExistingWorkPolicy.REPLACE, req)
        }

        fun cancelWork(context: Context, taskId: String) {
            WorkManager.getInstance(context.applicationContext)
                .cancelUniqueWork(uniqueWorkName(taskId))
        }
    }
}
