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
import com.c2.companion.model.MicOwnershipState
import com.c2.companion.model.WakeWordState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * Explicit runtime state machine for Wake Word ("Hey C2" / "Wake up C2")
 * decoupled from [C2WakeWordEngine] Android AudioRecord/SpeechRecognizer APIs for unit testing.
 */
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

    fun onStartRequested(hasMicPermission: Boolean, recognizerAvailable: Boolean): WakeWordState {
        if (!hasMicPermission) {
            transitionTo(WakeWordState.PERMISSION_REQUIRED, "Microphone permission required.")
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.PERMISSION_REQUIRED)
            return WakeWordState.PERMISSION_REQUIRED
        }
        if (!recognizerAvailable) {
            transitionTo(WakeWordState.ERROR, "Android SpeechRecognizer unavailable on this device.")
            return WakeWordState.ERROR
        }
        transitionTo(WakeWordState.INITIALISING, "Starting local wake word detector...")
        return WakeWordState.INITIALISING
    }

    fun onDetectorListeningStarted() {
        if (_state.get() == WakeWordState.INITIALISING || _state.get() == WakeWordState.PAUSED) {
            transitionTo(WakeWordState.ACTIVE, "Listening for 'Hey C2' / 'Wake up C2'")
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
) : C2AudioCoordinator.WakeYieldHandler {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val enabled = AtomicBoolean(false)
    private val suppressed = AtomicBoolean(false)
    private val cycleSeq = AtomicInteger(0)
    private val stateMachine = WakeWordStateMachine()

    @Volatile
    private var vadThread: Thread? = null

    @Volatile
    private var vadRecorder: AudioRecord? = null

    @Volatile
    private var recognizer: SpeechRecognizer? = null

    fun currentState(): WakeWordState = stateMachine.state()

    fun isRunning(): Boolean = enabled.get() && !suppressed.get() && stateMachine.state() == WakeWordState.ACTIVE

    override fun onYieldMicrophoneFor(newOwner: MicOwner) {
        if (!enabled.get()) return
        suppressed.set(true)
        stopCaptureHardwareOnly()
        stateMachine.onSuppressed("Paused while mic in use (${newOwner.name.lowercase().replace('_', ' ')})")
        onActiveChanged(false)
    }

    override fun onMicrophoneAvailableForWake() {
        if (!enabled.get()) return
        suppressed.set(false)
        mainHandler.postDelayed({
            if (enabled.get() && !suppressed.get()) {
                beginStage1Vad()
            }
        }, 350L)
    }

    fun start() {
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val recAvail = SpeechRecognizer.isRecognitionAvailable(context)
        val initial = stateMachine.onStartRequested(hasMic, recAvail)
        if (initial != WakeWordState.INITIALISING) {
            enabled.set(false)
            onActiveChanged(false)
            return
        }

        C2AudioCoordinator.registerWakeHandler(this)
        enabled.set(true)
        suppressed.set(
            C2AudioCoordinator.currentMicOwner() == MicOwner.GEMINI_LIVE ||
                C2AudioCoordinator.currentMicOwner() == MicOwner.VOICE_COMMAND,
        )

        if (suppressed.get()) {
            stateMachine.onSuppressed("Paused while conversation owns microphone")
            onActiveChanged(false)
            return
        }
        beginStage1Vad()
    }

    fun stop() {
        enabled.set(false)
        suppressed.set(false)
        cycleSeq.incrementAndGet()
        mainHandler.removeCallbacksAndMessages(null)
        C2AudioCoordinator.unregisterWakeHandler(this)
        stopCaptureHardwareOnly()
        C2AudioCoordinator.releaseMic(MicOwner.WAKE_WORD, context)
        stateMachine.onDisableRequested()
        onActiveChanged(false)
    }

    private fun stopCaptureHardwareOnly() {
        cycleSeq.incrementAndGet()
        val rec = vadRecorder
        vadRecorder = null
        runCatching { rec?.stop() }
        runCatching { rec?.release() }
        runCatching { vadThread?.interrupt() }
        vadThread = null

        mainHandler.post {
            runCatching {
                recognizer?.stopListening()
                recognizer?.cancel()
                recognizer?.destroy()
            }
            recognizer = null
        }
        C2AudioCoordinator.releaseMic(MicOwner.WAKE_WORD, context)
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

        if (!C2AudioCoordinator.acquireMic(MicOwner.WAKE_WORD, context)) {
            stateMachine.onSuppressed("Waiting for active audio session to finish")
            onActiveChanged(false)
            return
        }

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
            C2AudioCoordinator.releaseMic(MicOwner.WAKE_WORD, context)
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
            C2AudioCoordinator.releaseMic(MicOwner.WAKE_WORD, context)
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
                        C2AudioCoordinator.releaseMic(MicOwner.WAKE_WORD, context)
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
        stopCaptureHardwareOnly()
        stateMachine.onPhraseTriggered(trailing ?: "Hey C2")
        onActiveChanged(false)
        onWakeDetected(trailing?.takeIf { it.isNotBlank() })
    }

    data class WakeMatchResult(
        val matched: Boolean,
        val trailingCommand: String? = null,
    )

    companion object {
        private val WAKE_PATTERNS = listOf(
            Regex("""\bhey\s+(?:c\s*2|c2|see\s*to|see\s*two|sea\s*to|c\s*too|seeto|situ)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bwake\s+up\s+(?:c\s*2|c2|see\s*to|see\s*two|sea\s*to|c\s*too|seeto|situ)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bokay\s+(?:c\s*2|c2|see\s*to)\b""", RegexOption.IGNORE_CASE),
            Regex("""\bok\s+(?:c\s*2|c2|see\s*to)\b""", RegexOption.IGNORE_CASE),
        )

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
