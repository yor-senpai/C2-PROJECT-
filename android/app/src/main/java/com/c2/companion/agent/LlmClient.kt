package com.c2.companion.agent

import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.logging.C2Logger
import com.c2.companion.model.C2Defaults
import com.c2.companion.network.C2Network
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class GeminiErrorKind {
    BAD_REQUEST,
    AUTH_INVALID,
    PERMISSION_DENIED,
    MODEL_NOT_FOUND,
    QUOTA_LIMIT_ZERO,
    QUOTA_EXHAUSTED_DAY,
    RATE_LIMIT_MINUTE,
    OUT_OF_CREDIT,
    SERVER_OVERLOADED,
    TIMEOUT,
    NETWORK,
    UNKNOWN,
}

data class QuotaDiagnosticDetail(
    val metric: String? = null,
    val quotaId: String? = null,
    val limitValue: String? = null,
    val modelDimension: String? = null,
    val apiStatus: String? = null,
)

data class HttpErrorClassification(
    val kind: GeminiErrorKind,
    val statusCode: Int,
    val retryableSameKey: Boolean,
    val shouldTryFallbackModel: Boolean,
    val retryAfterMs: Long = 1500L,
    val quotaDetail: QuotaDiagnosticDetail? = null,
    val userMessage: String,
    val categoryLabel: String,
)

data class VerifiedGeminiModel(
    val name: String,
    val displayName: String,
    val supportedMethods: Set<String>,
) {
    fun supportsGenerateContent(): Boolean = supportedMethods.contains("generateContent")
    fun supportsBidiLive(): Boolean = supportedMethods.contains("bidiGenerateContent")
}

data class ModelCooldownEntry(
    val model: String,
    val cooldownUntilMs: Long,
    val errorKind: GeminiErrorKind,
    val reasonLabel: String,
)

data class LlmTurnResult(
    val text: String,
    val usedModel: String,
    val notice: String? = null,
    val routeNotice: SystemModelNotice? = null,
)

data class ApiVerificationReport(
    val primaryModelVerified: String,
    val latencyMs: Long,
    val listedModelsCount: Int,
    val chatModelAvailable: Boolean,
    val ttsModelAvailable: Boolean,
    val liveModelsAvailable: List<String> = emptyList(),
    val summary: String,
)

data class ApiDiagnosticSnapshot(
    val connected: Boolean,
    val statusLabel: String,
    val detail: String,
    val activeModel: String,
    val errorKind: GeminiErrorKind? = null,
    val httpCode: Int? = null,
    val retryAfterSeconds: Int? = null,
    val timestampMs: Long = System.currentTimeMillis(),
)

/**
 * Single Primary Gemini API Key client with:
 * - Accurate HTTP error diagnostics (400 / 401 / 403 / 404 / 429 RPM vs RPD vs limit=0 / 5xx / timeout)
 * - Retry-After header + Google RetryInfo parsing + exponential backoff
 * - Same-key legitimate model fallback (when selected model returns 404, 503, or model limit=0)
 * - In-flight request deduplication & mutual-exclusion guard to prevent accidental 429 bursts
 * - Zero backup API key logic or key rotation
 */
