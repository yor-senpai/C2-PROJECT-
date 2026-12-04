package com.c2.companion.voice

import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.logging.C2Logger
import com.c2.companion.network.C2Network
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Riko Gemini Live WebSocket client (`yue-companion` architecture).
 *
 * Stability hardening:
 * - Monotonic connection generation prevents stale `onClosed`/`onFailure` callbacks from a
 *   replaced socket from tearing down a newly reconnected session or stopping recording.
 * - Explicit setup-handshake timeout guarantees `CONNECTING` never hangs indefinitely.
 * - Clean scheduler/socket shutdown on `disconnect()`.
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
    private val generationCounter = AtomicLong(0L)
    private val timeoutExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "riko-live-timeout").apply { isDaemon = true }
    }
    private val released = AtomicBoolean(false)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var setupTimeoutTask: ScheduledFuture<*>? = null

    @Volatile
    private var isSetupDone = false

    val isReady: Boolean
        get() = webSocket != null && isSetupDone

    fun connect(apiKey: String, model: String, voice: String, systemPrompt: String) {
        if (released.get()) return
        val myGen = generationCounter.incrementAndGet()
        closeCurrentSocketQuietly()
        isSetupDone = false

        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            listener.onError("Primary Gemini API key is missing.")
            return
        }

        C2Logger.i(TAG, "Connecting Riko Live WebSocket (gen=$myGen, model=$model, voice=$voice)")
        val request = Request.Builder()
            .url(RikoGeminiLiveProtocol.buildEndpointUrl(cleanKey))
            .build()

        scheduleSetupTimeout(myGen)

        val socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (myGen != generationCounter.get() || this@RikoGeminiLiveClient.webSocket !== webSocket) {
                        runCatching { webSocket.close(1000, "Superseded") }
                        return
                    }
                    val setupPayload = RikoGeminiLiveProtocol.buildSetupJson(model, voice, systemPrompt)
                    C2Logger.i(TAG, "WebSocket opened; sending setup (${model.removePrefix("models/")})")
                    webSocket.send(setupPayload)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (myGen != generationCounter.get()) return
                    handleJsonMessage(text, myGen)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (myGen != generationCounter.get()) return
                    handleJsonMessage(bytes.utf8(), myGen)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (myGen != generationCounter.get()) return
                    cancelSetupTimeout()
                    isSetupDone = false
                    this@RikoGeminiLiveClient.webSocket = null
                    val codeInfo = response?.code?.let { " (HTTP $it)" } ?: ""
                    val safe = SecretPatterns.redact("${t.message ?: "Connection failed"}$codeInfo")
                    C2Logger.e(TAG, "WebSocket failure (gen=$myGen): $safe")
                    listener.onError(safe)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (myGen != generationCounter.get()) return
                    cancelSetupTimeout()
                    isSetupDone = false
                    this@RikoGeminiLiveClient.webSocket = null
                    val safeReason = SecretPatterns.redact(reason.ifBlank { "Closed ($code)" })
                    C2Logger.i(TAG, "WebSocket closed (gen=$myGen): $safeReason")
                    listener.onClosed(safeReason)
                }
            },
        )
        if (myGen == generationCounter.get()) {
            webSocket = socket
        } else {
            runCatching { socket.close(1000, "Cancelled before assignment") }
        }
    }

    private fun scheduleSetupTimeout(myGen: Long) {
        cancelSetupTimeout()
        setupTimeoutTask = runCatching {
            timeoutExecutor.schedule(
                {
                    if (myGen == generationCounter.get() && !isSetupDone) {
                        C2Logger.w(TAG, "Gemini Live setup handshake timed out (${SETUP_TIMEOUT_SECONDS}s, gen=$myGen)")
                        generationCounter.incrementAndGet()
                        closeCurrentSocketQuietly()
                        isSetupDone = false
                        listener.onError("Gemini Live connection timed out (${SETUP_TIMEOUT_SECONDS}s). Tap Reconnect to retry.")
                    }
                },
                SETUP_TIMEOUT_SECONDS,
                TimeUnit.SECONDS,
            )
        }.getOrNull()
    }

    private fun cancelSetupTimeout() {
        setupTimeoutTask?.cancel(false)
        setupTimeoutTask = null
    }

    private fun handleJsonMessage(rawJson: String, myGen: Long) {
        if (myGen != generationCounter.get()) return
        try {
            val events = RikoGeminiLiveProtocol.parseServerMessage(rawJson)
            for (event in events) {
                if (myGen != generationCounter.get()) return
                when (event) {
                    is RikoLiveServerEvent.SetupComplete -> {
                        cancelSetupTimeout()
                        isSetupDone = true
                        C2Logger.i(TAG, "SetupComplete received -> Live stream ready (gen=$myGen).")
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
                        cancelSetupTimeout()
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

    private fun closeCurrentSocketQuietly() {
        cancelSetupTimeout()
        val old = webSocket
        webSocket = null
        isSetupDone = false
        if (old != null) {
            runCatching { old.close(1000, "Client closed") }
        }
    }

    fun disconnect() {
        generationCounter.incrementAndGet()
        closeCurrentSocketQuietly()
    }

    fun release() {
        released.set(true)
        disconnect()
        runCatching { timeoutExecutor.shutdownNow() }
    }

    companion object {
        private const val TAG = "RikoGeminiLive"
        const val SETUP_TIMEOUT_SECONDS = 15L
    }
}
