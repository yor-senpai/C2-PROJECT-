package com.c2.companion.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.agent.C2AgentEventBus
import com.c2.companion.agent.C2RuntimeStateManager
import com.c2.companion.agent.LlmClient
import com.c2.companion.agent.LlmHttpException
import com.c2.companion.logging.C2Logger
import com.c2.companion.model.C2AssistantStatus
import com.c2.companion.model.C2Defaults
import com.c2.companion.model.GeminiTtsState
import com.c2.companion.model.VoiceEngineKind
import com.c2.companion.network.C2Network
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.sqrt

enum class TtsPlaybackState {
    IDLE,
    LOADING,
    PLAYING,
    PAUSED,
}

data class TtsPlaybackError(
    val category: String,
    val message: String,
    val sourceText: String,
)

data class DecodedTtsAudio(
    val pcm16Mono: ByteArray,
    val sampleRateHz: Int,
)

/**
 * Pipeline A — Dedicated Gemini Cloud TTS Engine.
 * Speaks text chat responses using the selected Gemini TTS model & prebuilt voice
 * (Hindi, Hinglish, English) via `generateContent` `responseModalities: ["AUDIO"]`.
 * Supports Play, Pause, Resume, Stop, and Replay with bounded 16 KB+ AudioTrack buffers
 * and NEVER silently falls back to Android system TTS on error.
 */
