package com.c2.companion.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.core.content.ContextCompat
import com.c2.companion.agent.C2AgentEventBus
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.model.C2AssistantStatus
import com.c2.companion.model.GeminiTtsState
import com.c2.companion.model.MicOwnershipState
import com.c2.companion.model.VoiceEngineKind
import java.util.Locale
import java.util.UUID

/**
 * Voice Command STT Engine (Android SpeechRecognizer) + OPTIONAL Android System TTS fallback.
 * Coordinates exclusive microphone ownership with [C2AudioCoordinator] so Wake Word pauses
 * synchronously BEFORE SpeechRecognizer opens and resumes cleanly once capture completes.
 */
class C2VoiceCommandEngine(
    private val context: Context,
    private val onRecognizedText: (String) -> Unit,
    private val onListeningChanged: (Boolean) -> Unit,
    private val onSpeakingChanged: (Boolean) -> Unit,
    private val onError: (String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingUtterance: String? = null
    private var currentSpeechRate = 1.0f
    private var currentLanguageCode = "hinglish"
    private var earconsEnabled = true

    private val coordinatorStopper: () -> Unit = {
        stopListening()
        stopSpeaking()
    }

    init {
        C2AudioCoordinator.registerCommandStopper(coordinatorStopper)
    }

    fun configure(languageCode: String, speechRate: Float, soundEffectsEnabled: Boolean) {
        currentLanguageCode = languageCode.ifBlank { "hinglish" }
        currentSpeechRate = speechRate.coerceIn(0.75f, 1.50f)
        earconsEnabled = soundEffectsEnabled
        if (ttsReady) {
            tts?.setSpeechRate(currentSpeechRate)
            tts?.language = resolveTtsLocale(currentLanguageCode)
        }
    }

    fun startListening() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            C2RuntimeStateManager.updateMicOwnership(MicOwnershipState.PERMISSION_REQUIRED)
            postError("Microphone permission is required for voice commands.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            postError("Speech recognition service unavailable on this device.")
            return
        }
        stopSpeaking()
        stopListening()
        if (!C2AudioCoordinator.acquireMic(MicOwner.VOICE_COMMAND, context)) {
            postError("Microphone is busy in another audio session.")
            return
        }
        playEarcon(ToneGenerator.TONE_PROP_BEEP)

        mainHandler.post {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext)
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    C2AgentEventBus.publishStatus(
                        status = C2AssistantStatus.LISTENING,
                        explanation = "Listening for voice command...",
                        isListening = true,
                    )
                    onListeningChanged(true)
                }
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) {
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    C2AgentEventBus.updateAudioLevel(norm)
                }
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    C2AgentEventBus.updateAudioLevel(0f)
                    C2AgentEventBus.publishStatus(
                        status = C2AssistantStatus.UNDERSTANDING,
                        explanation = "Processing speech...",
                        isListening = false,
                    )
                    onListeningChanged(false)
                }
                override fun onError(error: Int) {
                    C2AudioCoordinator.releaseMic(MicOwner.VOICE_COMMAND, context)
                    C2AgentEventBus.updateAudioLevel(0f)
                    onListeningChanged(false)
                    onError(mapSpeechError(error))
                }

                override fun onResults(results: Bundle?) {
                    C2AudioCoordinator.releaseMic(MicOwner.VOICE_COMMAND, context)
                    onListeningChanged(false)
                    val text = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                    if (!text.isNullOrEmpty()) {
                        onRecognizedText(text)
                    } else {
                        onError("Didn't catch any speech.")
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            })
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, resolveRecognizerTag(currentLanguageCode))
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            }
            speechRecognizer = recognizer
            onListeningChanged(true)
            recognizer.startListening(intent)
        }
    }

    fun stopListening() {
        mainHandler.post {
            runCatching {
                speechRecognizer?.stopListening()
                speechRecognizer?.destroy()
            }
            speechRecognizer = null
            C2AudioCoordinator.releaseMic(MicOwner.VOICE_COMMAND, context)
            onListeningChanged(false)
        }
    }

    /**
     * Explicit optional Android system TTS fallback — ONLY called when `allowAndroidTtsFallback`
     * is manually enabled in Settings -> Gemini Voice Studio.
     */
    fun speakAndroidFallback(text: String) {
        val clean = GeminiTtsEngine.normalizeSpeechText(text)
        if (clean.isBlank()) return
        C2AgentEventBus.updateVoiceMeta(VoiceEngineKind.ANDROID_TTS_FALLBACK, "System TTS")
        if (tts == null) {
            pendingUtterance = clean
            tts = TextToSpeech(context.applicationContext) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    tts?.language = resolveTtsLocale(currentLanguageCode)
                    tts?.setSpeechRate(currentSpeechRate)
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            mainHandler.post { onSpeakingChanged(true) }
                        }

                        override fun onDone(utteranceId: String?) {
                            mainHandler.post { onSpeakingChanged(false) }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            mainHandler.post { onSpeakingChanged(false) }
                        }
                    })
                    pendingUtterance?.let {
                        pendingUtterance = null
                        enqueueSpeak(it)
                    }
                }
            }
        } else if (ttsReady) {
            enqueueSpeak(clean)
        } else {
            pendingUtterance = clean
        }
    }

    private fun enqueueSpeak(text: String) {
        val id = UUID.randomUUID().toString()
        tts?.setSpeechRate(currentSpeechRate)
        tts?.speak(text.take(1500), TextToSpeech.QUEUE_FLUSH, null, id)
    }

    fun stopSpeaking() {
        pendingUtterance = null
        runCatching { tts?.stop() }
        mainHandler.post { onSpeakingChanged(false) }
    }

    fun release() {
        C2AudioCoordinator.unregisterCommandStopper(coordinatorStopper)
        stopListening()
        stopSpeaking()
        runCatching { tts?.shutdown() }
        tts = null
        ttsReady = false
    }

    private fun playEarcon(toneType: Int) {
        if (!earconsEnabled) return
        runCatching {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 45)
            tg.startTone(toneType, 90)
            mainHandler.postDelayed({ runCatching { tg.release() } }, 180L)
        }
    }

    private fun postError(msg: String) {
        playEarcon(ToneGenerator.TONE_PROP_NACK)
        mainHandler.post { onError(msg) }
    }

    companion object {
        fun resolveRecognizerTag(languageCode: String): String = when (languageCode.lowercase()) {
            "hi" -> "hi-IN"
            "en" -> "en-US"
            else -> "en-IN"
        }

        fun resolveTtsLocale(languageCode: String): Locale = when (languageCode.lowercase()) {
            "hi" -> Locale("hi", "IN")
            "en" -> Locale.US
            else -> Locale("en", "IN")
        }

        fun mapSpeechError(code: Int): String = when (code) {
            SpeechRecognizer.ERROR_AUDIO -> "Audio recording error."
            SpeechRecognizer.ERROR_CLIENT -> "Speech client error."
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required."
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Network error during speech recognition."
            SpeechRecognizer.ERROR_NO_MATCH -> "Didn't catch that. Please try again."
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer is busy."
            SpeechRecognizer.ERROR_SERVER -> "Speech server error."
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected."
            else -> "Speech error ($code)."
        }
    }
}
