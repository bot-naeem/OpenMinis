package com.openminis.app.tools

import android.graphics.Bitmap
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * On-device offline OCR engine backed by ML Kit's bundled Chinese + Latin model.
 * Works completely offline without Google Play Services (GMS).
 */
object OnDeviceOcrEngine {

    private const val TAG = "OnDeviceOcrEngine"
    private const val DEFAULT_TIMEOUT_MS = 3_500L

    data class OcrBlock(
        val text: String,
        val bounds: Rect,
    )

    @Volatile
    private var recognizer: TextRecognizer? = null

    private fun getRecognizer(): TextRecognizer {
        recognizer?.let { return it }
        return synchronized(this) {
            recognizer ?: TextRecognition.getClient(
                ChineseTextRecognizerOptions.Builder().build()
            ).also { recognizer = it }
        }
    }

    /**
     * Runs offline OCR on [bitmap] and returns line-level text blocks with
     * bounding boxes in [bitmap]'s pixel coordinate space.
     */
    fun recognize(bitmap: Bitmap, timeoutMs: Long = DEFAULT_TIMEOUT_MS): List<OcrBlock> {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return emptyList()
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<List<OcrBlock>>(emptyList())
        try {
            val image = InputImage.fromBitmap(bitmap, 0)
            getRecognizer().process(image)
                .addOnSuccessListener { visionText ->
                    val out = ArrayList<OcrBlock>()
                    for (block in visionText.textBlocks) {
                        for (line in block.lines) {
                            val text = line.text.trim()
                            val box = line.boundingBox ?: continue
                            if (text.isNotEmpty() && box.width() > 4 && box.height() > 4) {
                                out.add(OcrBlock(text = text, bounds = Rect(box)))
                            }
                        }
                    }
                    resultRef.set(out)
                    latch.countDown()
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "ML Kit OCR failed: ${e.message}")
                    latch.countDown()
                }
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "ML Kit OCR timed out after ${timeoutMs}ms")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ML Kit OCR exception: ${t.message}")
        }
        return resultRef.get()
    }
}
