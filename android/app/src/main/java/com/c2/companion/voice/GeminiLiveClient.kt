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
import androidx.core.content.ContextCompat
import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.agent.C2AgentEventBus
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.agent.LlmClient
import com.c2.companion.logging.C2Logger
import com.c2.companion.model.C2AssistantStatus
import com.c2.companion.model.C2AvatarState
import com.c2.companion.model.C2Defaults
import com.c2.companion.model.GeminiLiveState
import com.c2.companion.model.MicOwnershipState
import com.c2.companion.model.VoiceEngineKind
import com.c2.companion.network.C2Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.Base64
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Genuine Bidirectional Audio-to-Audio Gemini Live Client (`BidiGenerateContent` WebSocket).
 *
 * Pipeline B architecture (isolated from Mode A Text Chat + Gemini TTS):
 * - Authenticates via official WebSocket URL `?key=` query parameter.
 * - Acquires exclusive Microphone & Playback ownership via [C2AudioCoordinator], stopping
 *   Wake Word & any active TTS playback cleanly before opening hardware [AudioRecord].
 * - Keeps UI state strictly honest: `GeminiLiveState.CONNECTED` is entered ONLY after receiving
 *   `setupComplete` from Google and starting hardware PCM capture; any error frame or unexpected
 *   socket closure transitions immediately to `GeminiLiveState.ERROR` with an exact diagnostic.
 * - Streams 16 kHz mono PCM16 input (`realtimeInput.audio`) while playing 24 kHz mono PCM16
 *   output on a dedicated bounded [ArrayBlockingQueue] consumer thread (`C2-LiveSpk`), so
 *   OkHttp WebSocket reads never block and `interrupted` / user barge-in flushes in <5ms.
 */
