package com.c2.companion.agent

import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.model.CompanionStatus
import com.c2.companion.model.ConfirmationRequest
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tools.C2ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.resume

class C2AgentLoop(
    private val llm: LlmClient,
    private val tools: C2ToolRegistry,
    private val memoryRepo: C2MemoryRepository,
    private val skillRepo: C2SkillRepository,
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun runTurn(
        userInput: String,
        config: LlmConfig,
        onStatus: (CompanionStatus, String) -> Unit,
        onConfirmRequired: (ConfirmationRequest) -> Unit,
    ): String {
        val toolCatalog = tools.specs.joinToString("\n") { "- ${it.name}: ${it.description} args=${it.parametersSchema}" }
        val systemPrompt = C2Personality.buildSystemPrompt(
            userName = memoryRepo.getUserName(),
            memoryBlock = memoryRepo.buildMemoryPromptBlock(),
            skillsBlock = skillRepo.buildSkillsPromptBlock(),
        ) + "\n\nTools:\n$toolCatalog"

        val conversation = mutableListOf<Pair<String, String>>()
        memoryRepo.getHistory().takeLast(8).forEach { msg ->
            if (msg.role == "user" || msg.role == "assistant") {
                conversation.add(msg.role to msg.text)
            }
        }
        conversation.add("user" to userInput)

        for (step in 1..MAX_STEPS) {
            onStatus(CompanionStatus.THINKING, "Step $step/$MAX_STEPS")
            val reply = llm.generate(config, systemPrompt, conversation).getOrElse { err ->
                if (err is CancellationException) throw err
                onStatus(CompanionStatus.ERROR, err.message ?: "Provider error")
                return "Error: ${err.message ?: "Provider failed"}"
            }

            val toolCall = parseToolCall(reply)
            if (toolCall == null) {
                onStatus(CompanionStatus.COMPLETED, "Ready")
                return reply
            }

            val (toolName, args) = toolCall
            onStatus(CompanionStatus.EXECUTING_TASK, "Running $toolName")
            var res = tools.execute(toolName, args, userConfirmed = false)
            if (res.requiresUserConfirmation) {
                onStatus(CompanionStatus.WAITING_FOR_PERMISSION, "Confirm $toolName")
                val approved = askUser(toolName, args.toString(), onConfirmRequired)
                if (!approved) {
                    conversation.add("assistant" to reply)
                    conversation.add("user" to "Tool '$toolName' was denied by user.")
                    continue
                }
                onStatus(CompanionStatus.EXECUTING_TASK, "Running $toolName")
                res = tools.execute(toolName, args, userConfirmed = true)
            }

            onStatus(CompanionStatus.VERIFYING_ACTION, "Verified $toolName")
            conversation.add("assistant" to reply)
            conversation.add("user" to "Tool '$toolName' result (ok=${res.ok}): ${res.output}")
        }

        onStatus(CompanionStatus.COMPLETED, "Max steps reached")
        return "Reached maximum step limit ($MAX_STEPS)."
    }

    internal fun parseToolCall(raw: String): Pair<String, JsonObject>? {
        val trimmed = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (!trimmed.startsWith("{")) return null
        return runCatching {
            val obj = json.parseToJsonElement(trimmed).jsonObject
            val name = obj["tool"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
            val args = (obj["arguments"] as? JsonObject) ?: JsonObject(emptyMap())
            name to args
        }.getOrNull()
    }

    private suspend fun askUser(
        toolName: String,
        argsSummary: String,
        onConfirmRequired: (ConfirmationRequest) -> Unit,
    ): Boolean = suspendCancellableCoroutine { cont ->
        onConfirmRequired(
            ConfirmationRequest(
                toolName = toolName,
                reason = "This action modifies device or app state.",
                argsSummary = argsSummary,
                onDecision = { approved ->
                    if (cont.isActive) cont.resume(approved)
                },
            ),
        )
    }

    companion object {
        const val MAX_STEPS = 8
    }
}