class LlmClient(
    private val httpClient: OkHttpClient = C2Network.httpClient,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val requestMutex = Mutex()
    private val inFlightRequests = ConcurrentHashMap<String, CompletableDeferred<LlmTurnResult>>()
    private val modelCooldowns = ConcurrentHashMap<String, ModelCooldownEntry>()
    private val cachedCatalogByKey = ConcurrentHashMap<Int, Pair<Long, List<VerifiedGeminiModel>>>()

    private val _diagnosticState = MutableStateFlow<ApiDiagnosticSnapshot?>(null)
    val diagnosticState: StateFlow<ApiDiagnosticSnapshot?> = _diagnosticState.asStateFlow()

    fun activeCooldownFor(apiKey: String, model: String): ModelCooldownEntry? {
        val key = "${apiKey.trim().hashCode()}|${model.trim()}"
        val entry = modelCooldowns[key] ?: return null
        if (System.currentTimeMillis() >= entry.cooldownUntilMs) {
            modelCooldowns.remove(key, entry)
            return null
        }
        return entry
    }

    fun clearCooldown(apiKey: String, model: String) {
        modelCooldowns.remove("${apiKey.trim().hashCode()}|${model.trim()}")
    }

    internal fun recordCooldownForTest(
        apiKey: String,
        model: String,
        errorKind: GeminiErrorKind,
        reasonLabel: String,
        cooldownMs: Long,
    ) {
        val key = "${apiKey.trim().hashCode()}|${model.trim()}"
        modelCooldowns[key] = ModelCooldownEntry(
            model = model.trim(),
            cooldownUntilMs = System.currentTimeMillis() + cooldownMs,
            errorKind = errorKind,
            reasonLabel = reasonLabel,
        )
    }

    suspend fun generate(
        primaryKey: String,
        model: String = C2Defaults.DEFAULT_CHAT_MODEL,
        fallbackModel: String = C2Defaults.FALLBACK_CHAT_MODEL,
        systemInstruction: String,
        messages: List<Pair<String, String>>,
        inlineImageBase64: String? = null,
        onStatusNotice: ((String) -> Unit)? = null,
    ): LlmTurnResult {
        val cleanKey = primaryKey.trim()
        require(cleanKey.isNotEmpty()) {
            "No Primary Gemini API key configured. Open Settings -> API & Models to add and verify your key."
        }

        val fingerprint = buildRequestFingerprint(model, fallbackModel, messages, inlineImageBase64 != null)
        inFlightRequests[fingerprint]?.let { existing ->
            return existing.await()
        }

        val deferred = CompletableDeferred<LlmTurnResult>()
        val raced = inFlightRequests.putIfAbsent(fingerprint, deferred)
        if (raced != null) {
            return raced.await()
        }

        return try {
            val result = executeWithPrimaryKey(
                cleanKey = cleanKey,
                model = model,
                fallbackModel = fallbackModel,
                systemInstruction = systemInstruction,
                messages = messages,
                inlineImageBase64 = inlineImageBase64,
                onStatusNotice = onStatusNotice,
            )
            deferred.complete(result)
            result
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            inFlightRequests.remove(fingerprint, deferred)
        }
    }

    private suspend fun executeWithPrimaryKey(
        cleanKey: String,
        model: String,
        fallbackModel: String,
        systemInstruction: String,
        messages: List<Pair<String, String>>,
        inlineImageBase64: String?,
        onStatusNotice: ((String) -> Unit)?,
    ): LlmTurnResult = withContext(Dispatchers.IO) {
        val requestedPrimary = model.trim().ifEmpty { C2Defaults.DEFAULT_CHAT_MODEL }
        val configuredFallback = fallbackModel.trim()

        // Dynamically resolve verified generateContent models for fallback safety (best-effort cached)
        val catalog = runCatching { fetchVerifiedCatalog(cleanKey) }.getOrDefault(emptyList())
        val supportedGenNames = catalog.filter { it.supportsGenerateContent() }.map { it.name }.toSet()

        val fallbackCandidates = buildList {
            if (configuredFallback.isNotEmpty() && configuredFallback != requestedPrimary) {
                if (supportedGenNames.isEmpty() || configuredFallback in supportedGenNames) {
                    add(configuredFallback)
                }
            }
            for (cand in C2Defaults.CHAT_FALLBACK_CANDIDATES) {
                if (cand != requestedPrimary && cand !in this) {
                    if (supportedGenNames.isNotEmpty() && cand in supportedGenNames) {
                        add(cand)
                    }
                }
            }
        }

        val activeCooldown = activeCooldownFor(cleanKey, requestedPrimary)
        val modelsToTry = buildList {
            if (activeCooldown == null || fallbackCandidates.isEmpty()) {
                add(requestedPrimary)
            }
            addAll(fallbackCandidates)
            if (activeCooldown != null && requestedPrimary !in this) {
                // Keep primary as last-resort recovery probe if all fallbacks also fail
                add(requestedPrimary)
            }
        }.distinct()

        var lastError: Throwable? = null
        var fallbackReason: String? = activeCooldown?.reasonLabel

        requestMutex.withLock {
            for ((modelIdx, candidateModel) in modelsToTry.withIndex()) {
                val isPrimaryCandidate = candidateModel == requestedPrimary
                val maxAttempts = if (isPrimaryCandidate && modelIdx == 0) 2 else 1
                for (attempt in 1..maxAttempts) {
                    try {
                        val started = System.currentTimeMillis()
                        val text = executeSingleRequest(
                            apiKey = cleanKey,
                            model = candidateModel,
                            systemInstruction = systemInstruction,
                            messages = messages,
                            inlineImageBase64 = inlineImageBase64,
                        )
                        val elapsed = System.currentTimeMillis() - started
                        C2Logger.d("C2Llm", "Turn completed via $candidateModel (${elapsed}ms)")

                        val routeNotice = if (!isPrimaryCandidate) {
                            val reason = fallbackReason ?: "Unavailable"
                            val notice = SystemModelNotice(
                                noticeKey = "fallback:$requestedPrimary->$candidateModel:$reason",
                                category = reason,
                                message = "Primary model '$requestedPrimary' unavailable ($reason). Using '$candidateModel'.",
                                primaryModel = requestedPrimary,
                                activeModel = candidateModel,
                                recoverable = true,
                            )
                            C2RuntimeStateManager.publishSystemModelNotice(notice)
                            notice
                        } else {
                            clearCooldown(cleanKey, requestedPrimary)
                            C2RuntimeStateManager.clearSystemModelNotice()
                            C2RuntimeStateManager.setActiveChatModel(candidateModel)
                            null
                        }

                        _diagnosticState.value = ApiDiagnosticSnapshot(
                            connected = true,
                            statusLabel = "Connected",
                            detail = "Verified response from $candidateModel in ${elapsed}ms.",
                            activeModel = candidateModel,
                        )
                        return@withContext LlmTurnResult(
                            text = text,
                            usedModel = candidateModel,
                            notice = routeNotice?.message,
                            routeNotice = routeNotice,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: LlmHttpException) {
                        lastError = e
                        val info = e.classification
                        C2Logger.w("C2Llm", "Gemini HTTP ${info.statusCode} on $candidateModel: ${info.categoryLabel}")
                        _diagnosticState.value = ApiDiagnosticSnapshot(
                            connected = false,
                            statusLabel = info.categoryLabel,
                            detail = info.userMessage,
                            activeModel = candidateModel,
                            errorKind = info.kind,
                            httpCode = info.statusCode,
                            retryAfterSeconds = if (info.retryAfterMs > 0 && (info.kind == GeminiErrorKind.RATE_LIMIT_MINUTE || info.kind == GeminiErrorKind.SERVER_OVERLOADED)) {
                                ((info.retryAfterMs + 999L) / 1000L).toInt()
                            } else {
                                null
                            },
                        )

                        // Never retry invalid payload or rejected credentials blindly
                        if (info.kind == GeminiErrorKind.BAD_REQUEST ||
                            info.kind == GeminiErrorKind.AUTH_INVALID ||
                            info.kind == GeminiErrorKind.PERMISSION_DENIED ||
                            info.kind == GeminiErrorKind.OUT_OF_CREDIT
                        ) {
                            throw e
                        }

                        // Respect Retry-After with bounded exponential backoff on transient RPM/5xx
                        if (info.retryableSameKey && attempt < maxAttempts) {
                            val backoffMs = calculateBackoffMs(attempt, info.retryAfterMs)
                            if (info.retryAfterMs > MAX_INLINE_WAIT_MS) {
                                recordCooldown(cleanKey, candidateModel, info)
                                if (info.shouldTryFallbackModel && modelIdx < modelsToTry.lastIndex) {
                                    fallbackReason = info.categoryLabel
                                    break
                                }
                                throw e
                            }
                            onStatusNotice?.invoke("${info.categoryLabel}: waiting ${(backoffMs + 500) / 1000}s before retry...")
                            delay(backoffMs)
                            continue
                        }

                        // Record cooldown so we don't repeat doomed requests +Notices on every turn
                        recordCooldown(cleanKey, candidateModel, info)

                        // Model-level fallback on SAME Primary Key only when eligible
                        if (info.shouldTryFallbackModel && modelIdx < modelsToTry.lastIndex) {
                            fallbackReason = info.categoryLabel
                            break
                        }

                        throw e
                    } catch (e: IOException) {
                        lastError = e
                        _diagnosticState.value = ApiDiagnosticSnapshot(
                            connected = false,
                            statusLabel = "Network Error",
                            detail = "Connection failed: ${SecretPatterns.redact(e.message ?: "Check internet connection.")}",
                            activeModel = candidateModel,
                            errorKind = GeminiErrorKind.NETWORK,
                        )
                        if (attempt < maxAttempts) {
                            delay(calculateBackoffMs(attempt, 900L))
                            continue
                        }
                    }
                }
            }
        }

        throw (lastError ?: IllegalStateException("Gemini request failed."))
    }

    private fun recordCooldown(apiKey: String, model: String, info: HttpErrorClassification) {
        val durationMs = when (info.kind) {
            GeminiErrorKind.QUOTA_EXHAUSTED_DAY -> info.retryAfterMs.coerceAtLeast(15 * 60_000L)
            GeminiErrorKind.QUOTA_LIMIT_ZERO, GeminiErrorKind.MODEL_NOT_FOUND -> 30 * 60_000L
            GeminiErrorKind.RATE_LIMIT_MINUTE, GeminiErrorKind.SERVER_OVERLOADED -> info.retryAfterMs.coerceAtLeast(15_000L)
            else -> return
        }
        val key = "${apiKey.trim().hashCode()}|${model.trim()}"
        modelCooldowns[key] = ModelCooldownEntry(
            model = model.trim(),
            cooldownUntilMs = System.currentTimeMillis() + durationMs,
            errorKind = info.kind,
            reasonLabel = info.categoryLabel,
        )
    }

    suspend fun probeAndRecoverPrimaryModel(
        primaryKey: String,
        primaryModel: String,
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanKey = primaryKey.trim()
        val target = primaryModel.trim().ifEmpty { C2Defaults.DEFAULT_CHAT_MODEL }
        if (cleanKey.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Primary Gemini API key missing."))
        }
        return@withContext try {
            val started = System.currentTimeMillis()
            executeSingleRequest(
                apiKey = cleanKey,
                model = target,
                systemInstruction = "Health check",
                messages = listOf("user" to "OK"),
                inlineImageBase64 = null,
            )
            val elapsed = System.currentTimeMillis() - started
            clearCooldown(cleanKey, target)
            C2RuntimeStateManager.clearSystemModelNotice()
            C2RuntimeStateManager.setActiveChatModel(target)
            _diagnosticState.value = ApiDiagnosticSnapshot(
                connected = true,
                statusLabel = "Connected",
                detail = "Primary model '$target' recovered (${elapsed}ms).",
                activeModel = target,
            )
            Result.success("Primary model '$target' recovered (${elapsed}ms).")
        } catch (e: LlmHttpException) {
            recordCooldown(cleanKey, target, e.classification)
            Result.failure(e)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun verifyApiKey(
        primaryKey: String,
        chatModel: String = C2Defaults.DEFAULT_CHAT_MODEL,
        ttsModel: String = C2Defaults.DEFAULT_TTS_MODEL,
    ): Result<ApiVerificationReport> = withContext(Dispatchers.IO) {
        val cleanKey = primaryKey.trim()
        if (cleanKey.length < 20) {
            return@withContext Result.failure(IllegalArgumentException("Primary API key format looks invalid or too short."))
        }

        val targetChat = chatModel.trim().ifEmpty { C2Defaults.DEFAULT_CHAT_MODEL }
        val targetTts = ttsModel.trim().ifEmpty { C2Defaults.DEFAULT_TTS_MODEL }

        // Step 1: Query /v1beta/models with Primary Key to verify project access & available models
        val catalogResult = runCatching { fetchVerifiedCatalog(cleanKey, forceRefresh = true) }
        val catalog = catalogResult.getOrElse { err ->
            if (err is LlmHttpException) {
                _diagnosticState.value = ApiDiagnosticSnapshot(
                    connected = false,
                    statusLabel = err.classification.categoryLabel,
                    detail = err.classification.userMessage,
                    activeModel = targetChat,
                    errorKind = err.classification.kind,
                    httpCode = err.classification.statusCode,
                )
                return@withContext Result.failure(err)
            }
            emptyList()
        }

        val chatListed = catalog.any { it.name.equals(targetChat, ignoreCase = true) && it.supportsGenerateContent() }
        val ttsListed = catalog.any { it.name.equals(targetTts, ignoreCase = true) && it.supportsGenerateContent() }
        val liveModels = catalog.filter { it.supportsBidiLive() }.map { "models/${it.name}" }

        // Step 2: Execute lightweight inference test on selected Primary Chat Model
        val startMs = System.currentTimeMillis()
        try {
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$targetChat:generateContent"
            val payload = buildJsonObject {
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", "Reply with OK") })
                        })
                    })
                })
                put("generationConfig", buildJsonObject { put("maxOutputTokens", 8) })
            }
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", cleanKey)
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            val call = httpClient.newCall(request)
            executeCancellableCall(call).use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                val latency = System.currentTimeMillis() - startMs
                if (resp.isSuccessful) {
                    clearCooldown(cleanKey, targetChat)
                    C2RuntimeStateManager.clearSystemModelNotice()
                    val ttsNote = if (catalog.isNotEmpty() && !ttsListed) {
                        " · Note: '$targetTts' not in project list."
                    } else {
                        " · TTS ready ($targetTts)"
                    }
                    val liveNote = if (liveModels.isNotEmpty()) {
                        " · Live: ${liveModels.first().removePrefix("models/")}"
                    } else {
                        ""
                    }
                    val summary = "Connected ($targetChat · ${latency}ms · ${catalog.size} models$ttsNote$liveNote)"
                    _diagnosticState.value = ApiDiagnosticSnapshot(
                        connected = true,
                        statusLabel = "Verified",
                        detail = summary,
                        activeModel = targetChat,
                    )
                    return@withContext Result.success(
                        ApiVerificationReport(
                            primaryModelVerified = targetChat,
                            latencyMs = latency,
                            listedModelsCount = catalog.size,
                            chatModelAvailable = chatListed || true,
                            ttsModelAvailable = ttsListed,
                            liveModelsAvailable = liveModels,
                            summary = summary,
                        ),
                    )
                }

                val classified = classifyHttpError(
                    statusCode = resp.code,
                    rawBody = rawBody,
                    retryAfterHeader = resp.header("Retry-After"),
                    requestedModel = targetChat,
                )
                _diagnosticState.value = ApiDiagnosticSnapshot(
                    connected = false,
                    statusLabel = classified.categoryLabel,
                    detail = classified.userMessage,
                    activeModel = targetChat,
                    errorKind = classified.kind,
                    httpCode = classified.statusCode,
                )
                return@withContext Result.failure(LlmHttpException(classified))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            val safeMsg = SecretPatterns.redact(e.message ?: "Verification failed.")
            _diagnosticState.value = ApiDiagnosticSnapshot(
                connected = false,
                statusLabel = "Network Error",
                detail = safeMsg,
                activeModel = targetChat,
                errorKind = GeminiErrorKind.NETWORK,
            )
            return@withContext Result.failure(IllegalStateException(safeMsg, e))
        }
    }

    fun peekCachedBidiModels(cleanKey: String): List<String> {
        val trimmed = cleanKey.trim()
        if (trimmed.isEmpty()) return emptyList()
        val cached = cachedCatalogByKey[trimmed.hashCode()]?.second ?: return emptyList()
        return cached.filter { it.supportsBidiLive() }.map { "models/${it.name}" }
    }

    suspend fun findVerifiedBidiModels(cleanKey: String): List<String> = withContext(Dispatchers.IO) {
        val catalog = runCatching { fetchVerifiedCatalog(cleanKey) }.getOrDefault(emptyList())
        catalog.filter { it.supportsBidiLive() }.map { "models/${it.name}" }
    }

    suspend fun fetchVerifiedCatalog(
        cleanKey: String,
        forceRefresh: Boolean = false,
    ): List<VerifiedGeminiModel> {
        val trimmed = cleanKey.trim()
        if (trimmed.isEmpty()) return emptyList()
        val keyHash = trimmed.hashCode()
        val cached = cachedCatalogByKey[keyHash]
        if (!forceRefresh && cached != null && System.currentTimeMillis() - cached.first < 5 * 60_000L) {
            return cached.second
        }
        val req = Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models?pageSize=100")
            .header("x-goog-api-key", trimmed)
            .get()
            .build()
        executeCancellableCall(httpClient.newCall(req)).use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw LlmHttpException(
                    classifyHttpError(
                        statusCode = resp.code,
                        rawBody = body,
                        retryAfterHeader = resp.header("Retry-After"),
                    ),
                )
            }
            val parsed = parseVerifiedModelCatalog(body)
            cachedCatalogByKey[keyHash] = System.currentTimeMillis() to parsed
            return parsed
        }
    }

    private suspend fun executeSingleRequest(
        apiKey: String,
        model: String,
        systemInstruction: String,
        messages: List<Pair<String, String>>,
        inlineImageBase64: String?,
    ): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val contentsArray = buildJsonArray {
            messages.forEachIndexed { index, (role, content) ->
                val geminiRole = if (role == "assistant" || role == "model") "model" else "user"
                val isLastUser = index == messages.lastIndex && geminiRole == "user"
                add(buildJsonObject {
                    put("role", geminiRole)
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", content) })
                        if (isLastUser && !inlineImageBase64.isNullOrBlank()) {
                            add(buildJsonObject {
                                put("inlineData", buildJsonObject {
                                    put("mimeType", "image/jpeg")
                                    put("data", inlineImageBase64)
                                })
                            })
                        }
                    })
                })
            }
        }

        val payload = buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", systemInstruction) })
                })
            })
            put("contents", contentsArray)
            put("generationConfig", buildJsonObject {
                put("temperature", 0.35)
                put("maxOutputTokens", 1024)
            })
        }

        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            executeCancellableCall(httpClient.newCall(request)).use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val info = classifyHttpError(
                        statusCode = response.code,
                        rawBody = rawBody,
                        retryAfterHeader = response.header("Retry-After"),
                        requestedModel = model,
                    )
                    throw LlmHttpException(info)
                }
                return parseCandidateText(rawBody)
            }
        } catch (e: SocketTimeoutException) {
            throw LlmHttpException(
                HttpErrorClassification(
                    kind = GeminiErrorKind.TIMEOUT,
                    statusCode = 504,
                    retryableSameKey = true,
                    shouldTryFallbackModel = false,
                    userMessage = "Request timed out contacting Gemini ($model). Check connectivity and tap Retry.",
                    categoryLabel = "Timeout",
                ),
            )
        }
    }

    private suspend fun executeCancellableCall(call: Call): Response {
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        runCatching { response.close() }
                    }
                }
            })
        }
    }

    private fun parseCandidateText(rawBody: String): String {
        val root = json.parseToJsonElement(rawBody).jsonObject
        val candidates = root["candidates"]?.jsonArray ?: JsonArray(emptyList())
        val first = candidates.firstOrNull()?.jsonObject
            ?: throw IllegalStateException("Gemini returned empty candidates.")
        val parts = first["content"]?.jsonObject?.get("parts")?.jsonArray ?: JsonArray(emptyList())
        return parts.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
            .joinToString("")
            .trim()
    }

    companion object {
        private const val MAX_INLINE_WAIT_MS = 6000L

        fun parseVerifiedModelCatalog(rawBody: String): List<VerifiedGeminiModel> {
            return runCatching {
                val root = Json.parseToJsonElement(rawBody).jsonObject
                val models = root["models"]?.jsonArray ?: JsonArray(emptyList())
                models.mapNotNull { elem ->
                    val obj = elem.jsonObject
                    val name = obj["name"]?.jsonPrimitive?.contentOrNull?.removePrefix("models/") ?: return@mapNotNull null
                    val display = obj["displayName"]?.jsonPrimitive?.contentOrNull ?: name
                    val methods = obj["supportedGenerationMethods"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?.toSet()
                        ?: emptySet()
                    VerifiedGeminiModel(name = name, displayName = display, supportedMethods = methods)
                }
            }.getOrDefault(emptyList())
        }

        internal fun calculateBackoffMs(attempt: Int, retryAfterMs: Long): Long {
            val base = when {
                attempt <= 1 -> retryAfterMs.coerceAtLeast(1000L)
                else -> (retryAfterMs.coerceAtLeast(1000L) * (1L shl (attempt - 1)))
            }
            return base.coerceIn(700L, MAX_INLINE_WAIT_MS)
        }

        private fun buildRequestFingerprint(
            model: String,
            fallbackModel: String,
            messages: List<Pair<String, String>>,
            hasImage: Boolean,
        ): String {
            val last = messages.lastOrNull()
            return "$model|$fallbackModel|${messages.size}|$hasImage|${last?.first}|${last?.second?.hashCode()}"
        }

        /**
         * Accurate Gemini HTTP error classifier:
         * Inspects HTTP status code, Retry-After header, Google error.status, and error.details[]
         * QuotaFailure/RetryInfo so real 429 rate-limits or model limit=0 errors are NEVER
         * misclassified as "Billing / credit limit reached".
         */
        fun classifyHttpError(
            statusCode: Int,
            rawBody: String,
            retryAfterHeader: String? = null,
            requestedModel: String? = null,
        ): HttpErrorClassification {
            val lower = rawBody.lowercase()
            val detail = parseQuotaDiagnostic(rawBody)
            val parsedRetryMs = parseRetryAfterMs(retryAfterHeader, rawBody)
            val cleanHint = extractGoogleMessage(rawBody)
            val modelSuffix = requestedModel?.takeIf { it.isNotBlank() }?.let { " [$it]" }.orEmpty()

            return when {
                statusCode == 400 || detail.apiStatus == "INVALID_ARGUMENT" -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.BAD_REQUEST,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryFallbackModel = false,
                        quotaDetail = detail,
                        categoryLabel = "Invalid Request (400)",
                        userMessage = "Invalid request (400)$modelSuffix: $cleanHint",
                    )
                }

                statusCode == 401 ||
                    detail.apiStatus == "UNAUTHENTICATED" ||
                    lower.contains("api_key_invalid") -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.AUTH_INVALID,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryFallbackModel = false,
                        quotaDetail = detail,
                        categoryLabel = "Unauthorized Key ($statusCode)",
                        userMessage = "Primary Gemini API key rejected ($statusCode): $cleanHint Check your key in Settings -> API & Models.",
                    )
                }

                statusCode == 403 || detail.apiStatus == "PERMISSION_DENIED" -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.PERMISSION_DENIED,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryFallbackModel = false,
                        quotaDetail = detail,
                        categoryLabel = "Permission / Billing ($statusCode)",
                        userMessage = "Permission or billing restriction ($statusCode)$modelSuffix: $cleanHint",
                    )
                }

                statusCode == 404 ||
                    detail.apiStatus == "NOT_FOUND" ||
                    lower.contains("is not found") -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.MODEL_NOT_FOUND,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryFallbackModel = true,
                        quotaDetail = detail,
                        categoryLabel = "Model Unavailable ($statusCode)",
                        userMessage = "Model or endpoint unavailable ($statusCode)$modelSuffix: $cleanHint",
                    )
                }

                statusCode == 402 -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.OUT_OF_CREDIT,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryFallbackModel = false,
                        quotaDetail = detail,
                        categoryLabel = "Billing Required (402)",
                        userMessage = "Billing / credit required by Google Cloud project (402)$modelSuffix: $cleanHint",
                    )
                }

                statusCode == 429 || detail.apiStatus == "RESOURCE_EXHAUSTED" -> {
                    val isZeroLimit = detail.limitValue == "0" ||
                        Regex("""limit\s*[:=]\s*0\b""", RegexOption.IGNORE_CASE).containsMatchIn(rawBody)
                    val isDaily = lower.contains("per_day") ||
                        lower.contains("perday") ||
                        lower.contains("requestsperday") ||
                        lower.contains("per day") ||
                        (detail.quotaId?.contains("PerDay", ignoreCase = true) == true)

                    when {
                        isZeroLimit -> {
                            val metricInfo = detail.quotaId ?: detail.metric ?: "model_quota_0"
                            HttpErrorClassification(
                                kind = GeminiErrorKind.QUOTA_LIMIT_ZERO,
                                statusCode = 429,
                                retryableSameKey = false,
                                shouldTryFallbackModel = true,
                                retryAfterMs = parsedRetryMs,
                                quotaDetail = detail,
                                categoryLabel = "Quota Limit 0 (429)",
                                userMessage = "Model quota is 0 for '$requestedModel' (429, $metricInfo). This Primary Key's Google AI Studio project has zero allowance for this model (or Free Tier requires linking an account in AI Studio).",
                            )
                        }

                        isDaily -> {
                            HttpErrorClassification(
                                kind = GeminiErrorKind.QUOTA_EXHAUSTED_DAY,
                                statusCode = 429,
                                retryableSameKey = false,
                                shouldTryFallbackModel = true,
                                retryAfterMs = parsedRetryMs,
                                quotaDetail = detail,
                                categoryLabel = "Daily Quota (429)",
                                userMessage = "Daily Gemini quota (RPD) reached (429)$modelSuffix. Resets at midnight PT or use a lighter fallback model. $cleanHint",
                            )
                        }

                        else -> {
                            val waitSec = ((parsedRetryMs + 999L) / 1000L).coerceAtLeast(1L)
                            val metricTag = detail.quotaId?.let { " ($it)" }.orEmpty()
                            HttpErrorClassification(
                                kind = GeminiErrorKind.RATE_LIMIT_MINUTE,
                                statusCode = 429,
                                retryableSameKey = true,
                                shouldTryFallbackModel = false,
                                retryAfterMs = parsedRetryMs,
                                quotaDetail = detail,
                                categoryLabel = "Rate Limit (429)",
                                userMessage = "Rate limit hit (429)$metricTag$modelSuffix — wait ~${waitSec}s and retry. $cleanHint",
                            )
                        }
                    }
                }

                statusCode in 500..599 ||
                    detail.apiStatus == "UNAVAILABLE" ||
                    detail.apiStatus == "INTERNAL" -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.SERVER_OVERLOADED,
                        statusCode = statusCode,
                        retryableSameKey = true,
                        shouldTryFallbackModel = true,
                        retryAfterMs = parsedRetryMs,
                        quotaDetail = detail,
                        categoryLabel = "Server Busy ($statusCode)",
                        userMessage = "Google Gemini servers temporarily unavailable ($statusCode)$modelSuffix. Try again shortly.",
                    )
                }

                else -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.UNKNOWN,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryFallbackModel = false,
                        quotaDetail = detail,
                        categoryLabel = "HTTP $statusCode Error",
                        userMessage = "Gemini error HTTP $statusCode$modelSuffix: $cleanHint",
                    )
                }
            }
        }

        private fun parseRetryAfterMs(retryAfterHeader: String?, rawBody: String): Long {
            retryAfterHeader?.trim()?.toDoubleOrNull()?.let { sec ->
                if (sec > 0) return (sec * 1000.0).toLong().coerceIn(500L, 60_000L)
            }
            // Google RetryInfo JSON: "retryDelay": "4.5s" or "15s"
            Regex(""""retryDelay"\s*:\s*"(\d+(?:\.\d+)?)s"""", RegexOption.IGNORE_CASE)
                .find(rawBody)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { sec ->
                    return (sec * 1000.0).toLong().coerceIn(500L, 60_000L)
                }
            // Inline prose: "Please retry in 3.2s"
            Regex("""retry\s+in\s+(\d+(?:\.\d+)?)s""", RegexOption.IGNORE_CASE)
                .find(rawBody)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { sec ->
                    return (sec * 1000.0).toLong().coerceIn(500L, 60_000L)
                }
            return 1600L
        }

        private fun parseQuotaDiagnostic(rawBody: String): QuotaDiagnosticDetail {
            return runCatching {
                val root = Json.parseToJsonElement(rawBody).jsonObject
                val errObj = root["error"]?.jsonObject ?: return QuotaDiagnosticDetail()
                val apiStatus = errObj["status"]?.jsonPrimitive?.contentOrNull
                val details = errObj["details"]?.jsonArray
                var metric: String? = null
                var quotaId: String? = null
                var limitValue: String? = null
                var modelDim: String? = null

                details?.forEach { elem ->
                    val obj = elem.jsonObject
                    val violations = obj["violations"]?.jsonArray
                    val firstViolation = violations?.firstOrNull()?.jsonObject
                    if (firstViolation != null) {
                        metric = metric ?: firstViolation["quotaMetric"]?.jsonPrimitive?.contentOrNull
                        quotaId = quotaId ?: firstViolation["quotaId"]?.jsonPrimitive?.contentOrNull
                        limitValue = limitValue ?: firstViolation["quotaValue"]?.jsonPrimitive?.contentOrNull
                        modelDim = modelDim ?: firstViolation["quotaDimensions"]?.jsonObject?.get("model")?.jsonPrimitive?.contentOrNull
                    }
                }
                QuotaDiagnosticDetail(
                    metric = metric,
                    quotaId = quotaId,
                    limitValue = limitValue,
                    modelDimension = modelDim,
                    apiStatus = apiStatus,
                )
            }.getOrDefault(QuotaDiagnosticDetail())
        }

        private fun extractGoogleMessage(rawBody: String): String {
            val fallback = SecretPatterns.redact(rawBody).take(220)
            return runCatching {
                val obj = Json.parseToJsonElement(rawBody).jsonObject
                val msg = obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                SecretPatterns.redact(msg ?: fallback).take(240)
            }.getOrDefault(fallback)
        }
    }
}

class LlmHttpException(
    val classification: HttpErrorClassification,
) : RuntimeException(classification.userMessage)
