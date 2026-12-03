package com.c2.companion.voice

import com.c2.companion.accessibility.SecretPatterns
import com.c2.companion.logging.C2Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class LiveMicStatus(val label: String) {
    READY("Ready"),
    CAPTURING("Capturing"),
    MUTED("Muted"),
    ERROR("Error"),
}

enum class LiveWebSocketStatus(val label: String) {
    DISCONNECTED("Disconnected"),
    CONNECTING("Connecting"),
    CONNECTED("Connected"),
}

enum class LiveSessionStatus(val label: String) {
    IDLE("Idle"),
    INITIALIZING("Initializing"),
    READY("Ready"),
    ERROR("Error"),
}

enum class LiveAudioInputStatus(val label: String) {
    IDLE("Idle"),
    NO_DATA("No Data"),
    SENDING("Sending"),
}

enum class LiveAudioOutputStatus(val label: String) {
    IDLE("Idle"),
    NO_RESPONSE("No Response"),
    RECEIVING("Receiving"),
    PLAYING("Playing"),
}

data class LiveDiagnosticEvent(
    val id: Long,
    val timestampMs: Long,
    val tag: String,
    val detail: String,
    val isError: Boolean = false,
) {
    fun formatLine(): String {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(timestampMs))
        return if (detail.isBlank()) "$time $tag" else "$time $tag — $detail"
    }
}

data class LiveDiagnosticsSnapshot(
    val micStatus: LiveMicStatus = LiveMicStatus.READY,
    val wsStatus: LiveWebSocketStatus = LiveWebSocketStatus.DISCONNECTED,
    val sessionStatus: LiveSessionStatus = LiveSessionStatus.IDLE,
    val audioInputStatus: LiveAudioInputStatus = LiveAudioInputStatus.IDLE,
    val audioOutputStatus: LiveAudioOutputStatus = LiveAudioOutputStatus.IDLE,
    val activeModel: String = "",
    val framesCaptured: Long = 0L,
    val nonZeroFrames: Long = 0L,
    val framesSent: Long = 0L,
    val outputAudioChunks: Long = 0L,
    val outputAudioBytes: Long = 0L,
    val lastCloseCode: Int? = null,
    val lastErrorDetail: String? = null,
    val events: List<LiveDiagnosticEvent> = emptyList(),
)

/**
 * Independent 5-stage diagnostic telemetry & milestone tracker for Gemini Live Audio-to-Audio.
 * Guarantees UI never conflates hardware Mic capture with an actually completed WebSocket+Gemini Live handshake,
 * and never logs API keys, authorization headers, or raw user secrets.
 */
object LiveDiagnosticTracker {
    private const val MAX_EVENTS = 120
    private val lock = Any()
    private val seq = AtomicLong(0L)
    private val ring = ArrayDeque<LiveDiagnosticEvent>(MAX_EVENTS + 4)

    private val _snapshot = MutableStateFlow(LiveDiagnosticsSnapshot())
    val snapshot: StateFlow<LiveDiagnosticsSnapshot> = _snapshot.asStateFlow()

    fun beginSession(model: String) {
        synchronized(lock) {
            ring.clear()
        }
        _snapshot.value = LiveDiagnosticsSnapshot(
            micStatus = LiveMicStatus.READY,
            wsStatus = LiveWebSocketStatus.DISCONNECTED,
            sessionStatus = LiveSessionStatus.INITIALIZING,
            audioInputStatus = LiveAudioInputStatus.NO_DATA,
            audioOutputStatus = LiveAudioOutputStatus.NO_RESPONSE,
            activeModel = model.removePrefix("models/"),
        )
        recordEvent("[Live] Initializing", "model=${model.removePrefix("models/")}")
    }

    fun markPermissionGranted() {
        updateStatuses { it.copy(micStatus = LiveMicStatus.READY) }
        recordEvent("[Mic] Permission Granted", "RECORD_AUDIO active")
    }

    fun markWebSocketConnecting(model: String) {
        updateStatuses {
            it.copy(
                wsStatus = LiveWebSocketStatus.CONNECTING,
                sessionStatus = LiveSessionStatus.INITIALIZING,
                activeModel = model.removePrefix("models/"),
            )
        }
        recordEvent("[Live] WebSocket Connecting", "endpoint=v1beta.BidiGenerateContent model=${model.removePrefix("models/")}")
    }