class GeminiLiveClient(
    private val context: Context,
    private val llmClient: LlmClient = LlmClient(),
    private val onState: (C2AvatarState) -> Unit,
    private val onTranscript: (role: String, text: String) -> Unit,
    private val onCaption: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val client = C2Network.liveWebSocketClient
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val running = AtomicBoolean(false)
    private val setupReady = AtomicBoolean(false)
    private val reconnectAttempts = AtomicInteger(0)
    private val sessionIdCounter = AtomicInteger(0)
    private val playbackLock = Any()
    private val playbackQueue = ArrayBlockingQueue<ByteArray>(64)

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var recorder: AudioRecord? = null

    @Volatile
    private var aec: AcousticEchoCanceler? = null

    @Volatile
    private var player: AudioTrack? = null

    @Volatile
    private var micThread: Thread? = null

    @Volatile
    private var speakerThread: Thread? = null

    private var activeApiKey = ""
    private var candidateModels: List<String> = listOf(C2Defaults.DEFAULT_LIVE_MODEL)
    private var modelAttemptIdx = 0
    private var activeModel = C2Defaults.DEFAULT_LIVE_MODEL
    private var activeSystemPrompt = ""
    private var activeVoiceName = C2Defaults.DEFAULT_LIVE_VOICE
    private var resumeHandle = AtomicReference<String?>(null)
    private var useMinimalSetup = false
    private var activeSourceLabel = "VOICE_COMMUNICATION"

    @Volatile
    private var setupTimeoutRunnable: Runnable? = null

    @Volatile
    private var currentPlayerSampleRate = 24000

    private val firstCaptureLogged = AtomicBoolean(false)
    private val firstSendLogged = AtomicBoolean(false)
    private val firstOutputAudioLogged = AtomicBoolean(false)
    private val playbackStartedLogged = AtomicBoolean(false)

    private val outputCaptionBuffer = StringBuilder()

    private val coordinatorStopper: () -> Unit = {
        if (running.get()) {
            stop(reason = "Yielded to higher-priority audio/focus change")
        }
    }

    fun isActive(): Boolean = running.get()

    fun isConnected(): Boolean = running.get() && setupReady.get()

    fun start(
        apiKey: String,
        systemInstruction: String,
        model: String = C2Defaults.DEFAULT_LIVE_MODEL,
        voiceName: String = C2Defaults.DEFAULT_LIVE_VOICE,
    ) {
        val primaryNormalized = normalizeLiveModelName(model.ifBlank { C2Defaults.DEFAULT_LIVE_MODEL })
        LiveDiagnosticTracker.beginSession(primaryNormalized)

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.PERMISSION_REQUIRED)
            LiveDiagnosticTracker.markConnectionFailed("Microphone permission required for Gemini Live.", isMicError = true)
            C2RuntimeStateManager.updateGeminiLive(
                state = GeminiLiveState.ERROR,
                detail = "Microphone permission required for Gemini Live.",
            )
            postError("Microphone permission required for Gemini Live.")
            return
        }
        LiveDiagnosticTracker.markPermissionGranted()

        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            LiveDiagnosticTracker.markConnectionFailed("No Primary Gemini API key configured.")
            C2RuntimeStateManager.updateGeminiLive(
                state = GeminiLiveState.ERROR,
                detail = "Add a verified Primary Gemini API key in Settings first.",
            )
            postError("Add a verified Gemini API key in Settings first.")
            return
        }

        stop()

        C2AudioCoordinator.registerLiveStopper(coordinatorStopper)
        if (!C2AudioCoordinator.acquireMic(MicOwner.GEMINI_LIVE, context)) {
            LiveDiagnosticTracker.markConnectionFailed("Could not acquire microphone ownership.", isMicError = true)
            C2RuntimeStateManager.updateGeminiLive(
                state = GeminiLiveState.ERROR,
                detail = "Could not acquire microphone ownership for Gemini Live.",
            )
            postError("Microphone is currently locked by another audio session.")
            return
        }
        C2AudioCoordinator.acquirePlayback(PlaybackOwner.GEMINI_LIVE, context)

        activeApiKey = cleanKey
        activeModel = primaryNormalized
        candidateModels = buildList {
            add(primaryNormalized)
            C2Defaults.LIVE_MODEL_CANDIDATES.forEach { cand ->
                val norm = normalizeLiveModelName(cand)
                if (norm !in this) add(norm)
            }
        }
        modelAttemptIdx = 0
        useMinimalSetup = false
        currentPlayerSampleRate = 24000
        firstCaptureLogged.set(false)
        firstSendLogged.set(false)
        firstOutputAudioLogged.set(false)
        playbackStartedLogged.set(false)
        activeSystemPrompt = systemInstruction
        activeVoiceName = voiceName.ifBlank { C2Defaults.DEFAULT_LIVE_VOICE }
        resumeHandle.set(null)
        reconnectAttempts.set(0)
        running.set(true)

        C2AgentEventBus.updateVoiceMeta(VoiceEngineKind.GEMINI_LIVE, activeVoiceName)
        C2RuntimeStateManager.updateGeminiLive(
            state = GeminiLiveState.CONNECTING,
            model = activeModel,
            detail = "Connecting to ${activeModel.removePrefix("models/")}...",
        )
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.THINKING,
            explanation = "Connecting to Gemini Live (${activeModel.removePrefix("models/")})...",
            isListening = false,
            isSpeaking = false,
            isBusy = true,
        )

        CommAudio.enter(context)

        val captureSession = sessionIdCounter.incrementAndGet()
        scope.launch {
            val cached = llmClient.peekCachedBidiModels(cleanKey)
                .map { normalizeLiveModelName(it) }
            val verifiedBidi = if (cached.isNotEmpty()) {
                cached
            } else {
                withTimeoutOrNull(2500L) {
                    runCatching { llmClient.findVerifiedBidiModels(cleanKey) }.getOrDefault(emptyList())
                }.orEmpty().map { normalizeLiveModelName(it) }
            }
            if (verifiedBidi.isNotEmpty() && running.get() && sessionIdCounter.get() == captureSession) {
                candidateModels = buildList {
                    if (primaryNormalized in verifiedBidi) {
                        add(primaryNormalized)
                    }
                    verifiedBidi.forEach { if (it !in this) add(it) }
                    if (primaryNormalized !in this) add(0, primaryNormalized)
                }
                activeModel = candidateModels.first()
                modelAttemptIdx = 0
            }
            mainHandler.post {
                if (running.get() && sessionIdCounter.get() == captureSession) {
                    openSocketConnection(captureSession)
                }
            }
        }
    }

    private fun cancelSetupTimeout() {
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        setupTimeoutRunnable = null
    }

    private fun scheduleSetupTimeout(currentSession: Int) {
        cancelSetupTimeout()
        val runnable = Runnable {
            if (!running.get() || setupReady.get() || sessionIdCounter.get() != currentSession) return@Runnable
            val msg = "Timed out (${SETUP_TIMEOUT_MS / 1000}s) waiting for Gemini Live setupComplete (${activeModel.removePrefix("models/")})."
            LiveDiagnosticTracker.recordWarning("[Live] Connection Failed", msg)
            runCatching { webSocket?.cancel() }
            webSocket = null
            if (!useMinimalSetup) {
                useMinimalSetup = true
                openSocketConnection(currentSession)
            } else if (!tryNextLiveModelCandidate(currentSession)) {
                failLiveSession(msg)
            }
        }
        setupTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, SETUP_TIMEOUT_MS)
    }

    private fun openSocketConnection(currentSession: Int) {
        cancelSetupTimeout()
        runCatching { webSocket?.close(1000, "Replacing Live socket") }
        webSocket = null
        setupReady.set(false)
        outputCaptionBuffer.clear()
        postState(C2AvatarState.THINKING)
        postCaption("Connecting to ${activeModel.removePrefix("models/")}...")
        LiveDiagnosticTracker.markWebSocketConnecting(activeModel)
        C2RuntimeStateManager.updateGeminiLive(
            state = if (reconnectAttempts.get() > 0) GeminiLiveState.RECONNECTING else GeminiLiveState.CONNECTING,
            model = activeModel,
            detail = "Opening Live WebSocket (${activeModel.removePrefix("models/")})...",
        )

        val req = Request.Builder()
            .url(LiveWireCodec.endpointUrl(activeApiKey))
            .build()

        webSocket = client.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    if (!running.get() || sessionIdCounter.get() != currentSession) return
                    LiveDiagnosticTracker.markWebSocketConnected(response.protocol.toString())
                    val setupPayload = LiveWireCodec.buildSetupJson(
                        model = activeModel,
                        systemInstruction = activeSystemPrompt,
                        voiceName = activeVoiceName,
                        resumeHandle = resumeHandle.get(),
                        minimalSetup = useMinimalSetup,
                    )
                    val sent = ws.send(setupPayload)
                    LiveDiagnosticTracker.markSetupSent(activeModel, useMinimalSetup)
                    if (sent) {
                        scheduleSetupTimeout(currentSession)
                    } else {
                        failLiveSession("Failed to send Gemini Live setup frame over WebSocket.")
                    }
                }

                override fun onMessage(ws: WebSocket, text: String) {
                    if (!running.get() || sessionIdCounter.get() != currentSession) return
                    handleServerMessage(ws, text, currentSession, frameEncoding = "text")
                }

                override fun onMessage(ws: WebSocket, bytes: ByteString) {
                    if (!running.get() || sessionIdCounter.get() != currentSession) return
                    val utf8 = bytes.utf8()
                    handleServerMessage(ws, utf8, currentSession, frameEncoding = "binary")
                }

                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    cancelSetupTimeout()
                    if (sessionIdCounter.get() != currentSession || !running.get()) return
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
                    LiveDiagnosticTracker.markConnectionFailed(detailed, code = if (httpCode > 0) httpCode else null)

                    val isModelError = !setupReady.get() && (
                        httpCode == 404 ||
                            detailed.contains("not found", ignoreCase = true) ||
                            detailed.contains("not supported", ignoreCase = true)
                        )

                    if (isModelError && tryNextLiveModelCandidate(currentSession)) {
                        return
                    }

                    val transientRetry = httpCode == 0 || httpCode >= 500 || httpCode == 429
                    val canRetry = running.get() &&
                        transientRetry &&
                        resumeHandle.get() != null &&
                        reconnectAttempts.incrementAndGet() <= MAX_RECONNECTS

                    if (canRetry) {
                        C2RuntimeStateManager.updateGeminiLive(
                            state = GeminiLiveState.RECONNECTING,
                            model = activeModel,
                            detail = "Reconnecting (${reconnectAttempts.get()}/$MAX_RECONNECTS)...",
                        )
                        postCaption("Live connection dropped; resuming (${reconnectAttempts.get()}/$MAX_RECONNECTS)...")
                        mainHandler.postDelayed({
                            if (running.get() && sessionIdCounter.get() == currentSession) {
                                openSocketConnection(currentSession)
                            }
                        }, 1000L)
                    } else {
                        failLiveSession("Gemini Live error: $detailed")
                    }
                }

                override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                    cancelSetupTimeout()
                    if (sessionIdCounter.get() != currentSession || !running.get()) return

                    val cleanServerReason = SecretPatterns.redact(reason.trim())
                    if (!setupReady.get()) {
                        LiveDiagnosticTracker.recordWarning(
                            "[Live] Connection Failed",
                            "WebSocket closed before setupComplete (code=$code reason='$cleanServerReason')",
                        )
                    }

                    val isSchemaError = !setupReady.get() && !useMinimalSetup && (
                        code == 1007 ||
                            cleanServerReason.contains("invalid", ignoreCase = true) ||
                            cleanServerReason.contains("unknown name", ignoreCase = true)
                        )
                    if (isSchemaError) {
                        useMinimalSetup = true
                        mainHandler.post {
                            if (running.get() && sessionIdCounter.get() == currentSession) {
                                openSocketConnection(currentSession)
                            }
                        }
                        return
                    }

                    val isModelError = !setupReady.get() && (
                        code == 1008 ||
                            code == 1007 ||
                            cleanServerReason.contains("not found", ignoreCase = true) ||
                            cleanServerReason.contains("not supported", ignoreCase = true)
                        )
                    if (isModelError && tryNextLiveModelCandidate(currentSession)) {
                        return
                    }

                    val shouldResume = (code != 1000 || reason == GO_AWAY_CLOSE_REASON) &&
                        resumeHandle.get() != null &&
                        reconnectAttempts.incrementAndGet() <= MAX_RECONNECTS
                    if (shouldResume) {
                        C2RuntimeStateManager.updateGeminiLive(
                            state = GeminiLiveState.RECONNECTING,
                            model = activeModel,
                            detail = "Refreshing Live session...",
                        )
                        mainHandler.postDelayed({
                            if (running.get() && sessionIdCounter.get() == currentSession) {
                                openSocketConnection(currentSession)
                            }
                        }, 800L)
                    } else if (!setupReady.get() || (code != 1000 && code != 1001)) {
                        val explain = if (cleanServerReason.isNotBlank()) {
                            "Gemini Live closed ($code): $cleanServerReason"
                        } else {
                            "Gemini Live closed unexpectedly (code $code)."
                        }
                        failLiveSession(explain, closeCode = code)
                    } else {
                        stop("Session ended by server.")
                    }
                }
            },
        )
    }

    private fun tryNextLiveModelCandidate(currentSession: Int): Boolean {
        if (modelAttemptIdx + 1 >= candidateModels.size) return false
        modelAttemptIdx++
        activeModel = candidateModels[modelAttemptIdx]
        useMinimalSetup = false
        resumeHandle.set(null)
        postCaption("Trying supported Live model: ${activeModel.removePrefix("models/")}...")
        C2RuntimeStateManager.updateGeminiLive(
            state = GeminiLiveState.CONNECTING,
            model = activeModel,
            detail = "Switching to ${activeModel.removePrefix("models/")}...",
        )
        mainHandler.post {
            if (running.get() && sessionIdCounter.get() == currentSession) {
                openSocketConnection(currentSession)
            }
        }
        return true
    }

    private fun handleServerMessage(ws: WebSocket, rawText: String, sessionId: Int, frameEncoding: String) {
        val frame = LiveWireCodec.parseServerFrame(rawText)
        if (frame == null) {
            LiveDiagnosticTracker.recordWarning("[Gemini] Server Response Received", "Unparsed $frameEncoding frame (${rawText.length} chars)")
            return
        }

        if (frame.errorMessage != null) {
            cancelSetupTimeout()
            val safeErr = SecretPatterns.redact(frame.errorMessage)
            LiveDiagnosticTracker.markConnectionFailed(safeErr, code = frame.errorCode)

            val isSchemaErr = !setupReady.get() && !useMinimalSetup && (
                frame.errorCode == 400 ||
                    frame.errorStatus == "INVALID_ARGUMENT" ||
                    frame.errorMessage.contains("unknown name", ignoreCase = true)
                )
            if (isSchemaErr) {
                useMinimalSetup = true
                openSocketConnection(sessionId)
                return
            }

            val isModelError = !setupReady.get() && (
                frame.errorCode == 404 ||
                    frame.errorStatus == "NOT_FOUND" ||
                    frame.errorMessage.contains("not found", ignoreCase = true) ||
                    frame.errorMessage.contains("not supported", ignoreCase = true)
                )
            if (isModelError && tryNextLiveModelCandidate(sessionId)) {
                return
            }
            failLiveSession("Gemini Live error (${frame.errorCode ?: frame.errorStatus ?: "API"}): $safeErr", closeCode = frame.errorCode)
            return
        }

        frame.sessionResumptionHandle?.let { resumeHandle.set(it) }

        if (frame.setupComplete && setupReady.compareAndSet(false, true)) {
            cancelSetupTimeout()
            reconnectAttempts.set(0)
            LiveDiagnosticTracker.markSetupComplete(activeModel, frameEncoding)
            C2Logger.i(TAG, "Gemini Live handshake complete ($activeModel via $frameEncoding frame).")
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
            val clean = heard.trim()
            LiveDiagnosticTracker.recordInputTranscription(clean.length)
            postTranscript("user", clean)
        }

        val hasResponseContent = frame.hasServerContent ||
            frame.outputTranscript != null ||
            frame.textParts.isNotEmpty() ||
            frame.audioBase64.isNotEmpty() ||
            frame.toolCalls.isNotEmpty()
        if (hasResponseContent) {
            LiveDiagnosticTracker.recordServerResponse(
                "audio=${frame.audioBase64.size} text=${frame.textParts.size} turnComplete=${frame.turnComplete}",
            )
        }

        val spokenText = frame.outputTranscript?.takeIf { it.isNotBlank() }
            ?: frame.textParts.joinToString(" ").takeIf { it.isNotBlank() }
        if (!spokenText.isNullOrBlank()) {
            outputCaptionBuffer.append(spokenText)
            postCaption(outputCaptionBuffer.toString().takeLast(220))
        }

        if (frame.toolCalls.isNotEmpty()) {
            for (tc in frame.toolCalls) {
                ws.send(
                    LiveWireCodec.buildToolResponseJson(
                        callId = tc.id,
                        name = tc.name,
                        resultText = "Tool '${tc.name}' is only available in Text Chat mode. Answer conversationally in voice.",
                    ),
                )
            }
        }

        if (frame.audioBase64.isNotEmpty()) {
            if (frame.audioSampleRateHz != currentPlayerSampleRate) {
                reconfigurePlayerSampleRate(frame.audioSampleRateHz)
            }
            C2RuntimeStateManager.updateGeminiTts(
                com.c2.companion.model.GeminiTtsState.SPEAKING,
                "Streaming Live Audio ($activeVoiceName)...",
            )
            postState(C2AvatarState.TALKING)
            C2AgentEventBus.publishStatus(
                status = C2AssistantStatus.SPEAKING,
                explanation = "C2 is speaking in Gemini Live ($activeVoiceName)...",
                isListening = true,
                isSpeaking = true,
                isBusy = true,
            )
            for (b64 in frame.audioBase64) {
                val pcm = runCatching { Base64.getMimeDecoder().decode(b64.trim()) }.getOrNull() ?: continue
                if (pcm.isEmpty()) continue
                LiveDiagnosticTracker.recordOutputAudioChunk(
                    bytesLen = pcm.size,
                    sampleRateHz = frame.audioSampleRateHz,
                    isFirstChunk = firstOutputAudioLogged.compareAndSet(false, true),
                )
                enqueuePlaybackPcm(pcm)
            }
        }

        if (frame.turnComplete) {
            val completeText = outputCaptionBuffer.toString().trim()
            outputCaptionBuffer.clear()
            if (completeText.isNotEmpty()) {
                postTranscript("assistant", completeText)
            }
            LiveDiagnosticTracker.markPlaybackIdle()
            if (running.get() && setupReady.get()) {
                postState(C2AvatarState.IDLE)
                C2RuntimeStateManager.updateGeminiTts(com.c2.companion.model.GeminiTtsState.READY, "Ready")
                C2AgentEventBus.updateAudioLevel(0f)
                C2AgentEventBus.publishStatus(
                    status = C2AssistantStatus.LISTENING,
                    explanation = "Gemini Live listening (${activeModel.removePrefix("models/")})...",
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

        val localRecorder = createBestRecorder(sampleRate, minRecBuf)
        if (localRecorder == null) {
            LiveDiagnosticTracker.markConnectionFailed("Microphone hardware busy or unavailable.", isMicError = true)
            failLiveSession("Microphone hardware busy or unavailable for Gemini Live audio.", isMicError = true)
            return
        }
        recorder = localRecorder

        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching {
                AcousticEchoCanceler.create(localRecorder.audioSessionId)?.apply { enabled = true }
            }.getOrNull()
        }

        startPlaybackWorker(sessionId)

        val recordingStarted = runCatching {
            localRecorder.startRecording()
            localRecorder.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)

        if (!recordingStarted) {
            LiveDiagnosticTracker.markConnectionFailed("Android blocked microphone recording.", isMicError = true)
            failLiveSession("Android blocked microphone recording for Gemini Live.", isMicError = true)
            return
        }

        LiveDiagnosticTracker.markAudioCaptureStarted(sampleRate, activeSourceLabel, aec != null)

        // Only NOW (handshake complete + hardware mic recording confirmed) mark Live as CONNECTED!
        C2RuntimeStateManager.updateGeminiLive(
            state = GeminiLiveState.CONNECTED,
            model = activeModel,
            detail = "Connected · ${activeModel.removePrefix("models/")} ($activeVoiceName)",
        )
        postCaption("Gemini Live Connected · Speak naturally...")
        postState(C2AvatarState.IDLE)
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.LISTENING,
            explanation = "Gemini Live bidirectional audio active.",
            isListening = true,
            isSpeaking = false,
            isBusy = true,
        )

        val useLegacyMedia = activeModel.contains("gemini-2.0", ignoreCase = true)
        micThread = Thread {
            val buf = ByteArray(1600) // ~50 ms of 16 kHz mono 16-bit PCM little-endian
            var lastRmsTick = 0L
            var consecutiveZeroFrames = 0
            try {
                while (running.get() && setupReady.get() && sessionIdCounter.get() == sessionId) {
                    val read = localRecorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        val rms = GeminiTtsEngine.computePcm16Rms(buf, 0, read)
                        val nonZero = LiveDiagnosticTracker.hasNonZeroPcm16(buf, read)
                        if (nonZero) {
                            consecutiveZeroFrames = 0
                        } else {
                            consecutiveZeroFrames++
                            if (consecutiveZeroFrames == 40) {
                                LiveDiagnosticTracker.recordWarning(
                                    "[Mic] Silent Frames Warning",
                                    "40 consecutive all-zero PCM frames from $activeSourceLabel",
                                )
                            }
                        }
                        LiveDiagnosticTracker.recordCapturedFrame(
                            nonZero = nonZero,
                            rmsLevel = rms,
                            isFirstCapture = firstCaptureLogged.compareAndSet(false, true),
                        )

                        val now = System.currentTimeMillis()
                        if (now - lastRmsTick >= 70L) {
                            lastRmsTick = now
                            if (playbackQueue.isEmpty()) {
                                C2AgentEventBus.updateAudioLevel(rms)
                            }
                        }
                        if (muted.get()) {
                            if (playbackQueue.isEmpty()) {
                                C2AgentEventBus.updateAudioLevel(0f)
                            }
                        } else {
                            val chunk = if (read == buf.size) buf else buf.copyOf(read)
                            val b64 = Base64.getEncoder().encodeToString(chunk)
                            val sent = ws.send(LiveWireCodec.buildAudioFrameJson(b64, useLegacyMediaChunks = useLegacyMedia))
                            if (!sent) {
                                LiveDiagnosticTracker.recordWarning("[Live] WebSocket Send Failed", "WebSocket closed while streaming mic PCM")
                                break
                            }
                            LiveDiagnosticTracker.recordSentFrame(
                                bytesLen = chunk.size,
                                isFirstSend = firstSendLogged.compareAndSet(false, true),
                            )
                        }
                    } else if (read < 0) {
                        LiveDiagnosticTracker.recordWarning("[Mic] AudioRecord Read Error", "code=$read")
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

    @SuppressLint("MissingPermission")
    private fun createBestRecorder(sampleRate: Int, bufSize: Int): AudioRecord? {
        val sources = listOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
            MediaRecorder.AudioSource.MIC to "MIC",
        )
        for ((src, label) in sources) {
            val candidate = runCatching {
                AudioRecord(
                    src,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize,
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                activeSourceLabel = label
                return candidate
            }
            runCatching { candidate?.release() }
        }
        return null
    }

    private fun startPlaybackWorker(sessionId: Int) {
        if (speakerThread?.isAlive == true) return
        ensurePlayerInitialized(currentPlayerSampleRate)
        var loggedFirstAudio = false
        speakerThread = Thread {
            try {
                while (running.get() && sessionIdCounter.get() == sessionId) {
                    val pcm = playbackQueue.poll(120L, TimeUnit.MILLISECONDS) ?: continue
                    val tr = synchronized(playbackLock) { player } ?: continue
                    if (tr.state != AudioTrack.STATE_INITIALIZED) continue
                    runCatching {
                        if (tr.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            tr.play()
                        }
                        if (!loggedFirstAudio) {
                            loggedFirstAudio = true
                            C2Logger.markWakeStartFirstAudio("GeminiLive")
                        }
                        C2AgentEventBus.updateAudioLevel(GeminiTtsEngine.computePcm16Rms(pcm, 0, pcm.size))
                        val written = tr.write(pcm, 0, pcm.size)
                        if (written > 0 && playbackStartedLogged.compareAndSet(false, true)) {
                            LiveDiagnosticTracker.markAudioPlaybackStarted(currentPlayerSampleRate)
                        }
                    }
                }
            } catch (_: InterruptedException) {
                // Clean shutdown
            }
        }.apply {
            name = "C2-LiveSpk"
            start()
        }
    }

    private fun enqueuePlaybackPcm(pcm: ByteArray) {
        if (!playbackQueue.offer(pcm)) {
            playbackQueue.poll() // drop oldest stale frame if backed up on 2 GB RAM
            playbackQueue.offer(pcm)
        }
    }

    private fun reconfigurePlayerSampleRate(sampleRateHz: Int) {
        synchronized(playbackLock) {
            if (currentPlayerSampleRate == sampleRateHz && player != null) return
            val old = player
            player = null
            runCatching { old?.pause() }
            runCatching { old?.flush() }
            runCatching { old?.stop() }
            runCatching { old?.release() }
            currentPlayerSampleRate = sampleRateHz
        }
        ensurePlayerInitialized(sampleRateHz)
    }

    private fun ensurePlayerInitialized(sampleRateHz: Int = currentPlayerSampleRate) {
        synchronized(playbackLock) {
            if (player != null) return
            val minPlayBuf = AudioTrack.getMinBufferSize(
                sampleRateHz,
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
                        .setSampleRate(sampleRateHz)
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

    private val muted = AtomicBoolean(false)

    fun isMuted(): Boolean = muted.get()

    fun setMuted(mute: Boolean) {
        val prev = muted.getAndSet(mute)
        if (prev == mute) return
        if (mute && running.get() && setupReady.get()) {
            runCatching { webSocket?.send(LiveWireCodec.buildAudioStreamEndJson()) }
        }
        LiveDiagnosticTracker.markMicMuted(mute)
        C2Logger.i(TAG, if (mute) "Gemini Live microphone muted." else "Gemini Live microphone unmuted.")
        C2AgentEventBus.publishStatus(
            status = if (mute) C2AssistantStatus.READY else C2AssistantStatus.LISTENING,
            explanation = if (mute) "Live mic muted." else "Live mic listening...",
            isListening = !mute,
        )
    }

    fun toggleMute(): Boolean {
        val next = !muted.get()
        setMuted(next)
        return next
    }

    fun sendUserText(text: String) {
        if (!running.get() || !setupReady.get() || text.isBlank()) return
        C2Logger.d(TAG, "Sending Live text turn (${text.length} chars)")
        webSocket?.send(LiveWireCodec.buildClientTextTurnJson(text))
    }

    fun interruptPlayback() {
        playbackQueue.clear()
        synchronized(playbackLock) {
            runCatching {
                player?.pause()
                player?.flush()
            }
        }
        if (running.get()) {
            C2Logger.d(TAG, "Gemini Live playback interrupted (barge-in).")
            C2RuntimeStateManager.updateGeminiTts(com.c2.companion.model.GeminiTtsState.READY, "Ready")
            C2AgentEventBus.updateAudioLevel(0f)
            postState(C2AvatarState.IDLE)
        }
    }

    private fun failLiveSession(message: String, closeCode: Int? = null, isMicError: Boolean = false) {
        val safeMsg = SecretPatterns.redact(message)
        LiveDiagnosticTracker.markConnectionFailed(safeMsg, code = closeCode, isMicError = isMicError)
        C2Logger.e(TAG, "Live session error: $safeMsg")
        stopInternal(
            finalLiveState = GeminiLiveState.ERROR,
            finalLiveDetail = safeMsg,
            assistantStatus = C2AssistantStatus.ERROR,
            assistantDetail = safeMsg,
        )
        postError(safeMsg)
    }

    fun stop(reason: String = "Gemini Live session closed.") {
        val wasActive = running.get()
        if (wasActive) {
            C2Logger.i(TAG, "Stopping Live session: $reason")
            LiveDiagnosticTracker.markDisconnected(reason)
        }
        stopInternal(
            finalLiveState = GeminiLiveState.DISCONNECTED,
            finalLiveDetail = reason,
            assistantStatus = C2AssistantStatus.READY,
            assistantDetail = "Ready to assist you.",
        )
    }

    private fun stopInternal(
        finalLiveState: GeminiLiveState,
        finalLiveDetail: String,
        assistantStatus: C2AssistantStatus,
        assistantDetail: String,
    ) {
        cancelSetupTimeout()
        val wasRunning = running.getAndSet(false)
        setupReady.set(false)
        muted.set(false)
        sessionIdCounter.incrementAndGet()
        playbackQueue.clear()

        val ws = webSocket
        webSocket = null
        runCatching {
            if (wasRunning && ws != null) {
                ws.send(LiveWireCodec.buildAudioStreamEndJson())
            }
            ws?.close(1000, "Stopped by user")
        }

        val rec = recorder
        recorder = null
        runCatching { rec?.stop() }
        runCatching { rec?.release() }

        runCatching { aec?.release() }
        aec = null

        runCatching { micThread?.join(250) }
        micThread = null

        speakerThread?.interrupt()
        runCatching { speakerThread?.join(250) }
        speakerThread = null

        synchronized(playbackLock) {
            val trk = player
            player = null
            runCatching { trk?.pause() }
            runCatching { trk?.flush() }
            runCatching { trk?.stop() }
            runCatching { trk?.release() }
        }

        CommAudio.leave(context)
        C2AudioCoordinator.unregisterLiveStopper(coordinatorStopper)
        C2AudioCoordinator.releasePlayback(PlaybackOwner.GEMINI_LIVE, context)
        C2AudioCoordinator.releaseMic(MicOwner.GEMINI_LIVE, context)

        C2RuntimeStateManager.updateGeminiLive(
            state = finalLiveState,
            model = activeModel,
            detail = finalLiveDetail,
        )
        C2RuntimeStateManager.updateGeminiTts(com.c2.companion.model.GeminiTtsState.READY, "Ready")
        C2AgentEventBus.updateAudioLevel(0f)
        C2AgentEventBus.publishStatus(
            status = assistantStatus,
            explanation = assistantDetail,
            isListening = false,
            isSpeaking = false,
            isBusy = false,
        )
        postState(if (finalLiveState == GeminiLiveState.ERROR) C2AvatarState.UPSET else C2AvatarState.IDLE)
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

    private fun postError(msg: String) {
        val safe = SecretPatterns.redact(msg)
        mainHandler.post { onError(safe) }
    }

    companion object {
        private const val TAG = "C2GeminiLive"
        private const val SETUP_TIMEOUT_MS = 12_000L
        private const val MAX_RECONNECTS = 3
        private const val GO_AWAY_CLOSE_REASON = "go_away_refresh"

        fun normalizeLiveModelName(model: String): String {
            val trimmed = model.trim().ifEmpty { C2Defaults.DEFAULT_LIVE_MODEL }
            return if (trimmed.startsWith("models/")) trimmed else "models/$trimmed"
        }
    }
}
