package com.c2.companion.voice

import com.c2.companion.model.C2Defaults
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

data class LiveToolCall(
    val id: String,
    val name: String,
    val argsJson: String = "{}",
)

data class LiveServerFrame(
    val setupComplete: Boolean = false,
    val audioBase64: List<String> = emptyList(),
    val audioSampleRateHz: Int = 24000,
    val textParts: List<String> = emptyList(),
    val inputTranscript: String? = null,
    val outputTranscript: String? = null,
    val toolCalls: List<LiveToolCall> = emptyList(),
    val hasServerContent: Boolean = false,
    val hasUsageMetadata: Boolean = false,
    val turnComplete: Boolean = false,
    val interrupted: Boolean = false,
    val sessionResumptionHandle: String? = null,
    val goAwayTimeLeftMs: Long? = null,
    val errorCode: Int? = null,
    val errorStatus: String? = null,
    val errorMessage: String? = null,
)

/**
 * Pure Kotlin Gemini Live `BidiGenerateContent` JSON protocol serializer/parser.
 * Structured from Google AI Live API WebSocket specification & AURA LiveWire.
 */
object LiveWireCodec {
    private val json = Json { ignoreUnknownKeys = true }
    private val rateRegex = Regex("""rate\s*=\s*(\d+)""", RegexOption.IGNORE_CASE)

    fun endpointUrl(apiKey: String): String {
        return "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=${apiKey.trim()}"
    }

