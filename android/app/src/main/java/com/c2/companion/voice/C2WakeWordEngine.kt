package com.c2.companion.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.logging.C2Logger
import com.c2.companion.model.MicOwnershipState
import com.c2.companion.model.WakeWordState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * Explicit runtime state machine for Wake Word ("Hey C2" / "Wake up C2")
 * decoupled from [C2WakeWordEngine] Android AudioRecord/SpeechRecognizer APIs for unit testing.
 */
object C2WakeMicArbiter {
    private val conversationOwnsMic = AtomicBoolean(false)
    private val listeners = java.util.concurrent.CopyOnWriteArraySet<Listener>()

    interface Listener {
        fun onPauseForConversation()
        fun onConversationReleasedMic()
    }

    fun register(l: Listener) {
        listeners.add(l)
    }

    fun unregister(l: Listener) {
        listeners.remove(l)
    }

    fun isConversationUsingMic(): Boolean = conversationOwnsMic.get()

    fun setConversationUsingMic(active: Boolean) {
        val prev = conversationOwnsMic.getAndSet(active)
        if (prev == active) return
        if (active) {
            listeners.forEach { runCatching { it.onPauseForConversation() } }
        } else {
            listeners.forEach { runCatching { it.onConversationReleasedMic() } }
        }
    }
}

class WakeWordStateMachine {
    private val _state = AtomicReference(WakeWordState.DISABLED)
    private val _detail = AtomicReference("Disabled")

    fun state(): WakeWordState = _state.get()
    fun detail(): String = _detail.get()

    fun transitionTo(next: WakeWordState, detail: String = next.label) {
        _state.set(next)
        _detail.set(detail)
        C2RuntimeStateManager.updateWakeWord(next, detail)
    }

    fun onStartRequested(
        hasMicPermission: Boolean,
        recognizerAvailable: Boolean,
        voskModelReady: Boolean = false,
    ): WakeWordState {
        if (!hasMicPermission) {
            transitionTo(WakeWordState.PERMISSION_REQUIRED, "Microphone permission required.")
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.PERMISSION_REQUIRED)
            return WakeWordState.PERMISSION_REQUIRED
        }
        if (!recognizerAvailable && !voskModelReady) {
            transitionTo(WakeWordState.ERROR, "Neither Vosk offline model nor Android SpeechRecognizer is available.")
            return WakeWordState.ERROR
        }
        val modeLabel = if (voskModelReady) "Starting offline Vosk wake detector..." else "Starting local wake word detector..."
        transitionTo(WakeWordState.INITIALISING, modeLabel)
        return WakeWordState.INITIALISING
    }

    fun onDetectorListeningStarted(detail: String = "Listening for 'Hey C2' / 'Wake up C2'") {
        if (_state.get() == WakeWordState.INITIALISING || _state.get() == WakeWordState.PAUSED) {
            transitionTo(WakeWordState.ACTIVE, detail)
        }
    }

    fun onSuppressed(reason: String) {
        if (_state.get() != WakeWordState.DISABLED && _state.get() != WakeWordState.PERMISSION_REQUIRED) {
            transitionTo(WakeWordState.PAUSED, reason)
        }
    }

    fun onPhraseTriggered(phrase: String) {
        transitionTo(WakeWordState.TRIGGERED, "Detected '$phrase'")
    }

    fun onError(reason: String, permissionMissing: Boolean = false) {
        val next = if (permissionMissing) WakeWordState.PERMISSION_REQUIRED else WakeWordState.ERROR
        transitionTo(next, reason)
    }

    fun onDisableRequested() {
        transitionTo(WakeWordState.DISABLED, "Disabled")
    }
}

