package com.c2.companion.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.core.content.ContextCompat
import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.agent.C2AgentEventBus
import com.c2.companion.agent.LlmClient
import com.c2.companion.model.C2AssistantStatus
import com.c2.companion.model.C2AvatarState
import com.c2.companion.model.C2Defaults
import com.c2.companion.model.VoiceEngineKind
import com.c2.companion.network.C2Network
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Gemini Live bidirectional WebSocket PCM audio streaming client.
 * Improvements adapted from AURA's LiveVoice + PcmStreamPlayer + CommAudio:
 * - Awaits `setupComplete` before transmitting microphone frames.
 * - Uses `realtimeInput.audio` + `inputAudioTranscription`/`outputAudioTranscription` + `speechConfig`.
 * - Enforces `CommAudio` AEC routing + Android AcousticEchoCanceler when supported.
 * - Marshals all UI state/transcript callbacks onto Android Main Looper safely.
 * - Supports `sessionResumption` handles + bounded auto-reconnect on `goAway` or transient socket drop.
 */
class GeminiLiveClient(
    private val context: Context,
    private val onState: (C2AvatarState) -> Unit,
    private val onTranscript: (role: String, text: String) -> Unit,
    private val onCaption: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = C2Network.liveWebSocketClient

    private val running = AtomicBoolean(false)
    private val setupReady = AtomicBoolean(false)
    private val reconnectAttempts = AtomicInteger(0)
    private val sessionIdCounter = AtomicInteger(0)
    private val playbackLock = Any()

    private var webSocket: WebSocket? = null
    private var recorder: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var player: AudioTrack? = null
    private var micThread: Thread? = null

    private var activeApiKey = ""
    private var activeModel = C2Defaults.DEFAULT_LIVE_MODEL
    private var activeSystemPrompt = ""
    private var activeVoiceName = C2Defaults.DEFAULT_LIVE_VOICE
    private var resumeHandle = AtomicReference<String?>(null)

    private val outputCaptionBuffer = StringBuilder()

    fun isActive(): Boolean = running.get()

    fun start(
        apiKey: String,
        systemInstruction: String,
        model: String = C2Defaults.DEFAULT_LIVE_MODEL,
        voiceName: String = C2Defaults.DEFAULT_LIVE_VOICE,
    ) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            postError("Microphone permission required for Gemini Live.")
            return
        }
        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            postError("Add a verified Gemini API key in Settings first.")
            return
        }

        stop()
        activeApiKey = cleanKey
        activeModel = model.ifBlank { C2Defaults.DEFAULT_LIVE_MODEL }
        activeSystemPrompt = systemInstruction
        activeVoiceName = voiceName.ifBlank { C2Defaults.DEFAULT_LIVE_VOICE }
        resumeHandle.set(null)
        reconnectAttempts.set(0)
        running.set(true)
        C2AgentEventBus.updateVoiceMeta(VoiceEngineKind.GEMINI_LIVE, activeVoiceName)
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.THINKING,
            explanation = "Connecting to Gemini Live ($activeModel)...",
            isListening = false,
            isSpeaking = false,
            isBusy = true,
        )

        CommAudio.enter(context)
        openSocketConnection()
    }

    private fun openSocketConnection() {
        val currentSession = sessionIdCounter.incrementAndGet()
        setupReady.set(false)
        outputCaptionBuffer.clear()
        postState(C2AvatarState.THINKING)
        postCaption("Connecting to Gemini Live...")

        val req = Request.Builder()
            .url(LiveWireCodec.endpointUrl(activeApiKey))
            .build()

        webSocket = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    if (!running.get() || sessionIdCounter.get() != currentSession) return
                    val setupPayload = LiveWireCodec.buildSetupJson(
                        model = activeModel,
                        systemInstruction = activeSystemPrompt,
                        voiceName = activeVoiceName,
                        resumeHandle = resumeHandle.get(),
                    )
                    ws.send(setupPayload)
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    if (!running.get() || sessionIdCounter.get() != currentSession) return
                    handleServerMessage(ws, text, currentSession)
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    if (sessionIdCounter.get() != currentSession) return
                    val httpCode = response?.code ?: 0
                    val bodyStr = runCatching { response?.body?.string().orEmpty() }.getOrDefault("")
                    val detailed = if (httpCode >= 400) {
                        LlmClient.classifyHttpError(
                            statusCode = httpCode,
                            rawBody = bodyStr.ifBlank { t.message.orEmpty() },
                            retryAfterHeader = response?.header("Retry-After"),
                            requestedModel = activeModel,
                        ).userMessage
                    } else {
                        SecretPatterns.redact(t.message ?: "WebSocket connection failed")
                    }
                    val transientRetry = httpCode == 0 || httpCode >= 500 || httpCode == 429
                    val canRetry = running.get() &&
                        transientRetry &&
                        resumeHandle.get() != null &&
                        reconnectAttempts.incrementAndGet() <= MAX_RECONNECTS
                    if (canRetry) {
                        postCaption("Live connection dropped; resuming (${reconnectAttempts.get()}/$MAX_RECONNECTS)...")
                        mainHandler.postDelayed({
                            if (running.get() && sessionIdCounter.get() == currentSession) {
                                openSocketConnection()
                            }
                        }, 1000L)
                    } else if (running.get()) {
                        C2AgentEventBus.publishStatus(
                            status = C2AssistantStatus.ERROR,
                            explanation = detailed,
                            isListening = false,
                            isSpeaking = false,
                            isBusy = false,
                        )
                        postError("Gemini Live error: $detailed")
                        stop()
                    }
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    if (sessionIdCounter.get() == currentSession && running.get()) {
                        val shouldResume = (code != 1000 || reason == GO_AWAY_CLOSE_REASON) &&
                            resumeHandle.get() != null &&
                            reconnectAttempts.incrementAndGet() <= MAX_RECONNECTS
                        if (shouldResume) {
                            mainHandler.postDelayed({
                                if (running.get()) openSocketConnection()
                            }, 800L)
                        } else {
                            stop()
                        }
                    }
                }
            },
        )
    }

    private fun handleServerMessage(ws: WebSocket, rawText: String, sessionId: Int) {
        val frame = LiveWireCodec.parseServerFrame(rawText) ?: return

        frame.sessionResumptionHandle?.let { resumeHandle.set(it) }

        if (frame.setupComplete && setupReady.compareAndSet(false, true)) {
            reconnectAttempts.set(0)
            postCaption("Live Ready · Listening...")
            postState(C2AvatarState.IDLE)
            C2AgentEventBus.publishStatus(
                status = C2AssistantStatus.LISTENING,
                explanation = "Gemini Live bidirectional audio active.",
                isListening = true,
                isSpeaking = false,
                isBusy = true,
            )
            beginAudioCaptureAndPlayback(ws, sessionId)
        }

        if (frame.interrupted) {
            interruptPlayback()
            outputCaptionBuffer.clear()
            postState(C2AvatarState.IDLE)
            C2AgentEventBus.publishStatus(
                status = C2AssistantStatus.LISTENING,
                explanation = "Interrupted · Listening...",
                isListening = true,
                isSpeaking = false,
                isBusy = true,
            )
        }

        frame.inputTranscript?.takeIf { it.isNotBlank() }?.let { heard ->
            postTranscript("user", heard.trim())
        }

        frame.outputTranscript?.takeIf { it.isNotBlank() }?.let { spoken ->
            outputCaptionBuffer.append(spoken)
            postCaption(outputCaptionBuffer.toString().takeLast(220))
        }

        for (b64 in frame.audioBase64) {
            val pcm = runCatching { Base64.decode(b64, Base64.DEFAULT) }.getOrNull() ?: continue
            postState(C2AvatarState.TALKING)
            C2AgentEventBus.publishStatus(
                status = C2AssistantStatus.SPEAKING,
                explanation = "C2 is speaking in Gemini Live ($activeVoiceName)...",
                isListening = true,
                isSpeaking = true,
                isBusy = true,
            )
            C2AgentEventBus.updateAudioLevel(GeminiTtsEngine.computePcm16Rms(pcm, 0, pcm.size))
            writePlaybackPcm(pcm)
        }

        if (frame.turnComplete) {
            val completeText = outputCaptionBuffer.toString().trim()
            outputCaptionBuffer.clear()
            if (completeText.isNotEmpty()) {
                postTranscript("assistant", completeText)
            }
            if (running.get()) {
                postState(C2AvatarState.IDLE)
                C2AgentEventBus.updateAudioLevel(0f)
                C2AgentEventBus.publishStatus(
                    status = C2AssistantStatus.LISTENING,
                    explanation = "Gemini Live listening...",
                    isListening = true,
                    isSpeaking = false,
                    isBusy = true,
                )
            }
        }

        if (frame.goAwayTimeLeftMs != null && running.get() && resumeHandle.get() != null) {
            postCaption("Refreshing Live session...")
            ws.close(1000, GO_AWAY_CLOSE_REASON)
        }
    }

    @SuppressLint("MissingPermission")
    private fun beginAudioCaptureAndPlayback(ws: WebSocket, sessionId: Int) {
        if (micThread?.isAlive == true) return

        val sampleRate = 16000
        val minRecBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)

        val localRecorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minRecBuf,
            )
        }.getOrNull()

        if (localRecorder == null || localRecorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { localRecorder?.release() }
            postError("Microphone hardware busy or unavailable for Live audio.")
            stop()
            return
        }
        recorder = localRecorder

        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching {
                AcousticEchoCanceler.create(localRecorder.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        }

        ensurePlayerInitialized()

        localRecorder.startRecording()
        micThread = Thread {
            val buf = ByteArray(1600) // ~50 ms of 16 kHz mono 16-bit PCM
            try {
                while (running.get() && setupReady.get() && sessionIdCounter.get() == sessionId) {
                    val read = localRecorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                        val sent = ws.send(LiveWireCodec.buildAudioFrameJson(b64))
                        if (!sent) break
                    } else if (read < 0) {
                        break
                    }
                }
            } catch (_: Throwable) {
                // Socket / AudioRecord torn down cleanly
            }
        }.apply {
            name = "C2-LiveMic"
            start()
        }
    }

    private fun ensurePlayerInitialized() {
        synchronized(playbackLock) {
            if (player != null) return
            val minPlayBuf = AudioTrack.getMinBufferSize(
                24000,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(4800)

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(24000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(minPlayBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (track.state == AudioTrack.STATE_INITIALIZED) {
                track.play()
                player = track
            } else {
                runCatching { track.release() }
            }
        }
    }

    private fun writePlaybackPcm(pcm: ByteArray) {
        synchronized(playbackLock) {
            val track = player ?: return
            if (!running.get() || track.state != AudioTrack.STATE_INITIALIZED) return
            runCatching {
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
                track.write(pcm, 0, pcm.size)
            }
        }
    }

    fun sendUserText(text: String) {
        if (!running.get() || !setupReady.get() || text.isBlank()) return
        webSocket?.send(LiveWireCodec.buildClientTextTurnJson(text))
    }

    fun interruptPlayback() {
        synchronized(playbackLock) {
            runCatching {
                player?.pause()
                player?.flush()
            }
        }
        postState(C2AvatarState.IDLE)
    }

    fun stop() {
        running.set(false)
        setupReady.set(false)
        sessionIdCounter.incrementAndGet()

        val ws = webSocket
        webSocket = null
        runCatching { ws?.close(1000, "Stopped by user") }

        val rec = recorder
        recorder = null
        runCatching { rec?.stop() }
        runCatching { rec?.release() }

        runCatching { aec?.release() }
        aec = null

        runCatching { micThread?.join(250) }
        micThread = null

        synchronized(playbackLock) {
            val trk = player
            player = null
            runCatching { trk?.pause() }
            runCatching { trk?.flush() }
            runCatching { trk?.stop() }
            runCatching { trk?.release() }
        }

        CommAudio.leave(context)
        C2AgentEventBus.updateAudioLevel(0f)
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.READY,
            explanation = "Gemini Live session closed.",
            isListening = false,
            isSpeaking = false,
            isBusy = false,
        )
        postState(C2AvatarState.IDLE)
    }

    private fun postState(state: C2AvatarState) {
        mainHandler.post { onState(state) }
    }

    private fun postTranscript(role: String, text: String) {
        mainHandler.post { onTranscript(role, text) }
    }

    private fun postCaption(text: String) {
        mainHandler.post { onCaption(text) }
    }

    private fun postError(message: String) {
        mainHandler.post { onError(message) }
    }

    companion object {
        private const val MAX_RECONNECTS = 3
        private const val GO_AWAY_CLOSE_REASON = "goAway refresh"
    }
}
