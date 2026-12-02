package com.c2.companion.voice

import android.content.Context
import com.c2.companion.logging.C2Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipInputStream

enum class WakeWordDownloadPhase {
    IDLE,
    DOWNLOADING,
    EXTRACTING,
    READY,
    ERROR,
}

data class WakeWordDownloadStatus(
    val phase: WakeWordDownloadPhase = WakeWordDownloadPhase.IDLE,
    val progressPercent: Int = 0,
    val detail: String = "",
    val modelReady: Boolean = false,
)

/**
 * On-demand offline Vosk model downloader & validator ported cleanly from Rox Assistant's
 * `WakeWordManager` architecture:
 * - Downloads `vosk-model-small-en-in-0.4.zip` (with `vosk-model-small-en-us-0.15.zip` fallback)
 *   into private `filesDir/wakeword/` ONLY when requested by the user (~40 MB).
 * - Atomic `.part` download -> safe ZipInputStream extraction (path-traversal guarded) ->
 *   validates `am/final.mdl` or `conf` / `graph` folders before reporting model ready.
 */
object C2WakeWordModelManager {
    private const val TAG = "C2WakeWordManager"
    private const val WAKEWORD_DIR_NAME = "wakeword"
    private const val TEMP_ARCHIVE_NAME = "wakeword_model.zip.part"
    private const val EXPECTED_ARCHIVE_BYTES = 41_943_040L
    private const val CONNECT_TIMEOUT_MS = 30_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 6

    const val PRIMARY_MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
    const val FALLBACK_MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"

    private val downloading = AtomicBoolean(false)

    private val _status = MutableStateFlow(WakeWordDownloadStatus())
    val status: StateFlow<WakeWordDownloadStatus> = _status.asStateFlow()

    fun getWakeWordDir(context: Context): File = File(context.applicationContext.filesDir, WAKEWORD_DIR_NAME)

    fun resolveModelDir(context: Context): File? {
        val root = getWakeWordDir(context)
        if (!root.exists() || !root.isDirectory) return null
        if (hasValidVoskModelFolders(root)) return root
        return root.listFiles()?.firstOrNull { it.isDirectory && hasValidVoskModelFolders(it) }
    }

    fun isModelReady(context: Context): Boolean = resolveModelDir(context) != null

    fun refreshStatus(context: Context) {
        val ready = isModelReady(context)
        if (!downloading.get()) {
            _status.value = WakeWordDownloadStatus(
                phase = if (ready) WakeWordDownloadPhase.READY else WakeWordDownloadPhase.IDLE,
                progressPercent = if (ready) 100 else 0,
                detail = if (ready) "Offline Vosk wake-word model ready" else "Using built-in VAD (or download Vosk model)",
                modelReady = ready,
            )
        }
    }

    fun deleteModel(context: Context): Boolean {
        if (downloading.get()) return false
        val ok = safeDeleteRecursively(getWakeWordDir(context))
        refreshStatus(context)
        C2Logger.i(TAG, "Deleted offline Vosk wake-word model (ok=$ok)")
        return ok
    }

    suspend fun downloadAndInstallModel(context: Context): Result<File> = withContext(Dispatchers.IO) {
        resolveModelDir(context)?.let { existing ->
            refreshStatus(context)
            return@withContext Result.success(existing)
        }
        if (!downloading.compareAndSet(false, true)) {
            return@withContext Result.failure(IllegalStateException("Wake-word model download already in progress."))
        }

        val wakeDir = getWakeWordDir(context)
        val partFile = File(wakeDir, TEMP_ARCHIVE_NAME)
        try {
            if (!wakeDir.exists() && !wakeDir.mkdirs()) {
                throw IllegalStateException("Could not create model directory: ${wakeDir.absolutePath}")
            }

            val urls = listOf(PRIMARY_MODEL_URL, FALLBACK_MODEL_URL)
            var lastErr: Throwable? = null
            for ((idx, url) in urls.withIndex()) {
                try {
                    C2Logger.i(TAG, "Wake word model attempt ${idx + 1}: $url")
                    emitProgress(WakeWordDownloadPhase.DOWNLOADING, 0, "Downloading offline voice model (${idx + 1}/2)...", false)
                    downloadArchive(url, partFile)
                    emitProgress(WakeWordDownloadPhase.EXTRACTING, 92, "Extracting Vosk speech model...", false)
                    extractZipArchive(partFile, wakeDir)
                    val resolved = resolveModelDir(context)
                        ?: throw IllegalStateException("Model files missing after extraction.")
                    safeDelete(partFile)
                    emitProgress(WakeWordDownloadPhase.READY, 100, "Offline Vosk wake-word model ready", true)
                    C2Logger.i(TAG, "Vosk wake-word model ready at ${resolved.name}")
                    return@withContext Result.success(resolved)
                } catch (t: Throwable) {
                    lastErr = t
                    C2Logger.w(TAG, "Download attempt ${idx + 1} failed: ${t.message}")
                    safeDelete(partFile)
                }
            }
            val friendly = mapFriendlyError(lastErr)
            emitProgress(WakeWordDownloadPhase.ERROR, 0, friendly, false)
            Result.failure(IllegalStateException(friendly, lastErr))
        } finally {
            safeDelete(partFile)
            downloading.set(false)
        }
    }