    fun markWebSocketConnected(protocol: String = "wss") {
        updateStatuses { it.copy(wsStatus = LiveWebSocketStatus.CONNECTED) }
        recordEvent("[Live] WebSocket Connected", "transport=$protocol")
    }

    fun markSetupSent(model: String, minimal: Boolean) {
        recordEvent(
            "[Live] Setup Sent",
            "model=${model.removePrefix("models/")} schema=${if (minimal) "minimal-compat" else "full-transcribe-compress"}",
        )
    }

    fun markSetupComplete(model: String, frameEncoding: String) {
        updateStatuses {
            it.copy(
                wsStatus = LiveWebSocketStatus.CONNECTED,
                sessionStatus = LiveSessionStatus.READY,
                activeModel = model.removePrefix("models/"),
                lastErrorDetail = null,
            )
        }
        recordEvent("[Live] Setup Complete", "model=${model.removePrefix("models/")} frame=$frameEncoding")
    }

    fun markAudioCaptureStarted(sampleRateHz: Int, audioSourceName: String, hasAec: Boolean) {
        updateStatuses { it.copy(micStatus = LiveMicStatus.CAPTURING) }
        recordEvent("[Mic] Audio Capture Started", "${sampleRateHz}Hz PCM16 mono source=$audioSourceName aec=$hasAec")
    }

    fun recordCapturedFrame(nonZero: Boolean, rmsLevel: Float, isFirstCapture: Boolean) {
        _snapshot.update { cur ->
            cur.copy(
                framesCaptured = cur.framesCaptured + 1L,
                nonZeroFrames = cur.nonZeroFrames + if (nonZero) 1L else 0L,
            )
        }
        if (isFirstCapture) {
            recordEvent(
                "[Mic] Audio Frames Captured",
                "first=${if (nonZero) "non-zero" else "silence"} rms=${"%.4f".format(Locale.US, rmsLevel)}",
            )
        }
    }

    fun recordSentFrame(bytesLen: Int, isFirstSend: Boolean) {
        _snapshot.update { cur ->
            cur.copy(
                framesSent = cur.framesSent + 1L,
                audioInputStatus = LiveAudioInputStatus.SENDING,
            )
        }
        if (isFirstSend) {
            recordEvent("[Mic] Audio Frames Sent", "payload=${bytesLen}B PCM16->Base64 realtimeInput")
        }
    }

    fun markMicMuted(muted: Boolean) {
        updateStatuses { cur ->
            cur.copy(
                micStatus = if (muted) LiveMicStatus.MUTED else LiveMicStatus.CAPTURING,
                audioInputStatus = if (muted) LiveAudioInputStatus.NO_DATA else cur.audioInputStatus,
            )
        }
        recordEvent(
            if (muted) "[Mic] Audio Input Paused (Muted)" else "[Mic] Audio Input Resumed",
            "",
        )
    }

    fun recordInputTranscription(chars: Int) {
        recordEvent("[Gemini] Input Transcription Received", "chars=$chars")
    }

    fun recordServerResponse(detail: String) {
        recordEvent("[Gemini] Server Response Received", detail)
    }

    fun recordOutputAudioChunk(bytesLen: Int, sampleRateHz: Int, isFirstChunk: Boolean) {
        _snapshot.update { cur ->
            cur.copy(
                outputAudioChunks = cur.outputAudioChunks + 1L,
                outputAudioBytes = cur.outputAudioBytes + bytesLen.toLong(),
                audioOutputStatus = if (cur.audioOutputStatus == LiveAudioOutputStatus.PLAYING) {
                    LiveAudioOutputStatus.PLAYING
                } else {
                    LiveAudioOutputStatus.RECEIVING
                },
            )
        }
        if (isFirstChunk) {
            recordEvent("[Gemini] Output Audio Received", "first=${bytesLen}B sampleRate=${sampleRateHz}Hz PCM16")
        }
    }

    fun markAudioPlaybackStarted(sampleRateHz: Int) {
        updateStatuses { it.copy(audioOutputStatus = LiveAudioOutputStatus.PLAYING) }
        recordEvent("[Android] Audio Playback Started", "AudioTrack ${sampleRateHz}Hz PCM16 mono")
    }

    fun markPlaybackIdle() {
        updateStatuses { cur ->
            if (cur.wsStatus == LiveWebSocketStatus.CONNECTED) {
                cur.copy(audioOutputStatus = LiveAudioOutputStatus.RECEIVING)
            } else {
                cur
            }
        }
    }

