package com.c2.companion.agent

import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.memory.C2EncryptedStore
import com.c2.companion.memory.C2MemoryRepository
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
    val label: String,
    val detail: String,
)

data class AgentRunResult(
    val reply: String,
    val notice: String? = null,
    val savedMemories: List<Pair<String, String>> = emptyList(),
    val usedModel: String? = null,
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
        val extractedSaved = mutableListOf<Pair<String, String>>()
        var lastModel: String? = null

        for (step in 1..MAX_STEPS) {
            currentCoroutineContext().ensureActive()
            onStep(AgentStepEvent("Thinking", "Step $step/$MAX_STEPS · querying Gemini"))

            val turnResult = try {
                llmClient.generate(
                    primaryKey = store.getPrimaryApiKey(),
                    backupKey = store.getBackupApiKey(),
                    activeSlot = store.getActiveKeySlot(),
                    model = store.getModel(),
                    fallbackModel = store.getFallbackModel(),
                    systemInstruction = systemPrompt,
                    messages = transcript,
                    inlineImageBase64 = if (step == 1) inlineImageBase64 else null,
                    onKeyRotated = { newSlot, msg ->
                        store.setActiveKeySlot(newSlot)
                        notices += msg
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                return AgentRunResult(
                    reply = "Error: ${SecretPatterns.redact(e.message ?: "Request failed.")}",
                    notice = notices.distinct().joinToString(" ").ifBlank { null },
                    usedModel = lastModel,
                )
            }

            lastModel = turnResult.usedModel
            turnResult.notice?.let { notices += it }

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
                return AgentRunResult(
                    reply = SecretPatterns.redact(clean),
                    notice = notices.distinct().joinToString(" ").ifBlank { null },
                    savedMemories = extractedSaved,
                    usedModel = lastModel,
                )
            }

            val (toolName, arguments) = toolCall
            val normalizedArgs = arguments.toString()
            val isWrite = toolRegistry.isWriteTool(toolName, arguments)
            val risk = toolRegistry.riskFor(toolName, arguments)

            when (val guardDecision = guard.beforeTool(toolName, normalizedArgs, isWrite, risk == RiskLevel.HIGH)) {
                is ActionGuard.Decision.Block -> {
                    onStep(AgentStepEvent("Safety Guard", guardDecision.reason))
                    transcript += "assistant" to turnResult.text
                    transcript += "user" to "Tool '$toolName' blocked by ActionGuard: ${guardDecision.reason}"
                    continue
                }
                ActionGuard.Decision.Allow -> Unit
            }

            if (risk == RiskLevel.HIGH) {
                onStep(AgentStepEvent("Awaiting Confirmation", "Confirm `$toolName`"))
                val approved = requestConfirmation(
                    C2PendingConfirmation(
                        toolName = toolName,
                        description = "Allow C2 to run `$toolName`?",
                        argumentsJson = SecretPatterns.redact(arguments.toString()),
                        riskLevel = risk,
                    ),
                )
                if (!approved) {
                    onStep(AgentStepEvent("Cancelled by User", "Skipped `$toolName`"))
                    transcript += "assistant" to turnResult.text
                    transcript += "user" to "User denied confirmation for tool '$toolName'. Acknowledge and respect their choice."
                    continue
                }
            }

            onStep(AgentStepEvent("Executing", "$toolName(...)"))
            val result = toolRegistry.execute(toolName, arguments)
            onStep(AgentStepEvent(if (result.ok) "Verified" else "Tool Issue", result.summary.take(120)))

            transcript += "assistant" to turnResult.text
            transcript += "user" to "Tool `$toolName` result (ok=${result.ok}):\n${result.summary}\nContinue or provide your final reply."
        }

        return AgentRunResult(
            reply = "I reached the maximum 8-step safety limit for this turn. Tell me if you'd like me to continue from here.",
            notice = notices.distinct().joinToString(" ").ifBlank { null },
            savedMemories = extractedSaved,
            usedModel = lastModel,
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
