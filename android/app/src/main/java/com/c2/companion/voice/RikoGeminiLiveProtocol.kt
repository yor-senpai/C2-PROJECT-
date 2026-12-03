package com.c2.companion.voice

import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject

sealed class RikoLiveServerEvent {
    data object SetupComplete : RikoLiveServerEvent()
    data class AudioChunk(val pcmBytes: ByteArray, val mimeType: String, val sampleRateHz: Int) :
        RikoLiveServerEvent()

    data class InputTranscript(val text: String) : RikoLiveServerEvent()
    data class OutputTranscript(val text: String) : RikoLiveServerEvent()
    data class ModelText(val text: String) : RikoLiveServerEvent()
    data class ErrorEvent(val code: Int, val message: String) : RikoLiveServerEvent()
    data object Interrupted : RikoLiveServerEvent()
    data object TurnComplete : RikoLiveServerEvent()
}

/**
 * Riko Gemini Live BidiGenerateContent protocol codec (ported from `yue-companion`).
 */
object RikoGeminiLiveProtocol {

    private val RATE_REGEX = Regex("rate=(\\d+)")

    fun buildEndpointUrl(apiKey: String): String {
        return "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=${apiKey.trim()}"
    }

    fun buildSetupJson(model: String, voiceName: String, systemPrompt: String): String {
        val cleanModel = model.trim().ifBlank { "models/gemini-2.5-flash-native-audio-preview-12-2025" }
        val normalizedModel = if (cleanModel.startsWith("models/")) cleanModel else "models/$cleanModel"
        val prebuiltVoice = JSONObject().put("voiceName", voiceName.ifBlank { "Aoede" })
        val voiceConfig = JSONObject().put("prebuiltVoiceConfig", prebuiltVoice)
        val speechConfig = JSONObject().put("voiceConfig", voiceConfig)
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put("AUDIO"))
            .put("speechConfig", speechConfig)

        val setup = JSONObject()
            .put("model", normalizedModel)
            .put("generationConfig", generationConfig)
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())

        if (systemPrompt.isNotBlank()) {
            val parts = JSONArray().put(JSONObject().put("text", systemPrompt.trim()))
            setup.put("systemInstruction", JSONObject().put("parts", parts))
        }

        return JSONObject().put("setup", setup).toString()
    }

    fun buildAudioChunkJson(pcmBytes: ByteArray, length: Int = pcmBytes.size): String {
        val b64 = pcmBytes.toByteString(0, length).base64()
        val audio = JSONObject()
            .put("data", b64)
            .put("mimeType", "audio/pcm;rate=16000")
        val realtimeInput = JSONObject().put("audio", audio)
        return JSONObject().put("realtimeInput", realtimeInput).toString()
    }

    fun buildAudioStreamEndJson(): String {
        val realtimeInput = JSONObject().put("audioStreamEnd", true)
        return JSONObject().put("realtimeInput", realtimeInput).toString()
    }

    fun buildTextTurnJson(text: String): String {
        val part = JSONObject().put("text", text)
        val turn = JSONObject()
            .put("role", "user")
            .put("parts", JSONArray().put(part))
        val clientContent = JSONObject()
            .put("turns", JSONArray().put(turn))
            .put("turnComplete", true)
        return JSONObject().put("clientContent", clientContent).toString()
    }

    fun parsePcmSampleRate(mimeType: String): Int {
        val match = RATE_REGEX.find(mimeType) ?: return 24000
        return match.groupValues.getOrNull(1)?.toIntOrNull()?.coerceIn(8000, 48000) ?: 24000
    }

    fun parseServerMessage(rawJson: String): List<RikoLiveServerEvent> {
        val events = mutableListOf<RikoLiveServerEvent>()
        val root = JSONObject(rawJson)

        val errObj = root.optJSONObject("error")
        if (errObj != null) {
            val code = errObj.optInt("code", 400)
            val msg = errObj.optString("message", "Gemini Live API error")
            events.add(RikoLiveServerEvent.ErrorEvent(code, msg))
            return events
        }

        if (root.has("setupComplete")) {
            events.add(RikoLiveServerEvent.SetupComplete)
        }

        val serverContent = root.optJSONObject("serverContent") ?: return events

        if (serverContent.optBoolean("interrupted", false)) {
            events.add(RikoLiveServerEvent.Interrupted)
        }

        serverContent.optJSONObject("inputTranscription")?.optString("text", "")?.let { txt ->
            if (txt.isNotEmpty()) events.add(RikoLiveServerEvent.InputTranscript(txt))
        }

        serverContent.optJSONObject("outputTranscription")?.optString("text", "")?.let { txt ->
            if (txt.isNotEmpty()) events.add(RikoLiveServerEvent.OutputTranscript(txt))
        }

        val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val inlineData = part.optJSONObject("inlineData")
                if (inlineData != null) {
                    val mimeType = inlineData.optString("mimeType", "audio/pcm;rate=24000")
                    val b64 = inlineData.optString("data", "")
                    if (b64.isNotEmpty() && mimeType.startsWith("audio/")) {
                        val decoded = b64.decodeBase64()?.toByteArray()
                        if (decoded != null && decoded.isNotEmpty()) {
                            events.add(
                                RikoLiveServerEvent.AudioChunk(
                                    pcmBytes = decoded,
                                    mimeType = mimeType,
                                    sampleRateHz = parsePcmSampleRate(mimeType),
                                ),
                            )
                        }
                    }
                }
                val text = part.optString("text", "")
                if (text.isNotEmpty() && !part.optBoolean("thought", false)) {
                    events.add(RikoLiveServerEvent.ModelText(text))
                }
            }
        }

        if (serverContent.optBoolean("turnComplete", false)) {
            events.add(RikoLiveServerEvent.TurnComplete)
        }

        return events
    }
}
