package com.c2.companion.agent

import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
import com.c2.companion.model.C2AssistantStatus
import com.c2.companion.model.C2PendingConfirmation
import com.c2.companion.model.RiskLevel
import com.c2.companion.skills.C2SkillRepository
import com.c2.companion.tools.C2ToolRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class AgentStepEvent(
    val status: C2AssistantStatus,
    val label: String,
    val detail: String,
)

data class AgentRunResult(
    val reply: String,
    val notice: String? = null,
    val routeNotice: SystemModelNotice? = null,
    val savedMemories: List<Pair<String, String>> = emptyList(),
    val usedModel: String? = null,
    val isError: Boolean = false,
    val errorCategory: String? = null,
)

class C2AgentLoop(
    private val store: C2EncryptedStore,
    private val memoryRepo: C2MemoryRepository,
    private val skillRepo: C2SkillRepository,
    private val toolRegistry: C2ToolRegistry,
    private val llmClient: LlmClient = LlmClient(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun runTurn(
        userPrompt: String,
        recentHistory: List<Pair<String, String>>,
        inlineImageBase64: String? = null,
        readOnlyMode: Boolean = false,
        onStep: (AgentStepEvent) -> Unit = {},
        requestConfirmation: suspend (C2PendingConfirmation) -> Boolean,
    ): AgentRunResult {
        val guard = ActionGuard(readOnlyMode = readOnlyMode)
        guard.resetTurn()
        C2AgentEventBus.setPaused(false)
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.UNDERSTANDING,
            explanation = "Understanding your request...",
            isBusy = true,
        )

        val systemPrompt = C2Personality.buildSystemPrompt(
            memoriesBlock = memoryRepo.buildMemoriesPromptBlock(),
            skillsBlock = skillRepo.buildSkillsPromptBlock(),
            toolsBlock = toolRegistry.promptDescriptionBlock(),
            userTitle = store.getUserTitle(),
            preferredLanguage = store.getPreferredLanguage(),
        )

        val transcript = recentHistory.takeLast(8).toMutableList()
        transcript += "user" to userPrompt

        val notices = mutableListOf<String>()
        var lastRouteNotice: SystemModelNotice? = null
        val extractedSaved = mutableListOf<Pair<String, String>>()
        var lastModel: String? = null

        for (step in 1..MAX_STEPS) {
            currentCoroutineContext().ensureActive()
            C2AgentEventBus.awaitIfPaused()
            currentCoroutineContext().ensureActive()

            val stepStatus = if (step == 1) C2AssistantStatus.THINKING else C2AssistantStatus.VERIFYING
            val stepDetail = if (step == 1) {
                "Step $step/$MAX_STEPS · querying ${store.getModel()}"
            } else {
                "Checking the result (step $step/$MAX_STEPS)..."
            }
            C2AgentEventBus.publishStatus(stepStatus, stepDetail, isBusy = true)
            onStep(AgentStepEvent(stepStatus, stepStatus.headline, stepDetail))

            val turnResult = try {
                llmClient.generate(
                    primaryKey = store.getPrimaryApiKey(),
                    model = store.getModel(),
                    fallbackModel = store.getFallbackModel(),
                    systemInstruction = systemPrompt,
                    messages = transcript,
                    inlineImageBase64 = if (step == 1) inlineImageBase64 else null,
                    onStatusNotice = { noticeMsg ->
                        notices += noticeMsg
                        C2AgentEventBus.publishStatus(C2AssistantStatus.THINKING, noticeMsg, isBusy = true)
                        onStep(AgentStepEvent(C2AssistantStatus.THINKING, "Retrying", noticeMsg))
                    },
                )
            } catch (ce: CancellationException) {
                C2AgentEventBus.publishStatus(C2AssistantStatus.READY, "Cancelled cleanly.", isBusy = false)
                throw ce
            } catch (e: LlmHttpException) {
                val safeMsg = SecretPatterns.redact(e.classification.userMessage)
                C2AgentEventBus.publishStatus(C2AssistantStatus.ERROR, safeMsg, isBusy = false)
                return AgentRunResult(
                    reply = "Error: $safeMsg",
                    notice = notices.distinct().joinToString(" ").ifBlank { null },
                    usedModel = lastModel,
                    isError = true,
                    errorCategory = e.classification.categoryLabel,
                )
            } catch (e: Exception) {
                val safeMsg = SecretPatterns.redact(e.message ?: "Request failed.")
                C2AgentEventBus.publishStatus(C2AssistantStatus.ERROR, safeMsg, isBusy = false)
                return AgentRunResult(
                    reply = "Error: $safeMsg",
                    notice = notices.distinct().joinToString(" ").ifBlank { null },
                    usedModel = lastModel,
                    isError = true,
                    errorCategory = "Request Error",
                )
            }

            lastModel = turnResult.usedModel
            turnResult.notice?.let { notices += it }
            lastRouteNotice = turnResult.routeNotice ?: lastRouteNotice

            val toolCall = parseToolCall(turnResult.text)
            if (toolCall == null) {
                val memoryTags = ReplySanitizer.extractMemoryTags(turnResult.text)
                for (tag in memoryTags) {
                    if (!SecretPatterns.containsSecret(tag.value)) {
                        runCatching {
                            memoryRepo.upsertMemory("ai_extracted", tag.key, tag.value)
                            extractedSaved += tag.key to tag.value
                        }
                    }
                }
                val clean = ReplySanitizer.sanitizeFinalReply(turnResult.text)
                    .ifBlank { "Done." }
                C2AgentEventBus.publishStatus(
                    status = C2AssistantStatus.COMPLETED,
                    explanation = "Your task is complete.",
                    isBusy = false,
                )
                return AgentRunResult(
                    reply = SecretPatterns.redact(clean),
                    notice = notices.distinct().joinToString(" ").ifBlank { null },
                    routeNotice = lastRouteNotice,
                    savedMemories = extractedSaved,
                    usedModel = lastModel,
                    isError = false,
                )
            }

            val (toolName, arguments) = toolCall
            val normalizedArgs = arguments.toString()
            val isWrite = toolRegistry.isWriteTool(toolName, arguments)
            val risk = toolRegistry.riskFor(toolName, arguments)

            when (val guardDecision = guard.beforeTool(toolName, normalizedArgs, isWrite, risk == RiskLevel.HIGH)) {
                is ActionGuard.Decision.Block -> {
                    C2AgentEventBus.publishStatus(C2AssistantStatus.EXECUTING, guardDecision.reason, isBusy = true)
                    onStep(AgentStepEvent(C2AssistantStatus.EXECUTING, "Safety Guard", guardDecision.reason))
                    transcript += "assistant" to turnResult.text
                    transcript += "user" to "Tool '$toolName' blocked by ActionGuard: ${guardDecision.reason}"
                    continue
                }
                ActionGuard.Decision.Allow -> Unit
            }

            if (risk == RiskLevel.HIGH) {
                C2AgentEventBus.publishStatus(
                    C2AssistantStatus.NEEDS_PERMISSION,
                    "Awaiting your approval for `$toolName`.",
                    isBusy = true,
                )
                onStep(AgentStepEvent(C2AssistantStatus.NEEDS_PERMISSION, "Confirmation", "Confirm `$toolName`"))
                val approved = requestConfirmation(
                    C2PendingConfirmation(
                        toolName = toolName,
                        description = "Allow C2 to run `$toolName`?",
                        argumentsJson = SecretPatterns.redact(arguments.toString()),
                        riskLevel = risk,
                    ),
                )
                if (!approved) {
                    onStep(AgentStepEvent(C2AssistantStatus.READY, "Cancelled by User", "Skipped `$toolName`"))
                    transcript += "assistant" to turnResult.text
                    transcript += "user" to "User denied confirmation for tool '$toolName'. Acknowledge and respect their choice."
                    continue
                }
            }

            C2AgentEventBus.awaitIfPaused()
            val (toolStatus, toolExplain) = C2AgentEventBus.statusForToolCall(toolName)
            C2AgentEventBus.publishStatus(toolStatus, toolExplain, isBusy = true)
            onStep(AgentStepEvent(toolStatus, toolStatus.headline, toolExplain))

            val result = toolRegistry.execute(toolName, arguments)
            if (!result.ok && result.summary.contains("permission", ignoreCase = true) ||
                result.summary.contains("not enabled", ignoreCase = true)
            ) {
                C2AgentEventBus.publishStatus(C2AssistantStatus.NEEDS_PERMISSION, result.summary.take(110), isBusy = true)
                onStep(AgentStepEvent(C2AssistantStatus.NEEDS_PERMISSION, "Permission Needed", result.summary.take(120)))
            } else {
                C2AgentEventBus.publishStatus(C2AssistantStatus.VERIFYING, "Checking the result...", isBusy = true)
                onStep(AgentStepEvent(C2AssistantStatus.VERIFYING, "Verifying", result.summary.take(120)))
            }

            transcript += "assistant" to turnResult.text
            transcript += "user" to "Tool `$toolName` result (ok=${result.ok}):\n${result.summary}\nContinue or provide your final reply."
        }

        C2AgentEventBus.publishStatus(C2AssistantStatus.COMPLETED, "Turn limit reached safely.", isBusy = false)
        return AgentRunResult(
            reply = "I reached the maximum 8-step safety limit for this turn. Tell me if you'd like me to continue from here.",
            notice = notices.distinct().joinToString(" ").ifBlank { null },
            savedMemories = extractedSaved,
            usedModel = lastModel,
            isError = false,
        )
    }

    internal fun parseToolCall(raw: String): Pair<String, JsonObject>? {
        val candidate = extractFirstJsonObject(raw) ?: return null
        return runCatching {
            val obj = json.parseToJsonElement(candidate).jsonObject
            val name = obj["tool"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            if (name.isEmpty()) return null
            val args = obj["arguments"] as? JsonObject ?: JsonObject(emptyMap())
            name to args
        }.getOrNull()
    }

    private fun extractFirstJsonObject(text: String): String? {
        val stripped = text.trim()
            .removePrefix("```json")
            .removePrefix("```JSON")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = stripped.indexOf('{')
        val end = stripped.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val slice = stripped.substring(start, end + 1)
        if (!slice.contains("\"tool\"")) return null
        return slice
    }

    companion object {
        const val MAX_STEPS = 8
    }
}
