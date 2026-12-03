package com.c2.companion.voice

import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.logging.C2Logger
import com.c2.companion.network.C2Network
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/**
 * Riko Gemini Live WebSocket client (`yue-companion` architecture).
 * Handles both text and binary (`ByteString`) server frames natively over OkHttp WebSockets.
 */
class RikoGeminiLiveClient(
    private val listener: Listener,
) {
    interface Listener {
        fun onConnected()
        fun onAudioReceived(pcmBytes: ByteArray, sampleRateHz: Int)
        fun onInputTranscript(text: String)
        fun onOutputTranscript(text: String)
        fun onInterrupted()
        fun onTurnComplete()
        fun onError(message: String)
        fun onClosed(reason: String)
    }

    private val client = C2Network.liveWebSocketClient

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var isSetupDone = false

    val isReady: Boolean
        get() = webSocket != null && isSetupDone

    fun connect(apiKey: String, model: String, voice: String, systemPrompt: String) {
        disconnect()
        isSetupDone = false

        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            listener.onError("Primary Gemini API key is missing.")
            return
        }

        C2Logger.i(TAG, "Connecting Riko Live WebSocket (model=$model, voice=$voice)")
        val request = Request.Builder()
            .url(RikoGeminiLiveProtocol.buildEndpointUrl(cleanKey))
            .build()

        webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    val setupPayload = RikoGeminiLiveProtocol.buildSetupJson(model, voice, systemPrompt)
                    C2Logger.i(TAG, "WebSocket opened; sending setup (${model.removePrefix("models/")})")
                    webSocket.send(setupPayload)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleJsonMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    handleJsonMessage(bytes.utf8())
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    isSetupDone = false
                    val codeInfo = response?.code?.let { " (HTTP $it)" } ?: ""
                    val safe = SecretPatterns.redact("${t.message ?: "Connection failed"}$codeInfo")
                    C2Logger.e(TAG, "WebSocket failure: $safe")
                    listener.onError(safe)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    isSetupDone = false
                    val safeReason = SecretPatterns.redact(reason.ifBlank { "Closed ($code)" })
                    C2Logger.i(TAG, "WebSocket closed: $safeReason")
                    listener.onClosed(safeReason)
                }
            },
        )
    }

    private fun handleJsonMessage(rawJson: String) {
        try {
            val events = RikoGeminiLiveProtocol.parseServerMessage(rawJson)
            for (event in events) {
                when (event) {
                    is RikoLiveServerEvent.SetupComplete -> {
                        isSetupDone = true
                        C2Logger.i(TAG, "SetupComplete received -> Live stream ready.")
                        listener.onConnected()
                    }
                    is RikoLiveServerEvent.AudioChunk -> {
                        C2Logger.markWakeStartFirstAudio("RikoLive")
                        listener.onAudioReceived(event.pcmBytes, event.sampleRateHz)
                    }
                    is RikoLiveServerEvent.InputTranscript -> listener.onInputTranscript(event.text)
                    is RikoLiveServerEvent.OutputTranscript -> listener.onOutputTranscript(event.text)
                    is RikoLiveServerEvent.ModelText -> listener.onOutputTranscript(event.text)
                    is RikoLiveServerEvent.Interrupted -> listener.onInterrupted()
                    is RikoLiveServerEvent.TurnComplete -> listener.onTurnComplete()
                    is RikoLiveServerEvent.ErrorEvent -> {
                        isSetupDone = false
                        val safe = SecretPatterns.redact("API (${event.code}): ${event.message}")
                        C2Logger.e(TAG, safe)
                        listener.onError(safe)
                    }
                }
            }
        } catch (e: Exception) {
            val safe = SecretPatterns.redact("Parse error: ${e.message}")
            C2Logger.w(TAG, safe)
            listener.onError(safe)
        }
    }

    fun sendAudioChunk(pcm16kBytes: ByteArray, length: Int) {
        if (!isReady || length <= 0) return
        webSocket?.send(RikoGeminiLiveProtocol.buildAudioChunkJson(pcm16kBytes, length))
    }

    fun sendAudioStreamEnd() {
        if (!isReady) return
        webSocket?.send(RikoGeminiLiveProtocol.buildAudioStreamEndJson())
    }

    fun sendTextMessage(text: String) {
        if (!isReady || text.isBlank()) return
        webSocket?.send(RikoGeminiLiveProtocol.buildTextTurnJson(text.trim()))
    }

    fun disconnect() {
        isSetupDone = false
        webSocket?.close(1000, "Client closed")
        webSocket = null
    }

    companion object {
        private const val TAG = "RikoGeminiLive"
    }
}
