package com.c2.companion.accessibility

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * On-demand ML Kit OCR fallback. Created per-call and closed immediately so
 * no continuous ML pipeline occupies 2 GB RAM budgets when idle.
 */
object OcrFallback {
    suspend fun recognizeText(
        bitmap: Bitmap,
        recycleBitmapAfter: Boolean = false,
    ): String = suspendCancellableCoroutine { cont ->
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val finished = AtomicBoolean(false)

        fun cleanup() {
            runCatching { recognizer.close() }
            if (recycleBitmapAfter && !bitmap.isRecycled) {
                runCatching { bitmap.recycle() }
            }
        }

        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            recognizer.process(image)
                .addOnSuccessListener { visionText ->
                    if (finished.compareAndSet(false, true)) {
                        val text = visionText.text.trim()
                        cleanup()
                        if (cont.isActive) cont.resume(text)
                    }
                }
                .addOnFailureListener { e ->
                    if (finished.compareAndSet(false, true)) {
                        cleanup()
                        if (cont.isActive) cont.resume("OCR_ERROR: ${e.message ?: "unknown"}")
                    }
                }
                .addOnCanceledListener {
                    if (finished.compareAndSet(false, true)) {
                        cleanup()
                        if (cont.isActive) cont.resume("OCR_CANCELLED")
                    }
                }
        } catch (e: Throwable) {
            if (finished.compareAndSet(false, true)) {
                cleanup()
                if (cont.isActive) cont.resume("OCR_ERROR: ${e.message ?: "init failure"}")
            }
        }

        cont.invokeOnCancellation {
            if (finished.compareAndSet(false, true)) {
                cleanup()
            }
        }
    }
}