    private fun emitProgress(phase: WakeWordDownloadPhase, pct: Int, detail: String, ready: Boolean) {
        _status.value = WakeWordDownloadStatus(
            phase = phase,
            progressPercent = pct.coerceIn(0, 100),
            detail = detail,
            modelReady = ready,
        )
    }

    private fun downloadArchive(urlString: String, outFile: File) {
        var currentUrl = urlString
        var conn: HttpURLConnection? = null
        try {
            for (hop in 0..MAX_REDIRECTS) {
                val c = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    setRequestProperty("User-Agent", "C2AndroidApp/5.2")
                }
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location").orEmpty()
                    c.disconnect()
                    if (loc.isBlank()) throw IllegalStateException("Redirect with empty Location")
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    continue
                }
                if (code !in 200..299) {
                    c.disconnect()
                    throw IllegalStateException("HTTP $code downloading model")
                }
                conn = c
                break
            }
            val activeConn = conn ?: throw IllegalStateException("Too many redirects downloading model")
            val totalBytes = activeConn.contentLengthLong.takeIf { it > 0L } ?: EXPECTED_ARCHIVE_BYTES
            var downloaded = 0L
            var lastPct = -1
            BufferedInputStream(activeConn.inputStream, 16 * 1024).use { input ->
                FileOutputStream(outFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        val pct = ((downloaded * 90L) / totalBytes).toInt().coerceIn(1, 90)
                        if (pct != lastPct) {
                            lastPct = pct
                            val mbDone = "%.1f".format(downloaded / (1024f * 1024f))
                            emitProgress(WakeWordDownloadPhase.DOWNLOADING, pct, "Downloading model ($mbDone MB)...", false)
                        }
                    }
                    output.flush()
                }
            }
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractZipArchive(zipFile: File, destDir: File) {
        val canonicalDest = destDir.canonicalPath + File.separator
        ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 16 * 1024)).use { zis ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val entry = zis.nextEntry ?: break
                val outTarget = File(destDir, entry.name)
                if (!outTarget.canonicalPath.startsWith(canonicalDest)) {
                    throw SecurityException("Blocked unsafe zip entry path: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outTarget.mkdirs()
                } else {
                    outTarget.parentFile?.mkdirs()
                    FileOutputStream(outTarget).use { fos ->
                        while (true) {
                            val r = zis.read(buf)
                            if (r <= 0) break
                            fos.write(buf, 0, r)
                        }
                    }
                }
                zis.closeEntry()
            }
        }
    }

    fun hasValidVoskModelFolders(dir: File): Boolean {
        if (!dir.exists() || !dir.isDirectory) return false
        val am = File(dir, "am")
        val conf = File(dir, "conf")
        val graph = File(dir, "graph")
        return hasNonEmptyFiles(am) && (hasNonEmptyFiles(conf) || hasNonEmptyFiles(graph))
    }

    private fun hasNonEmptyFiles(dir: File): Boolean {
        if (!dir.exists() || !dir.isDirectory) return false
        return dir.listFiles()?.any { (it.isFile && it.length() > 0L) || (it.isDirectory && hasNonEmptyFiles(it)) } == true
    }

    private fun safeDelete(file: File) {
        runCatching { if (file.exists()) file.delete() }
    }

    private fun safeDeleteRecursively(file: File): Boolean {
        return runCatching { if (file.exists()) file.deleteRecursively() else true }.getOrDefault(false)
    }

    private fun mapFriendlyError(t: Throwable?): String {
        val msg = t?.message.orEmpty()
        return when {
            msg.contains("UnknownHost", ignoreCase = true) || msg.contains("Connect", ignoreCase = true) ->
                "Network error downloading offline wake model. Check your internet connection."
            msg.contains("Space", ignoreCase = true) ->
                "Not enough storage space (~50 MB needed for offline wake-word model)."
            else -> msg.ifBlank { "Failed to download offline Vosk wake-word model." }
        }
    }
}