/**
 * Lightweight Two-Stage On-Device Wake Word Detector for "Hey C2" and "Wake up C2".
 *
 * Architecture:
 * - Stage 1: Low-power local 16 kHz [AudioRecord] PCM VAD loop (0 network usage, <4 KB buffer)
 *   monitors ambient RMS noise floor without polling Google RecognitionService in silence.
 * - Stage 2: Upon human speech onset (3+ consecutive speech frames above adaptive threshold),
 *   temporarily hands off to local Android [SpeechRecognizer] (preferring API 31+ OnDevice
 *   recognizer when available) to spot "Hey C2" / "Wake up C2".
 * - Audio Arbitration: Registers as [C2AudioCoordinator.WakeYieldHandler]. Yields the microphone
 *   immediately when Gemini Live or Push-to-Talk starts, transitions cleanly to [WakeWordState.PAUSED]
 *   without touching Assistant Ready status, and automatically resumes when mic is free.
 */
class C2WakeWordEngine(
    private val context: Context,
    private val onWakeDetected: (trailingCommand: String?) -> Unit,
    private val onActiveChanged: (Boolean) -> Unit = {},
) : C2WakeMicArbiter.Listener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val enabled = AtomicBoolean(false)
    private val suppressed = AtomicBoolean(false)
    private val cycleSeq = AtomicInteger(0)
    private val stateMachine = WakeWordStateMachine()
    private val rateLimiter = WakeRateLimiter()
    private val lastCooldownUntilMs = AtomicLong(0L)

    @Volatile
    private var vadThread: Thread? = null

    @Volatile
    private var vadRecorder: AudioRecord? = null

    @Volatile
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var voskModel: Model? = null

    @Volatile
    private var voskRecognizer: Recognizer? = null

    fun currentState(): WakeWordState = stateMachine.state()

    fun isRunning(): Boolean = enabled.get() && !suppressed.get() && stateMachine.state() == WakeWordState.ACTIVE

    override fun onPauseForConversation() {
        if (!enabled.get()) return
        suppressed.set(true)
        C2Logger.d(TAG, "Yielding wake microphone to Riko Live")
        stopCaptureHardwareOnly()
        stateMachine.onSuppressed("Paused while Riko Live uses microphone")
        onActiveChanged(false)
    }

    override fun onConversationReleasedMic() {
        if (!enabled.get()) return
        suppressed.set(false)
        mainHandler.postDelayed({
            if (enabled.get() && !suppressed.get()) {
                beginWakeLoop()
            }
        }, RESUME_SETTLE_MS)
    }

    fun start() {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val recAvail = SpeechRecognizer.isRecognitionAvailable(context)
        val voskReady = C2WakeWordModelManager.isModelReady(context)
        val initial = stateMachine.onStartRequested(hasMic, recAvail, voskReady)
        if (initial != WakeWordState.INITIALISING) {
            C2Logger.w(TAG, "WakeWord start rejected: $initial (${stateMachine.detail()})")
            enabled.set(false)
            onActiveChanged(false)
            return
        }

        C2WakeMicArbiter.register(this)
        enabled.set(true)
        suppressed.set(C2WakeMicArbiter.isConversationUsingMic())

        if (suppressed.get()) {
            stateMachine.onSuppressed("Paused while conversation owns microphone")
            onActiveChanged(false)
            return
        }
        beginWakeLoop()
    }

    fun stop() {
        enabled.set(false)
        suppressed.set(false)
        cycleSeq.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        C2WakeMicArbiter.unregister(this)
        stopCaptureHardwareOnly()
        C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.AVAILABLE)
        stateMachine.onDisableRequested()
        C2Logger.i(TAG, "Wake word engine stopped.")
        onActiveChanged(false)
    }

    private fun closeVoskLocked() {
        runCatching { voskRecognizer?.close() }
        voskRecognizer = null
        runCatching { voskModel?.close() }
        voskModel = null
    }

    private fun stopCaptureHardwareOnly() {
        cycleSeq.incrementAndGet()
        val rec = vadRecorder
        vadRecorder = null
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        runCatching { vadThread?.interrupt() }
        vadThread = null
        closeVoskLocked()

        mainHandler.post {
            runCatching {
                recognizer?.stopListening()
                recognizer?.cancel()
                recognizer?.destroy()
            }
            recognizer = null
        }
    }

    private fun beginWakeLoop() {
        val modelDir = C2WakeWordModelManager.resolveModelDir(context)
        if (modelDir != null) {
            beginVoskOfflineLoop(modelDir)
        } else {
            beginStage1Vad()
        }
    }

    @SuppressLint("MissingPermission")
    private fun beginVoskOfflineLoop(modelDir: File) {
        if (!enabled.get() || suppressed.get()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            enabled.set(false)
            stateMachine.onError("Microphone permission denied.", permissionMissing = true)
            onActiveChanged(false)
            return
        }

        if (C2WakeMicArbiter.isConversationUsingMic()) {
            stateMachine.onSuppressed("Waiting for active audio session to finish")
            onActiveChanged(false)
            return
        }
        C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.IN_USE_WAKE_WORD)

        stopCaptureHardwareOnlyInternalKeepCoord()
        stateMachine.transitionTo(WakeWordState.INITIALISING, "Loading offline Vosk model (${modelDir.name})...")

        val myCycle = cycleSeq.incrementAndGet()
        val worker = Thread {
            try {
                runCatching { LibVosk.setLogLevel(LogLevel.WARNINGS) }
                val model = Model(modelDir.absolutePath)
                if (!enabled.get() || suppressed.get() || cycleSeq.get() != myCycle) {
                    runCatching { model.close() }
                    return@Thread
                }
                val rec = Recognizer(model, SAMPLE_RATE.toFloat(), WAKE_GRAMMAR_JSON)
                voskModel = model
                voskRecognizer = rec

                val minBufBytes = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                ).coerceAtLeast(CHUNK_SAMPLES * 4)

                val audioRec = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBufBytes,
                )
                if (audioRec.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { audioRec.release() }
                    throw IllegalStateException("AudioRecord init failed (${audioRec.state})")
                }
                audioRec.startRecording()
                if (audioRec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { audioRec.release() }
                    throw IllegalStateException("Android restricted background microphone access.")
                }

                vadRecorder = audioRec
                stateMachine.onDetectorListeningStarted("Offline Vosk active (${modelDir.name})")
                C2Logger.i(TAG, "Offline Vosk wake loop started (${modelDir.name}, threshold=$ENERGY_RMS_THRESHOLD)")
                mainHandler.post { onActiveChanged(true) }

                val chunk = ShortArray(CHUNK_SAMPLES)
                var lastSpeechMs = 0L
                var recognizerHasAudio = false

                while (enabled.get() && !suppressed.get() && cycleSeq.get() == myCycle) {
                    val readSamples = audioRec.read(chunk, 0, chunk.size)
                    if (readSamples <= 0) {
                        if (readSamples < 0) break
                        continue
                    }

                    val now = System.currentTimeMillis()
                    if (now < lastCooldownUntilMs.get()) {
                        Thread.sleep(50L)
                        continue
                    }
                    val rateStatus = rateLimiter.checkWaitRemainingMs(now)
                    if (rateStatus > 0L) {
                        stateMachine.onSuppressed("Rate-limited wake loop (${rateStatus / 1000L}s cooldown)")
                        Thread.sleep(250L)
                        continue
                    }

                    val rms = computePcm16ShortRms(chunk, readSamples)
                    if (rms >= ENERGY_RMS_THRESHOLD) {
                        lastSpeechMs = now
                    }
                    val inTailWindow = (now - lastSpeechMs) <= SPEECH_TAIL_WINDOW_MS

                    if (inTailWindow) {
                        recognizerHasAudio = true
                        val accepted = rec.acceptWaveForm(chunk, readSamples)
                        val jsonStr = if (accepted) rec.result else rec.partialResult
                        val transcript = extractVoskJsonText(jsonStr)
                        if (transcript.isNotEmpty()) {
                            val match = extractWakeCommand(transcript)
                            if (match.matched) {
                                lastCooldownUntilMs.set(now + COOLDOWN_MS)
                                val permitted = rateLimiter.recordDetectionAndCheckAllowed(now)
                                runCatching { rec.reset() }
                                recognizerHasAudio = false
                                C2Logger.i(TAG, "Vosk wake hit: '$transcript' (allowed=$permitted)")
                                if (permitted) {
                                    mainHandler.post { handleWakeHit(match.trailingCommand) }
                                    return@Thread
                                } else {
                                    C2Logger.w(TAG, "Wake rate limit reached (>=$MAX_DETECTIONS_PER_WINDOW hits/${RATE_WINDOW_MS / 1000}s); pausing ${RATE_PAUSE_MS / 1000}s")
                                }
                            }
                        }
                    } else if (recognizerHasAudio && (now - lastSpeechMs) >= SILENCE_RESET_MS) {
                        runCatching { rec.reset() }
                        recognizerHasAudio = false
                    }
                }
            } catch (t: Throwable) {
                if (enabled.get() && !suppressed.get() && cycleSeq.get() == myCycle) {
                    C2Logger.w(TAG, "Vosk wake loop failed (${t.message}); falling back to Stage-2 SpeechRecognizer")
                    if (SpeechRecognizer.isRecognitionAvailable(context)) {
                        mainHandler.post { beginStage1Vad() }
                    } else {
                        stateMachine.onError("Offline wake failed: ${t.message ?: "error"}")
                        mainHandler.post { onActiveChanged(false) }
                    }
                }
            } finally {
                val rec = vadRecorder
                if (rec != null) {
                    vadRecorder = null
                    runCatching { rec.stop() }
                    runCatching { rec.release() }
                }
                closeVoskLocked()
            }
        }
        worker.name = "C2-VoskWake-$myCycle"
        vadThread = worker
        worker.start()
    }

    @SuppressLint("MissingPermission")
    private fun beginStage1Vad() {
        if (!enabled.get() || suppressed.get()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            enabled.set(false)
            stateMachine.onError("Microphone permission denied.", permissionMissing = true)
            onActiveChanged(false)
            return
        }

        if (C2WakeMicArbiter.isConversationUsingMic()) {
            stateMachine.onSuppressed("Waiting for active audio session to finish")
            onActiveChanged(false)
            return
        }
        C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.IN_USE_WAKE_WORD)

        stopCaptureHardwareOnlyInternalKeepCoord()
        stateMachine.transitionTo(WakeWordState.INITIALISING, "Initializing low-power wake detector...")

        val myCycle = cycleSeq.incrementAndGet()
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)

        val audioRec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
        }.getOrNull()

        if (audioRec == null || audioRec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { audioRec?.release() }
            stateMachine.onError("Microphone unavailable in current background state.")
            onActiveChanged(false)
            return
        }

        val startedOk = runCatching {
            audioRec.startRecording()
            audioRec.recordingState == AudioRecord.RECORDSTATE_RECORDING
        }.getOrDefault(false)

        if (!startedOk) {
            runCatching { audioRec.release() }
            stateMachine.onError("Android restricted background microphone access.")
            onActiveChanged(false)
            return
        }

        vadRecorder = audioRec
        stateMachine.onDetectorListeningStarted()
        onActiveChanged(true)

        val worker = Thread {
            val frame = ByteArray(2048) // ~64ms at 16 kHz mono PCM16
            var noiseFloor = 0.015f
            var speechStreak = 0
            try {
                while (enabled.get() && !suppressed.get() && cycleSeq.get() == myCycle) {
                    val read = audioRec.read(frame, 0, frame.size)
                    if (read > 0) {
                        val rms = computeNormalizedRms(frame, read)
                        val speechThreshold = (noiseFloor * 2.25f).coerceIn(0.032f, 0.20f)
                        if (rms > speechThreshold) {
                            speechStreak++
                            if (speechStreak >= 3) {
                                // Speech onset detected -> run Stage 2 single-shot SpeechRecognizer burst
                                runCatching { audioRec.stop() }
                                runCatching { audioRec.release() }
                                vadRecorder = null
                                if (enabled.get() && !suppressed.get() && cycleSeq.get() == myCycle) {
                                    mainHandler.post {
                                        if (enabled.get() && !suppressed.get() && cycleSeq.get() == myCycle) {
                                            beginStage2KeywordSpotter(myCycle)
                                        }
                                    }
                                }
                                return@Thread
                            }
                        } else {
                            speechStreak = 0
                            noiseFloor = (noiseFloor * 0.94f + rms * 0.06f).coerceIn(0.008f, 0.09f)
                        }
                    } else if (read < 0) {
                        break
                    }
                }
            } catch (_: Throwable) {
                // Interrupted/closed cleanly
            }
            if (vadRecorder === audioRec) {
                runCatching { audioRec.stop() }
                runCatching { audioRec.release() }
                vadRecorder = null
            }
        }
        worker.name = "C2-WakeVad-$myCycle"
        vadThread = worker
        worker.start()
    }

    private fun stopCaptureHardwareOnlyInternalKeepCoord() {
        val rec = vadRecorder
        vadRecorder = null
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        runCatching { vadThread?.interrupt() }
        vadThread = null
        closeVoskLocked()
        mainHandler.post {
            runCatching {
                recognizer?.stopListening()
                recognizer?.cancel()
                recognizer?.destroy()
            }
            recognizer = null
        }
    }

    private fun beginStage2KeywordSpotter(myCycle: Int) {
        if (!enabled.get() || suppressed.get() || cycleSeq.get() != myCycle) return

        runCatching {
            recognizer?.destroy()
            val preferOnDevice = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            val rec = if (preferOnDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context.applicationContext)
            } else {
                SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            }

            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onError(error: Int) {
                    runCatching { recognizer?.destroy() }
                    recognizer = null
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        enabled.set(false)
                        stateMachine.onError("Microphone permission denied.", permissionMissing = true)
                        onActiveChanged(false)
                        return
                    }
                    if (enabled.get() && !suppressed.get() && cycleSeq.get() == myCycle) {
                        val backoff = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1400L else 350L
                        mainHandler.postDelayed({ beginStage1Vad() }, backoff)
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    val match = extractWakeCommand(text)
                    if (match.matched) {
                        handleWakeHit(match.trailingCommand)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    val match = extractWakeCommand(text)
                    runCatching { recognizer?.destroy() }
                    recognizer = null
                    if (match.matched) {
                        handleWakeHit(match.trailingCommand)
                    } else if (enabled.get() && !suppressed.get()) {
                        mainHandler.postDelayed({ beginStage1Vad() }, 250L)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                if (preferOnDevice) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }
            recognizer = rec
            rec.startListening(intent)
        }.onFailure { err ->
            stateMachine.onError("Wake recognizer failed: ${err.message ?: "unavailable"}")
            if (enabled.get() && !suppressed.get()) {
                mainHandler.postDelayed({ beginStage1Vad() }, 1800L)
            }
        }
    }

    private fun handleWakeHit(trailing: String?) {
        cycleSeq.incrementAndGet()
        suppressed.set(true)
        C2Logger.markWakeTriggered(trailing ?: "Hey C2")
        stopCaptureHardwareOnly()
        stateMachine.onPhraseTriggered(trailing ?: "Hey C2")
        onActiveChanged(false)
        onWakeDetected(trailing?.takeIf { it.isNotBlank() })
    }

    data class WakeMatchResult(
        val matched: Boolean,
        val trailingCommand: String? = null,
    )

    class WakeRateLimiter(
        private val maxDetections: Int = MAX_DETECTIONS_PER_WINDOW,
        private val windowMs: Long = RATE_WINDOW_MS,
        private val pauseMs: Long = RATE_PAUSE_MS,
    ) {
        private val timestamps = ArrayDeque<Long>()
        private var pausedUntilMs: Long = 0L

        @Synchronized
        fun checkWaitRemainingMs(nowMs: Long): Long {
            val rem = pausedUntilMs - nowMs
            return if (rem > 0L) rem else 0L
        }

        @Synchronized
        fun recordDetectionAndCheckAllowed(nowMs: Long): Boolean {
            if (nowMs < pausedUntilMs) return false
            while (timestamps.isNotEmpty() && nowMs - timestamps.first() > windowMs) {
                timestamps.removeFirst()
            }
            timestamps.addLast(nowMs)
            if (timestamps.size > maxDetections) {
                pausedUntilMs = nowMs + pauseMs
                timestamps.clear()
                return false
            }
            return true
        }
    }

    companion object {
        private const val TAG = "C2WakeWord"
        const val SAMPLE_RATE = 16000
        const val CHUNK_SAMPLES = 1600 // 100ms mono PCM16 (matches Rox WakeWordService)
        const val ENERGY_RMS_THRESHOLD = 300.0
        const val SPEECH_TAIL_WINDOW_MS = 800L
        const val SILENCE_RESET_MS = 1500L
        const val COOLDOWN_MS = 3000L
        const val RESUME_SETTLE_MS = 350L
        const val MAX_DETECTIONS_PER_WINDOW = 5
        const val RATE_WINDOW_MS = 60_000L
        const val RATE_PAUSE_MS = 60_000L

        const val WAKE_GRAMMAR_JSON =
            "[\"hey c two\",\"hey see two\",\"hey see to\",\"hey c to\"," +
                "\"wake up c two\",\"wake up see two\",\"wake up see to\"," +
                "\"okay c two\",\"okay see two\",\"ok c two\",\"hey c2\",\"[unk]\"]"

        private val voskJson = Json { ignoreUnknownKeys = true }

        private val WAKE_PATTERNS = listOf(
            Regex("""\bhey\s+(?:c\s*2|c2|c\s*two|c\s*to|see\s*to|see\s*two|sea\s*to|c\s*too|seeto|situ)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bwake\s+up\s+(?:c\s*2|c2|c\s*two|c\s*to|see\s*to|see\s*two|sea\s*to|c\s*too|seeto|situ)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bokay\s+(?:c\s*2|c2|c\s*two|see\s*to|see\s*two)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bok\s+(?:c\s*2|c2|c\s*two|see\s*to|see\s*two)\b""", RegexOption.IGNORE_CASE),
        )

        fun computePcm16ShortRms(samples: ShortArray, length: Int = samples.size): Double {
            if (length <= 0) return 0.0
            val count = length.coerceAtMost(samples.size)
            var sumSq = 0.0
            for (i in 0 until count) {
                val s = samples[i].toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / count)
        }

        fun extractVoskJsonText(jsonStr: String): String {
            if (jsonStr.isBlank()) return ""
            return runCatching {
                val obj = voskJson.parseToJsonElement(jsonStr).jsonObject
                val text = obj["text"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (text.isNotEmpty()) text else obj["partial"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            }.getOrDefault("")
        }

        fun computeNormalizedRms(pcm16: ByteArray, lengthBytes: Int): Float {
            if (lengthBytes < 2) return 0f
            var sumSq = 0.0
            var count = 0
            var i = 0
            while (i + 1 < lengthBytes) {
                val lo = pcm16[i].toInt() and 0xFF
                val hi = pcm16[i + 1].toInt()
                val sample = ((hi shl 8) or lo).toDouble()
                sumSq += sample * sample
                count++
                i += 2
            }
            if (count == 0) return 0f
            return (sqrt(sumSq / count) / 16000.0).toFloat().coerceIn(0f, 1f)
        }

        fun matchesWakePhrase(transcript: String): Boolean = extractWakeCommand(transcript).matched

        fun extractWakeCommand(transcript: String): WakeMatchResult {
            val trimmed = transcript.trim()
            if (trimmed.isEmpty()) return WakeMatchResult(false)
            for (regex in WAKE_PATTERNS) {
                val found = regex.find(trimmed)
                if (found != null) {
                    val trailing = trimmed.substring(found.range.last + 1)
                        .trimStart(',', '.', ' ', ':', '-')
                        .trim()
                        .ifBlank { null }
                    return WakeMatchResult(matched = true, trailingCommand = trailing)
                }
            }
            return WakeMatchResult(false)
        }
    }
}
