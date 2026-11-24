package com.curtaintranslator.android.ml

import android.graphics.Bitmap
import com.curtaintranslator.shared.model.BoundingBox
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.tasks.await

data class OcrTextCandidate(
    val bounds: BoundingBox,
    val text: String,
    val lineCount: Int,
    val averageLineHeightPx: Float,
)

class MlKitOcrEngine {
    private val recognizer: TextRecognizer =
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    suspend fun recognize(bitmap: Bitmap, excludeTopPx: Int = 0): List<OcrTextCandidate> {
        val image = InputImage.fromBitmap(bitmap, 0)
        val visionText = recognizer.process(image).await()
        val candidates = ArrayList<OcrTextCandidate>()

        for (block in visionText.textBlocks) {
            val rect = block.boundingBox ?: continue
            if (rect.bottom <= excludeTopPx) continue
            if (rect.height() < 14 || rect.width() < 20) continue

            val text = block.text.trim().replace("\n", " ")
            if (text.length < 2 || !text.any { it.isLetter() }) continue

            val lineHeights = block.lines
                .mapNotNull { it.boundingBox?.height()?.toFloat() }
                .filter { it >= 10f }
                .sorted()
            val medianLineHeight = if (lineHeights.isNotEmpty()) {
                lineHeights[lineHeights.size / 2]
            } else {
                rect.height().toFloat() / block.lines.size.coerceAtLeast(1)
            }

            candidates.add(
                OcrTextCandidate(
                    bounds = BoundingBox(
                        left = rect.left.toFloat(),
                        top = rect.top.toFloat(),
                        right = rect.right.toFloat(),
                        bottom = rect.bottom.toFloat(),
                    ),
                    text = text,
                    lineCount = block.lines.size.coerceAtLeast(1),
                    averageLineHeightPx = medianLineHeight,
                ),
            )
        }
        return candidates
    }

    fun close() {
        recognizer.close()
    }
}
