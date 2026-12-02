package com.c2.companion.logging

import android.os.SystemClock
import android.util.Log
import com.c2.companion.accessibility.SecretPatterns
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class C2LogLevel(val shortTag: String) {
    DEBUG("D"),
    INFO("I"),
    WARN("W"),
    ERROR("E"),
}

data class C2LogEntry(
    val id: Long,
    val timestampMs: Long,
    val level: C2LogLevel,
    val tag: String,
    val message: String,
) {
    fun formatLine(): String {
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(timestampMs))
        return "$time [${level.shortTag}] $tag: $message"
    }
}

/**
 * Unified Rox-inspired diagnostic & audit logging system for C2:
 * - Emits structured tags (`C2VoiceLive`, `C2VoiceTts`, `C2WakeWordService`, `C2AudioCoord`,
 *   `C2VoiceService`, `C2GeminiApi`, `C2Accessibility`) to Android Logcat AND an in-app bounded
 *   250-entry ring buffer safe for 2 GB RAM devices.
 * - Redacts API keys, Bearer tokens, and OTP digits cleanly via [SecretPatterns.redact].
 * - Tracks `[WakeStart] ms=...` latency from wake phrase detection to first Gemini audio frame,
 *   matching Rox Assistant's WakeWordService latency telemetry.
 */
object C2Logger {
    private const val MAX_ENTRIES = 250
    private val lock = Any()
    private val ring = ArrayDeque<C2LogEntry>(MAX_ENTRIES + 4)
    private val seq = AtomicLong(0L)
    private val pendingWakeTriggerElapsedMs = AtomicLong(-1L)

    private val _entries = MutableStateFlow<List<C2LogEntry>>(emptyList())
    val entries: StateFlow<List<C2LogEntry>> = _entries.asStateFlow()

    fun d(tag: String, message: String) = record(C2LogLevel.DEBUG, tag, message)
    fun i(tag: String, message: String) = record(C2LogLevel.INFO, tag, message)
    fun w(tag: String, message: String) = record(C2LogLevel.WARN, tag, message)
    fun e(tag: String, message: String, throwable: Throwable? = null) {
        val full = if (throwable != null) "$message (${throwable.javaClass.simpleName}: ${throwable.message})" else message
        record(C2LogLevel.ERROR, tag, full)
    }

    private fun monotonicNowMs(): Long {
        val elapsed = runCatching { SystemClock.elapsedRealtime() }.getOrDefault(0L)
        return if (elapsed > 0L) elapsed else System.currentTimeMillis()
    }

    /**
     * Marks the monotonic timestamp when Wake Word matched ("Hey C2" / "Wake up C2").
     */
    fun markWakeTriggered(phrase: String = "Hey C2") {
        pendingWakeTriggerElapsedMs.set(monotonicNowMs())
        i("C2WakeWordService", "Detected wake phrase='$phrase' -> starting conversation session")
    }

    /**
     * Logs `[WakeStart] ms=<elapsed>` when the first Live/TTS audio frame or mic stream starts,
     * mirroring Rox Assistant's `logWakeStartIfPending`.
     */
    fun markWakeStartFirstAudio(pipeline: String): Long? {
        val startedAt = pendingWakeTriggerElapsedMs.getAndSet(-1L)
        if (startedAt <= 0L) return null
        val elapsedMs = (monotonicNowMs() - startedAt).coerceAtLeast(0L)
        i("C2WakeWordService", "[WakeStart] ms=$elapsedMs pipeline=$pipeline")
        return elapsedMs
    }

    private fun record(level: C2LogLevel, tag: String, rawMessage: String) {
        val safeTag = tag.take(32).ifBlank { "C2" }
        val safeMsg = SecretPatterns.redact(rawMessage).take(400)

        runCatching {
            when (level) {
                C2LogLevel.DEBUG -> Log.d(safeTag, safeMsg)
                C2LogLevel.INFO -> Log.i(safeTag, safeMsg)
                C2LogLevel.WARN -> Log.w(safeTag, safeMsg)
                C2LogLevel.ERROR -> Log.e(safeTag, safeMsg)
            }
        }

        val entry = C2LogEntry(
            id = seq.incrementAndGet(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            tag = safeTag,
            message = safeMsg,
        )
        synchronized(lock) {
            while (ring.size >= MAX_ENTRIES) {
                ring.removeFirst()
            }
            ring.addLast(entry)
            _entries.value = ring.toList()
        }
    }

    fun exportPlainText(limit: Int = MAX_ENTRIES): String {
        val snapshot = synchronized(lock) { ring.takeLast(limit) }
        if (snapshot.isEmpty()) return "(No logs recorded yet)"
        return snapshot.joinToString("\n") { it.formatLine() }
    }

    fun clear() {
        synchronized(lock) {
            ring.clear()
            _entries.value = emptyList()
        }
    }
}