    fun markConnectionFailed(detail: String, code: Int? = null, isMicError: Boolean = false) {
        val redacted = SecretPatterns.redact(detail)
        updateStatuses { cur ->
            cur.copy(
                micStatus = if (isMicError) LiveMicStatus.ERROR else LiveMicStatus.READY,
                wsStatus = LiveWebSocketStatus.DISCONNECTED,
                sessionStatus = LiveSessionStatus.ERROR,
                audioInputStatus = LiveAudioInputStatus.IDLE,
                audioOutputStatus = LiveAudioOutputStatus.IDLE,
                lastCloseCode = code ?: cur.lastCloseCode,
                lastErrorDetail = redacted,
            )
        }
        val extra = buildString {
            if (code != null) append("code=$code ")
            append(redacted)
        }.trim()
        recordEvent("[Live] Connection Failed", extra, isError = true)
    }

    fun markDisconnected(reason: String, code: Int? = null) {
        val redacted = SecretPatterns.redact(reason)
        updateStatuses { cur ->
            cur.copy(
                micStatus = LiveMicStatus.READY,
                wsStatus = LiveWebSocketStatus.DISCONNECTED,
                sessionStatus = LiveSessionStatus.IDLE,
                audioInputStatus = LiveAudioInputStatus.IDLE,
                audioOutputStatus = LiveAudioOutputStatus.IDLE,
                lastCloseCode = code ?: cur.lastCloseCode,
            )
        }
        recordEvent("[Live] Session Ended", redacted)
    }

    fun recordWarning(tag: String, detail: String) {
        recordEvent(tag, detail, isError = true)
    }

    private fun updateStatuses(transform: (LiveDiagnosticsSnapshot) -> LiveDiagnosticsSnapshot) {
        _snapshot.update(transform)
    }

    private fun recordEvent(tag: String, rawDetail: String, isError: Boolean = false) {
        val safeDetail = SecretPatterns.redact(rawDetail)
            .replace(Regex("""key=[^\s&]+""", RegexOption.IGNORE_CASE), "key=[REDACTED]")
            .take(260)
        val ev = LiveDiagnosticEvent(
            id = seq.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            tag = tag,
            detail = safeDetail,
            isError = isError,
        )
        if (isError) {
            C2Logger.w("C2LiveDiag", "$tag $safeDetail".trim())
        } else {
            C2Logger.i("C2LiveDiag", "$tag $safeDetail".trim())
        }
        val listCopy = synchronized(lock) {
            while (ring.size >= MAX_EVENTS) {
                ring.removeFirst()
            }
            ring.addLast(ev)
            ring.toList()
        }
        _snapshot.update { it.copy(events = listCopy) }
    }

    fun exportDiagnosticsText(): String {
        val snap = _snapshot.value
        return buildString {
            appendLine("=== C2 Gemini Live Audio Diagnostics ===")
            appendLine("Model: ${snap.activeModel.ifBlank { "none" }}")
            appendLine("Microphone: ${snap.micStatus.label}")
            appendLine("WebSocket: ${snap.wsStatus.label}")
            appendLine("Gemini Session: ${snap.sessionStatus.label}")
            appendLine("Audio Input: ${snap.audioInputStatus.label} (captured=${snap.framesCaptured}, nonZero=${snap.nonZeroFrames}, sent=${snap.framesSent})")
            appendLine("Audio Output: ${snap.audioOutputStatus.label} (chunks=${snap.outputAudioChunks}, bytes=${snap.outputAudioBytes})")
            snap.lastCloseCode?.let { appendLine("Last WS Close Code: $it") }
            snap.lastErrorDetail?.let { appendLine("Last Error: ${SecretPatterns.redact(it)}") }
            appendLine("--- Events (${snap.events.size}) ---")
            if (snap.events.isEmpty()) {
                appendLine("(No diagnostic events recorded yet)")
            } else {
                snap.events.forEach { appendLine(it.formatLine()) }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
        }
        _snapshot.value = LiveDiagnosticsSnapshot()
    }

    fun hasNonZeroPcm16(pcm16: ByteArray, lengthBytes: Int = pcm16.size): Boolean {
        val len = lengthBytes.coerceAtMost(pcm16.size)
        var i = 0
        while (i + 1 < len) {
            val lo = pcm16[i].toInt() and 0xFF
            val hi = pcm16[i + 1].toInt()
            val sample = (hi shl 8) or lo
            if (sample != 0) return true
            i += 2
        }
        return false
    }
}
