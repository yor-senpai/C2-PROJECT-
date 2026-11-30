package com.c2.companion.accessibility

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * On-demand ML Kit OCR fallback. Never kept running continuously; called only
 * when the Accessibility Tree has insufficient text, and recycles bitmaps promptly.
 */
object OcrFallback {
    suspend fun recognizeText(bitmap: Bitmap): String = suspendCancellableCoroutine { cont ->
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val image = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(image)
            .addOnSuccessListener { visionText ->
                recognizer.close()
                if (cont.isActive) cont.resume(visionText.text.trim())
            }
            .addOnFailureListener { e ->
                recognizer.close()
                if (cont.isActive) cont.resume("OCR_ERROR: ${e.message ?: "unknown"}")
            }
        cont.invokeOnCancellation {
            runCatching { recognizer.close() }
        }
    }
}
