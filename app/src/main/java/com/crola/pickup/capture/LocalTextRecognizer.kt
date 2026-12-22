package com.crola.pickup.capture

import android.graphics.Bitmap
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.TimeUnit

/**
 * Offline on-device Chinese + Latin OCR backed by ML Kit bundled models.
 * Runs purely on the caller's background thread; zero network access.
 */
internal class LocalTextRecognizer {

    private var recognizer: TextRecognizer? = null

    @Synchronized
    private fun client(): TextRecognizer {
        return recognizer ?: TextRecognition.getClient(
            ChineseTextRecognizerOptions.Builder().build(),
        ).also { recognizer = it }
    }

    fun recognize(bitmap: Bitmap): List<OcrLine> {
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = Tasks.await(client().process(image), 8L, TimeUnit.SECONDS)
        val out = ArrayList<OcrLine>(32)
        for (block in result.textBlocks) {
            for (line in block.lines) {
                val txt = line.text.trim()
                if (txt.isEmpty()) continue
                val box = line.boundingBox
                out.add(
                    OcrLine(
                        text = txt,
                        top = box?.top ?: 0,
                        bottom = box?.bottom ?: 0,
                        left = box?.left ?: 0,
                        right = box?.right ?: 0,
                    )
                )
            }
        }
        return out
    }

    @Synchronized
    fun close() {
        runCatching { recognizer?.close() }
        recognizer = null
    }
}