    fun buildSetupJson(
        model: String = C2Defaults.DEFAULT_LIVE_MODEL,
        systemInstruction: String,
        voiceName: String = C2Defaults.DEFAULT_LIVE_VOICE,
        resumeHandle: String? = null,
        minimalSetup: Boolean = false,
    ): String {
        val cleanModel = if (model.startsWith("models/")) model.trim() else "models/${model.trim()}"
        val payload = buildJsonObject {
            put("setup", buildJsonObject {
                put("model", cleanModel)
                put("generationConfig", buildJsonObject {
                    put("responseModalities", buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("AUDIO"))
                    })
                    put("speechConfig", buildJsonObject {
                        put("voiceConfig", buildJsonObject {
                            put("prebuiltVoiceConfig", buildJsonObject {
                                put("voiceName", voiceName.ifBlank { C2Defaults.DEFAULT_LIVE_VOICE })
                            })
                        })
                    })
                })
                if (systemInstruction.isNotBlank()) {
                    put("systemInstruction", buildJsonObject {
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", systemInstruction) })
                        })
                    })
                }
                if (!minimalSetup) {
                    put("inputAudioTranscription", buildJsonObject {})
                    put("outputAudioTranscription", buildJsonObject {})
                    put("contextWindowCompression", buildJsonObject {
                        put("slidingWindow", buildJsonObject {})
                    })
                    put("sessionResumption", buildJsonObject {
                        if (!resumeHandle.isNullOrBlank()) {
                            put("handle", resumeHandle)
                        }
                    })
                }
            })
        }
        return payload.toString()
    }

    fun buildAudioFrameJson(base64Pcm16k: String, useLegacyMediaChunks: Boolean = false): String {
        val payload = buildJsonObject {
            put("realtimeInput", buildJsonObject {
                if (useLegacyMediaChunks) {
                    put("mediaChunks", buildJsonArray {
                        add(buildJsonObject {
                            put("mimeType", "audio/pcm;rate=16000")
                            put("data", base64Pcm16k)
                        })
                    })
                } else {
                    put("audio", buildJsonObject {
                        put("mimeType", "audio/pcm;rate=16000")
                        put("data", base64Pcm16k)
                    })
                }
            })
        }
        return payload.toString()
    }

    fun buildToolResponseJson(callId: String, name: String, resultText: String): String {
        val payload = buildJsonObject {
            put("toolResponse", buildJsonObject {
                put("functionResponses", buildJsonArray {
                    add(buildJsonObject {
                        put("id", callId)
                        put("name", name)
                        put("response", buildJsonObject {
                            put("result", resultText)
                        })
                    })
                })
            })
        }
        return payload.toString()
    }

    fun buildAudioStreamEndJson(): String {
        val payload = buildJsonObject {
            put("realtimeInput", buildJsonObject {
                put("audioStreamEnd", true)
            })
        }
        return payload.toString()
    }

    fun buildClientTextTurnJson(text: String): String {
        val payload = buildJsonObject {
            put("clientContent", buildJsonObject {
                put("turns", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", text) })
                        })
                    })
                })
                put("turnComplete", true)
            })
        }
        return payload.toString()
    }

    fun parseServerFrame(rawText: String): LiveServerFrame? {
        return runCatching {
            val root = json.parseToJsonElement(rawText).jsonObject
            val errObj = root["error"]?.jsonObject
            val errCode = errObj?.get("code")?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            val errStatus = errObj?.get("status")?.jsonPrimitive?.contentOrNull
            val errMessage = errObj?.get("message")?.jsonPrimitive?.contentOrNull

            val setupDone = root.containsKey("setupComplete")
            val goAwayMillis = root["goAway"]?.jsonObject?.get("timeLeft")?.jsonPrimitive?.contentOrNull?.let { dur ->
                parseDurationMs(dur)
            }
            val resumeHandle = root["sessionResumptionUpdate"]?.jsonObject?.let { upd ->
                val resumable = upd["resumable"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true
                if (resumable) upd["newHandle"]?.jsonPrimitive?.contentOrNull else null
            }

            val sc = root["serverContent"]?.jsonObject
            val interrupted = sc?.get("interrupted")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
            val turnComplete = sc?.get("turnComplete")?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true
            val inputTranscript = sc?.get("inputTranscription")?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
            val outputTranscript = sc?.get("outputTranscription")?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull

            val audioChunks = mutableListOf<String>()
            val textParts = mutableListOf<String>()
            var detectedSampleRate = 24000
            val parts = sc?.get("modelTurn")?.jsonObject?.get("parts")?.jsonArray ?: JsonArray(emptyList())
            for (part in parts) {
                val obj = part.jsonObject
                obj["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { txt ->
                    textParts += txt
                }
                val inlineData = obj["inlineData"]?.jsonObject
                val mimeType = inlineData?.get("mimeType")?.jsonPrimitive?.contentOrNull.orEmpty()
                val parsedRate = rateRegex.find(mimeType)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (parsedRate != null && parsedRate in 8000..48000) {
                    detectedSampleRate = parsedRate
                }
                val data = inlineData?.get("data")?.jsonPrimitive?.contentOrNull
                if (!data.isNullOrEmpty()) audioChunks += data
            }

            val parsedToolCalls = mutableListOf<LiveToolCall>()
            val fnCalls = root["toolCall"]?.jsonObject?.get("functionCalls")?.jsonArray ?: JsonArray(emptyList())
            for (call in fnCalls) {
                val callObj = call.jsonObject
                val id = callObj["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val name = callObj["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val args = callObj["args"]?.toString() ?: "{}"
                if (name.isNotBlank()) {
                    parsedToolCalls += LiveToolCall(id = id, name = name, argsJson = args)
                }
            }

            LiveServerFrame(
                setupComplete = setupDone,
                audioBase64 = audioChunks,
                audioSampleRateHz = detectedSampleRate,
                textParts = textParts,
                inputTranscript = inputTranscript,
                outputTranscript = outputTranscript,
                toolCalls = parsedToolCalls,
                hasServerContent = sc != null,
                hasUsageMetadata = root.containsKey("usageMetadata"),
                turnComplete = turnComplete,
                interrupted = interrupted,
                sessionResumptionHandle = resumeHandle,
                goAwayTimeLeftMs = goAwayMillis,
                errorCode = errCode,
                errorStatus = errStatus,
                errorMessage = errMessage,
            )
        }.getOrNull()
    }

    private fun parseDurationMs(raw: String): Long? {
        val clean = raw.trim().lowercase()
        return if (clean.endsWith("s")) {
            clean.dropLast(1).toDoubleOrNull()?.let { (it * 1000).toLong() }
        } else {
            clean.toLongOrNull()
        }
    }
}