class GeminiTtsEngine(
    private val context: Context? = null,
    private val httpClient: OkHttpClient = C2Network.httpClient,
    private val onStateChanged: (TtsPlaybackState) -> Unit = {},
    private val onError: (TtsPlaybackError) -> Unit = {},
) {
    private val coordinatorStopper: () -> Unit = { stop() }

    init {
        C2AudioCoordinator.registerTtsStopper(coordinatorStopper)
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val playbackGen = AtomicInteger(0)
    private val paused = AtomicBoolean(false)
    private val trackLock = Any()

    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var playbackThread: Thread? = null

    @Volatile
    private var lastPcm: ByteArray? = null

    @Volatile
    private var lastSampleRate: Int = DEFAULT_SAMPLE_RATE

    @Volatile
    private var lastText: String = ""

    @Volatile
    private var lastSpeed: Float = 1.0f

    @Volatile
    private var currentState: TtsPlaybackState = TtsPlaybackState.IDLE

    fun state(): TtsPlaybackState = currentState

    fun hasReplayableAudio(): Boolean = lastPcm != null && lastPcm!!.isNotEmpty()

    fun speak(
        text: String,
        apiKey: String,
        ttsModel: String = C2Defaults.DEFAULT_TTS_MODEL,
        voiceName: String = C2Defaults.DEFAULT_LIVE_VOICE,
        speed: Float = 1.0f,
        languageCode: String = "hinglish",
    ) {
        val cleanText = normalizeSpeechText(text)
        if (cleanText.isBlank()) return

        val cleanKey = apiKey.trim()
        if (cleanKey.isEmpty()) {
            val err = TtsPlaybackError(
                category = "Missing Key",
                message = "Primary Gemini API key is required for Gemini Voice TTS.",
                sourceText = text,
            )
            emitState(TtsPlaybackState.IDLE)
            postError(err)
            return
        }

        // Stop any previous playback / pending fetch cleanly to avoid duplicates
        stop()

        if (!C2AudioCoordinator.acquirePlayback(PlaybackOwner.GEMINI_TTS, context)) {
            postError(
                TtsPlaybackError(
                    category = "Audio Conflict",
                    message = "Cannot play Gemini TTS while Gemini Live is actively using the audio channel.",
                    sourceText = text,
                ),
            )
            return
        }

        val myGen = playbackGen.incrementAndGet()
        lastText = text
        lastSpeed = speed.coerceIn(0.75f, 1.50f)
        emitState(TtsPlaybackState.LOADING)
        C2AgentEventBus.updateVoiceMeta(VoiceEngineKind.GEMINI_TTS, voiceName)
        C2RuntimeStateManager.updateGeminiTts(GeminiTtsState.LOADING, "Synthesizing ($voiceName)...")
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.THINKING,
            explanation = "Synthesizing Gemini Voice ($voiceName)...",
            isSpeaking = false,
        )

        val targetModel = ttsModel.trim().ifEmpty { C2Defaults.DEFAULT_TTS_MODEL }
        val targetVoice = voiceName.trim().ifEmpty { C2Defaults.DEFAULT_LIVE_VOICE }
        val styledPrompt = buildTtsInstructionPrompt(cleanText, languageCode)
        C2Logger.i("C2GeminiTts", "Synthesizing TTS (model=$targetModel, voice=$targetVoice, lang=$languageCode, chars=${cleanText.length})")

        val thread = Thread {
            try {
                val decoded = fetchTtsAudio(
                    gen = myGen,
                    apiKey = cleanKey,
                    primaryTtsModel = targetModel,
                    voiceName = targetVoice,
                    promptText = styledPrompt,
                )
                if (playbackGen.get() != myGen) return@Thread

                // Cache bounded current utterance ONLY (never full history)
                lastPcm = if (decoded.pcm16Mono.size <= MAX_REPLAY_CACHE_BYTES) decoded.pcm16Mono else null
                lastSampleRate = decoded.sampleRateHz

                playPcmBlocking(
                    gen = myGen,
                    pcm = decoded.pcm16Mono,
                    sampleRateHz = decoded.sampleRateHz,
                    speed = lastSpeed,
                    voiceName = targetVoice,
                )
            } catch (e: LlmHttpException) {
                if (playbackGen.get() == myGen) {
                    C2AudioCoordinator.releasePlayback(PlaybackOwner.GEMINI_TTS, context)
                    emitState(TtsPlaybackState.IDLE)
                    val safeMsg = SecretPatterns.redact(e.classification.userMessage)
                    C2RuntimeStateManager.updateGeminiTts(GeminiTtsState.ERROR, safeMsg)
                    C2AgentEventBus.updateAudioLevel(0f)
                    C2AgentEventBus.publishStatus(
                        status = C2AssistantStatus.ERROR,
                        explanation = safeMsg,
                        isSpeaking = false,
                    )
                    postError(
                        TtsPlaybackError(
                            category = e.classification.categoryLabel,
                            message = safeMsg,
                            sourceText = text,
                        ),
                    )
                }
            } catch (e: IOException) {
                if (playbackGen.get() == myGen) {
                    C2AudioCoordinator.releasePlayback(PlaybackOwner.GEMINI_TTS, context)
                    val safe = SecretPatterns.redact(e.message ?: "Network error contacting Gemini TTS.")
                    emitState(TtsPlaybackState.IDLE)
                    C2RuntimeStateManager.updateGeminiTts(GeminiTtsState.ERROR, safe)
                    C2AgentEventBus.updateAudioLevel(0f)
                    C2AgentEventBus.publishStatus(
                        status = C2AssistantStatus.ERROR,
                        explanation = safe,
                        isSpeaking = false,
                    )
                    postError(TtsPlaybackError("Network Error", safe, text))
                }
            } catch (e: Exception) {
                if (playbackGen.get() == myGen) {
                    C2AudioCoordinator.releasePlayback(PlaybackOwner.GEMINI_TTS, context)
                    val safe = SecretPatterns.redact(e.message ?: "Gemini TTS playback failed.")
                    emitState(TtsPlaybackState.IDLE)
                    C2RuntimeStateManager.updateGeminiTts(GeminiTtsState.ERROR, safe)
                    C2AgentEventBus.updateAudioLevel(0f)
                    postError(TtsPlaybackError("TTS Error", safe, text))
                }
            }
        }
        thread.name = "C2GeminiTts-$myGen"
        playbackThread = thread
        thread.start()
    }

    fun pause() {
        if (currentState != TtsPlaybackState.PLAYING) return
        paused.set(true)
        synchronized(trackLock) {
            runCatching { audioTrack?.pause() }
        }
        emitState(TtsPlaybackState.PAUSED)
        C2RuntimeStateManager.updateGeminiTts(GeminiTtsState.PAUSED, "Paused")
        C2AgentEventBus.updateAudioLevel(0f)
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.READY,
            explanation = "Gemini Voice paused.",
            isSpeaking = false,
        )
    }

    fun resume() {
        if (currentState != TtsPlaybackState.PAUSED) return
        paused.set(false)
        synchronized(trackLock) {
            runCatching { audioTrack?.play() }
        }
        emitState(TtsPlaybackState.PLAYING)
        C2RuntimeStateManager.updateGeminiTts(GeminiTtsState.SPEAKING, "Speaking...")
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.SPEAKING,
            explanation = "Resumed Gemini Voice playback...",
            isSpeaking = true,
        )
    }

    fun replay(
        apiKey: String,
        ttsModel: String,
        voiceName: String,
        speed: Float,
        languageCode: String,
    ) {
        val cached = lastPcm
        val sr = lastSampleRate
        if (cached != null && cached.isNotEmpty()) {
            stop()
            val myGen = playbackGen.incrementAndGet()
            lastSpeed = speed.coerceIn(0.75f, 1.50f)
            val thread = Thread {
                playPcmBlocking(
                    gen = myGen,
                    pcm = cached,
                    sampleRateHz = sr,
                    speed = lastSpeed,
                    voiceName = voiceName,
                )
            }
            thread.name = "C2GeminiTtsReplay-$myGen"
            playbackThread = thread
            thread.start()
        } else if (lastText.isNotBlank()) {
            speak(lastText, apiKey, ttsModel, voiceName, speed, languageCode)
        }
    }

    fun stop() {
        playbackGen.incrementAndGet()
        paused.set(false)
        runCatching { activeCall?.cancel() }
        activeCall = null
        synchronized(trackLock) {
            audioTrack?.let { tr ->
                runCatching {
                    if (tr.playState == AudioTrack.PLAYSTATE_PLAYING || tr.playState == AudioTrack.PLAYSTATE_PAUSED) {
                        tr.pause()
                        tr.flush()
                        tr.stop()
                    }
                    tr.release()
                }
            }
            audioTrack = null
        }
        C2AudioCoordinator.releasePlayback(PlaybackOwner.GEMINI_TTS, context)
        C2AgentEventBus.updateAudioLevel(0f)
        if (currentState != TtsPlaybackState.IDLE) {
            emitState(TtsPlaybackState.IDLE)
            C2RuntimeStateManager.updateGeminiTts(GeminiTtsState.READY, "Ready")
        }
    }

    fun clearReplayCache() {
        lastPcm = null
        lastText = ""
    }

    fun release() {
        stop()
        clearReplayCache()
        C2AudioCoordinator.unregisterTtsStopper(coordinatorStopper)
    }

    private fun fetchTtsAudio(
        gen: Int,
        apiKey: String,
        primaryTtsModel: String,
        voiceName: String,
        promptText: String,
    ): DecodedTtsAudio {
        val candidates = buildList {
            add(primaryTtsModel)
            C2Defaults.TTS_FALLBACK_CANDIDATES.forEach { if (it !in this) add(it) }
            if (C2Defaults.FALLBACK_TTS_MODEL !in this) add(C2Defaults.FALLBACK_TTS_MODEL)
        }

        var lastHttpErr: LlmHttpException? = null
        for ((idx, model) in candidates.withIndex()) {
            if (playbackGen.get() != gen) throw IOException("TTS cancelled.")
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
            val bodyJson = buildTtsRequestJson(promptText, voiceName)
            val req = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .post(bodyJson.toRequestBody("application/json".toMediaType()))
                .build()

            val call = httpClient.newCall(req)
            activeCall = call
            call.execute().use { resp ->
                activeCall = null
                val raw = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    return parseTtsResponseAudio(raw)
                        ?: throw IllegalStateException("Gemini TTS returned no audio data for '$model'.")
                }
                val classified = LlmClient.classifyHttpError(
                    statusCode = resp.code,
                    rawBody = raw,
                    retryAfterHeader = resp.header("Retry-After"),
                    requestedModel = model,
                )
                lastHttpErr = LlmHttpException(classified)
                // Only fall back to secondary official TTS model on explicit 404 or model quota=0
                val canTryAltModel = idx < candidates.lastIndex && classified.shouldTryFallbackModel
                if (!canTryAltModel) {
                    throw lastHttpErr!!
                }
            }
        }
        throw (lastHttpErr ?: IllegalStateException("Gemini TTS synthesis failed."))
    }

    private fun playPcmBlocking(
        gen: Int,
        pcm: ByteArray,
        sampleRateHz: Int,
        speed: Float,
        voiceName: String,
    ) {
        if (pcm.isEmpty() || playbackGen.get() != gen) return
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRateHz,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(16384)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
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
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && kotlin.math.abs(speed - 1.0f) > 0.02f) {
            runCatching {
                track.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.75f, 1.50f))
            }
        }

        synchronized(trackLock) {
            if (playbackGen.get() != gen) {
                runCatching { track.release() }
                return
            }
            audioTrack = track
            runCatching { track.play() }
        }
        C2Logger.markWakeStartFirstAudio("GeminiTTS")

        emitState(TtsPlaybackState.PLAYING)
        C2RuntimeStateManager.updateGeminiTts(GeminiTtsState.SPEAKING, "Speaking ($voiceName)")
        C2AgentEventBus.publishStatus(
            status = C2AssistantStatus.SPEAKING,
            explanation = "Speaking with Gemini Voice ($voiceName)...",
            isSpeaking = true,
        )

        val chunkSize = 4096
        var offset = 0
        try {
            while (offset < pcm.size && playbackGen.get() == gen) {
                while (paused.get() && playbackGen.get() == gen) {
                    Thread.sleep(60L)
                }
                if (playbackGen.get() != gen) break

                val tr = synchronized(trackLock) { audioTrack } ?: break
                val len = (pcm.size - offset).coerceAtMost(chunkSize)
                // Write outside trackLock so Main thread pause()/stop() NEVER stalls on hardware buffer
                val written = runCatching { tr.write(pcm, offset, len) }.getOrDefault(-1)
                if (written <= 0) break

                val rms = computePcm16Rms(pcm, offset, written)
                C2AgentEventBus.updateAudioLevel(rms)
                offset += written
            }
        } finally {
            C2AudioCoordinator.releasePlayback(PlaybackOwner.GEMINI_TTS, context)
            synchronized(trackLock) {
                if (audioTrack === track) {
                    runCatching {
                        track.stop()
                        track.release()
                    }
                    audioTrack = null
                } else {
                    runCatching { track.release() }
                }
            }
            C2AgentEventBus.updateAudioLevel(0f)
            if (playbackGen.get() == gen) {
                emitState(TtsPlaybackState.IDLE)
                C2RuntimeStateManager.updateGeminiTts(GeminiTtsState.READY, "Ready")
                C2AgentEventBus.publishStatus(
                    status = C2AssistantStatus.COMPLETED,
                    explanation = "Your task is complete.",
                    isSpeaking = false,
                    isBusy = false,
                )
            }
        }
    }

    private fun emitState(state: TtsPlaybackState) {
        currentState = state
        mainHandler.post { onStateChanged(state) }
    }

    private fun postError(err: TtsPlaybackError) {
        mainHandler.post { onError(err) }
    }

    companion object {
        const val DEFAULT_SAMPLE_RATE = 24_000
        private const val MAX_REPLAY_CACHE_BYTES = 2 * 1024 * 1024 // 2 MB cap on 2 GB RAM devices
        private val json = Json { ignoreUnknownKeys = true }

        fun normalizeSpeechText(rawText: String): String {
            if (rawText.isBlank()) return ""
            return rawText
                .replace(Regex("""```[\s\S]*?```"""), " ")
                .replace(Regex("""`([^`]+)`"""), "$1")
                .replace(Regex("""\[MEMORY:[^\]]*]""", RegexOption.IGNORE_CASE), "")
                .replace(Regex("""\[([^\]]+)]\([^)]+\)"""), "$1")
                .replace(Regex("""https?://\S+"""), "")
                .replace(Regex("""[*_~#]+"""), "")
                .replace(Regex("""^\[[^\]]+]\s*""", RegexOption.MULTILINE), "")
                .replace(Regex("""\s+"""), " ")
                .trim()
                .take(1400)
        }

        internal fun buildTtsInstructionPrompt(cleanText: String, languageCode: String): String {
            val langHint = when (languageCode.lowercase()) {
                "hi" -> "Speak naturally in Hindi."
                "en" -> "Speak naturally in clear conversational English."
                else -> "Speak naturally in expressive Hinglish / Indian English."
            }
            return "Read the following assistant reply aloud naturally without adding extra commentary. $langHint\n\n$cleanText"
        }

        fun buildTtsRequestJson(text: String, voiceName: String): String {
            val payload = buildJsonObject {
                put("contents", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("parts", buildJsonArray {
                            add(buildJsonObject { put("text", text) })
                        })
                    })
                })
                put("generationConfig", buildJsonObject {
                    put("responseModalities", buildJsonArray {
                        add(kotlinx.serialization.json.JsonPrimitive("AUDIO"))
                    })
                    put("speechConfig", buildJsonObject {
                        put("voiceConfig", buildJsonObject {
                            put("prebuiltVoiceConfig", buildJsonObject {
                                put("voiceName", voiceName.ifBlank { C2Defaults.DEFAULT_LIVE_VOICE })
                            })
                        })
                    })
                })
            }
            return payload.toString()
        }

        fun parseTtsResponseAudio(rawBody: String): DecodedTtsAudio? {
            return runCatching {
                val root = json.parseToJsonElement(rawBody).jsonObject
                val parts = root["candidates"]?.jsonArray
                    ?.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray
                    ?: return null

                for (part in parts) {
                    val inline = part.jsonObject["inlineData"]?.jsonObject ?: continue
                    val b64 = inline["data"]?.jsonPrimitive?.contentOrNull ?: continue
                    val mime = inline["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val decodedBytes = decodeBase64Flexible(b64)
                    if (decodedBytes.isEmpty()) continue
                    return stripWavHeaderIfNeeded(decodedBytes, parseRateFromMime(mime))
                }
                null
            }.getOrNull()
        }

        internal fun stripWavHeaderIfNeeded(bytes: ByteArray, fallbackRate: Int): DecodedTtsAudio {
            if (bytes.size > 44 &&
                bytes[0] == 'R'.code.toByte() &&
                bytes[1] == 'I'.code.toByte() &&
                bytes[2] == 'F'.code.toByte() &&
                bytes[3] == 'F'.code.toByte()
            ) {
                val sr = ((bytes[24].toInt() and 0xFF)) or
                    ((bytes[25].toInt() and 0xFF) shl 8) or
                    ((bytes[26].toInt() and 0xFF) shl 16) or
                    ((bytes[27].toInt() and 0xFF) shl 24)
                val safeRate = if (sr in 8000..48000) sr else fallbackRate
                return DecodedTtsAudio(
                    pcm16Mono = bytes.copyOfRange(44, bytes.size),
                    sampleRateHz = safeRate,
                )
            }
            return DecodedTtsAudio(pcm16Mono = bytes, sampleRateHz = fallbackRate)
        }

        internal fun parseRateFromMime(mimeType: String): Int {
            val match = Regex("""rate\s*=\s*(\d+)""", RegexOption.IGNORE_CASE).find(mimeType)
            return match?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it in 8000..48000 }
                ?: DEFAULT_SAMPLE_RATE
        }

        private fun decodeBase64Flexible(b64: String): ByteArray {
            return runCatching {
                java.util.Base64.getMimeDecoder().decode(b64.trim())
            }.getOrElse {
                runCatching {
                    Base64.decode(b64, Base64.DEFAULT)
                }.getOrDefault(ByteArray(0))
            }
        }

        internal fun computePcm16Rms(buf: ByteArray, offset: Int, len: Int): Float {
            if (len < 2) return 0f
            var sumSq = 0.0
            var samples = 0
            var i = offset
            while (i + 1 < offset + len) {
                val lo = buf[i].toInt() and 0xFF
                val hi = buf[i + 1].toInt()
                val sample = ((hi shl 8) or lo).toShort().toDouble()
                sumSq += sample * sample
                samples++
                i += 2
            }
            if (samples == 0) return 0f
            val rms = sqrt(sumSq / samples) / 14000.0
            return rms.toFloat().coerceIn(0f, 1f)
        }
    }
}
