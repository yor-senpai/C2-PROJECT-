package com.c2.companion.agent

import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.model.C2Defaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

enum class GeminiErrorKind {
    AUTH_INVALID,
    MODEL_NOT_FOUND,
    RATE_LIMIT_MINUTE,
    QUOTA_EXHAUSTED_DAY,
    OUT_OF_CREDIT,
    SERVER_OVERLOADED,
    BAD_REQUEST,
    TIMEOUT,
    NETWORK,
    UNKNOWN,
}

data class HttpErrorClassification(
    val kind: GeminiErrorKind,
    val statusCode: Int,
    val retryableSameKey: Boolean,
    val shouldTryBackupKey: Boolean,
    val shouldTryFallbackModel: Boolean,
    val retryAfterMs: Long = 1200L,
    val userMessage: String,
)

data class LlmTurnResult(
    val text: String,
    val usedKeySlot: String,
    val usedModel: String,
    val notice: String? = null,
)

/**
 * HTTP Gemini client adapted with AURA's QuotaExhaustion / RetryPolicy and C2's
 * dual-key rotation (primary + backup) and automatic fallback model routing.
 */
class LlmClient(
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(24, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    data class KeySlot(val slot: String, val key: String)

    suspend fun generate(
        primaryKey: String,
        backupKey: String = "",
        activeSlot: String = "primary",
        model: String = C2Defaults.DEFAULT_CHAT_MODEL,
        fallbackModel: String = C2Defaults.FALLBACK_CHAT_MODEL,
        systemInstruction: String,
        messages: List<Pair<String, String>>,
        inlineImageBase64: String? = null,
        onKeyRotated: ((newSlot: String, notice: String) -> Unit)? = null,
    ): LlmTurnResult = withContext(Dispatchers.IO) {
        val slots = orderedKeySlots(primaryKey, backupKey, activeSlot)
        require(slots.isNotEmpty()) {
            "No Gemini API key configured. Open Settings -> API Keys to add and verify your key."
        }

        val modelsToTry = listOf(
            model.trim().ifEmpty { C2Defaults.DEFAULT_CHAT_MODEL },
            fallbackModel.trim().ifEmpty { C2Defaults.FALLBACK_CHAT_MODEL },
            C2Defaults.LEGACY_ALIAS_MODEL,
        ).distinct()

        var lastError: Throwable? = null
        var rotationNotice: String? = null

        for ((slotIdx, keySlot) in slots.withIndex()) {
            for ((modelIdx, candidateModel) in modelsToTry.withIndex()) {
                val maxAttempts = if (modelIdx == 0) 2 else 1
                for (attempt in 1..maxAttempts) {
                    try {
                        val text = executeSingleRequest(
                            apiKey = keySlot.key,
                            model = candidateModel,
                            systemInstruction = systemInstruction,
                            messages = messages,
                            inlineImageBase64 = inlineImageBase64,
                        )
                        val combinedNotice = buildList {
                            rotationNotice?.let(::add)
                            if (candidateModel != modelsToTry.first()) {
                                add("Used fallback model '$candidateModel'.")
                            }
                        }.joinToString(" ").ifBlank { null }

                        return@withContext LlmTurnResult(
                            text = text,
                            usedKeySlot = keySlot.slot,
                            usedModel = candidateModel,
                            notice = combinedNotice,
                        )
                    } catch (e: LlmHttpException) {
                        lastError = e
                        val info = e.classification

                        // Fail fast on malformed requests
                        if (info.kind == GeminiErrorKind.BAD_REQUEST) throw e

                        // Transient rate limit/overload with retry budget remaining
                        if (info.retryableSameKey && attempt < maxAttempts) {
                            delay(info.retryAfterMs.coerceAtMost(2500L))
                            continue
                        }

                        // Switch to fallback model if 404 or overloaded
                        if (info.shouldTryFallbackModel && modelIdx < modelsToTry.lastIndex) {
                            break
                        }

                        // Rotate to backup key when quota / auth / rate limit fails on active key
                        if (info.shouldTryBackupKey && slotIdx < slots.lastIndex) {
                            val nextSlot = slots[slotIdx + 1]
                            val msg = "Switched to ${nextSlot.slot} Gemini key (${info.kind.name.lowercase().replace('_', ' ')})."
                            rotationNotice = msg
                            onKeyRotated?.invoke(nextSlot.slot, msg)
                            break // exits attempt loop; outer model check triggers next key
                        }

                        if (!info.shouldTryFallbackModel && !info.shouldTryBackupKey) {
                            throw e
                        }
                    } catch (e: IOException) {
                        lastError = e
                        if (attempt < maxAttempts) {
                            delay(900L)
                            continue
                        }
                    }
                }
                if (rotationNotice != null && slotIdx < slots.lastIndex) {
                    // Break model loop to try next key on preferred primary model
                    break
                }
            }
        }

        throw (lastError ?: IllegalStateException("Gemini request failed."))
    }

    suspend fun verifyApiKey(
        apiKey: String,
        model: String = C2Defaults.DEFAULT_CHAT_MODEL,
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.length < 20) {
            return@withContext Result.failure(IllegalArgumentException("API key format looks too short."))
        }
        val candidates = listOf(
            model.trim().ifEmpty { C2Defaults.DEFAULT_CHAT_MODEL },
            C2Defaults.FALLBACK_CHAT_MODEL,
            C2Defaults.LEGACY_ALIAS_MODEL,
        ).distinct()

        var latestFailure: Throwable? = null
        for (m in candidates) {
            try {
                val url = "https://generativelanguage.googleapis.com/v1beta/models/${m}:generateContent?key=$cleanKey"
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
                    .post(payload.toString().toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(request).execute().use { resp ->
                    val rawBody = resp.body?.string().orEmpty()
                    if (resp.isSuccessful) {
                        return@withContext Result.success("Verified ($m)")
                    }
                    val classified = classifyHttpError(resp.code, rawBody)
                    latestFailure = LlmHttpException(classified)
                    if (classified.kind != GeminiErrorKind.MODEL_NOT_FOUND) {
                        return@withContext Result.failure(latestFailure!!)
                    }
                }
            } catch (e: Exception) {
                latestFailure = e
            }
        }
        Result.failure(latestFailure ?: IllegalStateException("Verification failed."))
    }

    private fun executeSingleRequest(
        apiKey: String,
        model: String,
        systemInstruction: String,
        messages: List<Pair<String, String>>,
        inlineImageBase64: String?,
    ): String {
        val cleanKey = apiKey.trim()
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$cleanKey"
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
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                val rawBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val info = classifyHttpError(response.code, rawBody)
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
                    shouldTryBackupKey = false,
                    shouldTryFallbackModel = false,
                    userMessage = "Gemini request timed out. Check internet and tap Retry.",
                ),
            )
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
        fun orderedKeySlots(primaryKey: String, backupKey: String, activeSlot: String): List<KeySlot> {
            val p = primaryKey.trim()
            val b = backupKey.trim()
            val list = mutableListOf<KeySlot>()
            if (activeSlot == "backup") {
                if (b.isNotEmpty()) list += KeySlot("backup", b)
                if (p.isNotEmpty()) list += KeySlot("primary", p)
            } else {
                if (p.isNotEmpty()) list += KeySlot("primary", p)
                if (b.isNotEmpty()) list += KeySlot("backup", b)
            }
            return list
        }

        /**
         * Pure HTTP status + body classifier (adapted from AURA's QuotaExhaustion.kt).
         */
        fun classifyHttpError(statusCode: Int, rawBody: String): HttpErrorClassification {
            val lower = rawBody.lowercase()
            val extractedRetryMs = Regex("""retry\s+in\s+(\d+(?:\.\d+)?)s""", RegexOption.IGNORE_CASE)
                .find(rawBody)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { (it * 1000).toLong() }
                ?.coerceIn(500L, 4000L) ?: 1400L

            val cleanHint = extractGoogleMessage(rawBody)
            return when {
                statusCode == 401 || statusCode == 403 ||
                    lower.contains("api_key_invalid") || lower.contains("permission_denied") -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.AUTH_INVALID,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryBackupKey = true,
                        shouldTryFallbackModel = false,
                        userMessage = "API key rejected ($statusCode): $cleanHint",
                    )
                }
                statusCode == 404 || lower.contains("is not found") -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.MODEL_NOT_FOUND,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryBackupKey = false,
                        shouldTryFallbackModel = true,
                        userMessage = "Model unavailable ($statusCode): $cleanHint",
                    )
                }
                statusCode == 402 || lower.contains("billing") || lower.contains("credit") -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.OUT_OF_CREDIT,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryBackupKey = true,
                        shouldTryFallbackModel = false,
                        userMessage = "Billing / credit limit reached ($statusCode): $cleanHint",
                    )
                }
                statusCode == 429 && (lower.contains("per_day") || lower.contains("daily") || lower.contains("requestsperday")) -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.QUOTA_EXHAUSTED_DAY,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryBackupKey = true,
                        shouldTryFallbackModel = true,
                        userMessage = "Daily Gemini quota reached (429): $cleanHint",
                    )
                }
                statusCode == 429 || lower.contains("resource_exhausted") || lower.contains("rate_limit") -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.RATE_LIMIT_MINUTE,
                        statusCode = statusCode,
                        retryableSameKey = true,
                        shouldTryBackupKey = true,
                        shouldTryFallbackModel = false,
                        retryAfterMs = extractedRetryMs,
                        userMessage = "Rate limit reached (429). $cleanHint",
                    )
                }
                statusCode == 503 || statusCode == 502 || lower.contains("overloaded") || lower.contains("unavailable") -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.SERVER_OVERLOADED,
                        statusCode = statusCode,
                        retryableSameKey = true,
                        shouldTryBackupKey = false,
                        shouldTryFallbackModel = true,
                        retryAfterMs = 1200L,
                        userMessage = "Gemini servers temporarily busy ($statusCode). Try again.",
                    )
                }
                statusCode == 400 -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.BAD_REQUEST,
                        statusCode = statusCode,
                        retryableSameKey = false,
                        shouldTryBackupKey = false,
                        shouldTryFallbackModel = false,
                        userMessage = "Request error (400): $cleanHint",
                    )
                }
                else -> {
                    HttpErrorClassification(
                        kind = GeminiErrorKind.UNKNOWN,
                        statusCode = statusCode,
                        retryableSameKey = statusCode >= 500,
                        shouldTryBackupKey = statusCode >= 500,
                        shouldTryFallbackModel = false,
                        userMessage = "Gemini error HTTP $statusCode: $cleanHint",
                    )
                }
            }
        }

        private fun extractGoogleMessage(rawBody: String): String {
            val fallback = SecretPatterns.redact(rawBody).take(220)
            return runCatching {
                val obj = Json.parseToJsonElement(rawBody).jsonObject
                val msg = obj["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                SecretPatterns.redact(msg ?: fallback).take(220)
            }.getOrDefault(fallback)
        }
    }
}

class LlmHttpException(
    val classification: HttpErrorClassification,
) : RuntimeException(classification.userMessage)
