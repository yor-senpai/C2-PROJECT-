package com.c2.companion.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class GeminiLiveClient(
    private val scope: CoroutineScope,
    private val onCaption: (role: String, text: String) -> Unit,
    private val onState: (listening: Boolean, speaking: Boolean) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).build()
    private var ws: WebSocket? = null
    private var recorder: AudioRecord? = null
    private var player: AudioTrack? = null
    private var streamJob: Job? = null

    @Volatile var isRunning: Boolean = false
        private set

    fun start(
        apiKey: String,
        model: String = "models/gemini-2.0-flash-live-001",
        systemPrompt: String,
    ) {
        if (apiKey.isBlank()) {
            onError("Gemini API key is required for Live mode.")
            return
        }
        stop()
        isRunning = true
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", model)
                        .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")))
                        .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt)))),
                )
                webSocket.send(setup.toString())
                beginAudioLoop()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (isRunning) {
                    onError("Live connection error: ${t.message ?: "disconnected"}")
                    stop()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                stop()
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun beginAudioLoop() {
        val inBuf = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, inBuf)
        recorder = rec

        val outBuf = AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(4096)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(24_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(outBuf)
            .build()
        player = track
        track.play()
        rec.startRecording()
        onState(true, false)

        streamJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(3200)
            while (isActive && isRunning) {
                val n = rec.read(buf, 0, buf.size)
                if (n > 0) {
                    val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                    val chunk = JSONObject().put("mimeType", "audio/pcm;rate=16000").put("data", b64)
                    val frame = JSONObject().put("realtimeInput", JSONObject().put("mediaChunks", JSONArray().put(chunk)))
                    ws?.send(frame.toString())
                }
            }
        }
    }

    private fun handleMessage(raw: String) {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val sc = root.optJSONObject("serverContent") ?: return
        val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
        if (parts != null) {
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val txt = part.optString("text", "")
                if (txt.isNotEmpty()) onCaption("assistant", txt)
                val b64 = part.optJSONObject("inlineData")?.optString("data", "").orEmpty()
                if (b64.isNotEmpty()) {
                    onState(true, true)
                    val pcm = Base64.decode(b64, Base64.DEFAULT)
                    player?.write(pcm, 0, pcm.size)
                }
            }
        }
        if (sc.optBoolean("turnComplete", false)) {
            onState(true, false)
        }
    }

    fun interruptPlayback() {
        runCatching {
            player?.pause()
            player?.flush()
            player?.play()
        }
        onState(isRunning, false)
    }

    fun stop() {
        isRunning = false
        streamJob?.cancel()
        streamJob = null
        runCatching { ws?.close(1000, "Closed") }
        ws = null
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        onState(false, false)
    }
}
