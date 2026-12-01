package com.c2.companion.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.c2.companion.agent.C2AgentEventBus
import com.c2.companion.model.C2AssistantStatus
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight opt-in on-device Wake Word detector for "Hey C2" and "Wake up C2".
 * Strict privacy & 2 GB RAM design:
 * - Never streams raw passive audio to Gemini servers.
 * - Starts ONLY when explicitly enabled and RECORD_AUDIO is granted.
 * - Immediately yields microphone when Gemini Live, Gemini TTS, or push-to-talk mic starts.
 * - Releases SpeechRecognizer immediately when disabled.
 */
class C2WakeWordEngine(
    private val context: Context,
    private val onWakeDetected: (trailingCommand: String?) -> Unit,
    private val onActiveChanged: (Boolean) -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val enabled = AtomicBoolean(false)
    private val suppressed = AtomicBoolean(false)
    private var recognizer: SpeechRecognizer? = null
    private var restartDelayMs = 600L

    fun isRunning(): Boolean = enabled.get() && !suppressed.get()

    fun setSuppressed(pauseForOtherAudio: Boolean) {
        suppressed.set(pauseForOtherAudio)
        if (pauseForOtherAudio) {
            stopRecognizerOnly()
        } else if (enabled.get()) {
            scheduleRestart(500L)
        }
    }

    fun start() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            enabled.set(false)
            onActiveChanged(false)
            C2AgentEventBus.publishStatus(
                status = C2AssistantStatus.NEEDS_PERMISSION,
                explanation = "Microphone permission required for Wake Word ('Hey C2').",
                isListening = false,
            )
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            enabled.set(false)
            onActiveChanged(false)
            return
        }
        if (enabled.compareAndSet(false, true)) {
            restartDelayMs = 500L
            onActiveChanged(true)
            if (!suppressed.get()) {
                scheduleRestart(200L)
            }
        }
    }

    fun stop() {
        enabled.set(false)
        mainHandler.removeCallbacksAndMessages(null)
        stopRecognizerOnly()
        onActiveChanged(false)
    }

    private fun stopRecognizerOnly() {
        mainHandler.post {
            runCatching {
                recognizer?.stopListening()
                recognizer?.cancel()
                recognizer?.destroy()
            }
            recognizer = null
            C2AgentEventBus.publishStatus(
                status = C2AssistantStatus.READY,
                explanation = "Wake word paused.",
                isListening = false,
            )
        }
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacksAndMessages(null)
        if (!enabled.get() || suppressed.get()) return
        mainHandler.postDelayed({
            if (enabled.get() && !suppressed.get()) {
                beginCycle()
            }
        }, delayMs)
    }

    private fun beginCycle() {
        if (!enabled.get() || suppressed.get()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            stop()
            return
        }
        runCatching {
            recognizer?.destroy()
            val rec = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            rec.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    restartDelayMs = 450L
                    onActiveChanged(true)
                }

                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit

                override fun onError(error: Int) {
                    recognizer?.destroy()
                    recognizer = null
                    if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                        stop()
                        return
                    }
                    restartDelayMs = if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) 1800L else 750L
                    scheduleRestart(restartDelayMs)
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
                    recognizer?.destroy()
                    recognizer = null
                    if (match.matched) {
                        handleWakeHit(match.trailingCommand)
                    } else {
                        scheduleRestart(400L)
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            recognizer = rec
            rec.startListening(intent)
        }.onFailure {
            scheduleRestart(2000L)
        }
    }

    private fun handleWakeHit(trailing: String?) {
        stopRecognizerOnly()
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.LISTENING,
            explanation = "Wake word detected!",
            isListening = true,
        )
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
