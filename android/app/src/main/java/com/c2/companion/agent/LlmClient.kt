package com.c2.companion.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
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
import java.util.concurrent.TimeUnit

data class LlmConfig(
    val provider: String = "gemini",
    val apiKey: String = "",
    val model: String = "gemini-2.5-flash",
    val baseUrl: String = "",
)

class LlmClient {
    private val json = Json { ignoreUnknownKeys = true }
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun generate(
        config: LlmConfig,
        systemPrompt: String,
        messages: List<Pair<String, String>>,
    ): Result<String> = withContext(Dispatchers.IO) {
        if (config.apiKey.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Missing API key. Add it in Settings."))
        }
        runCatching {
            withTimeout(22_000L) {
                if (config.provider == "openai_compat") {
                    requestOpenAi(config, systemPrompt, messages)
                } else {
                    requestGemini(config, systemPrompt, messages)
                }
            }
        }
    }

    private fun requestGemini(
        config: LlmConfig,
        systemPrompt: String,
        messages: List<Pair<String, String>>,
    ): String {
        val model = config.model.ifBlank { "gemini-2.5-flash" }
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${config.apiKey}"
        val payload = buildJsonObject {
            put("systemInstruction", buildJsonObject {
                put("parts", buildJsonArray { add(buildJsonObject { put("text", systemPrompt) }) })
            })
            put("contents", buildJsonArray {
                messages.forEach { (role, text) ->
                    add(buildJsonObject {
                        put("role", if (role == "assistant") "model" else "user")
                        put("parts", buildJsonArray { add(buildJsonObject { put("text", text) }) })
                    })
                }
            })
        }
        val req = Request.Builder()
            .url(url)
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Gemini HTTP ${resp.code}: ${raw.take(200)}")
            val root = json.parseToJsonElement(raw).jsonObject
            val candidate = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject
            val parts = candidate?.get("content")?.jsonObject?.get("parts")?.jsonArray
            val text = parts?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            return text?.trim().orEmpty().ifEmpty { "Empty response from Gemini." }
        }
    }

    private fun requestOpenAi(
        config: LlmConfig,
        systemPrompt: String,
        messages: List<Pair<String, String>>,
    ): String {
        val base = config.baseUrl.trimEnd('/').ifEmpty { "https://api.openai.com/v1" }
        val payload = buildJsonObject {
            put("model", config.model.ifBlank { "gpt-4o-mini" })
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                messages.forEach { (role, text) ->
                    add(buildJsonObject {
                        put("role", if (role == "assistant") "assistant" else "user")
                        put("content", text)
                    })
                }
            })
        }
        val req = Request.Builder()
            .url("$base/chat/completions")
            .addHeader("Authorization", "Bearer ${config.apiKey}")
            .post(payload.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Provider HTTP ${resp.code}: ${raw.take(200)}")
            val root = json.parseToJsonElement(raw).jsonObject
            val choice = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject
            return choice?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        }
    }
}
