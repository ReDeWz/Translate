package com.curtaintranslator.shared.diff

import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.TranslatedBlock
import kotlin.math.abs

object FrameDiffDetector {

    fun hasSignificantChange(
        previous: List<TranslatedBlock>,
        candidates: List<Pair<BoundingBox, String>>,
        positionTolerancePx: Float = 18f,
    ): Boolean {
        if (previous.size != candidates.size) return true
        if (previous.isEmpty()) return false

        val sortedPrev = previous.sortedWith(compareBy<TranslatedBlock> { it.bounds.top }.thenBy { it.bounds.left })
        val sortedCand = candidates.sortedWith(compareBy<Pair<BoundingBox, String>> { it.first.top }.thenBy { it.first.left })

        for (i in sortedPrev.indices) {
            val prevBlock = sortedPrev[i]
            val (candBounds, candText) = sortedCand[i]
            if (normalizeText(prevBlock.originalText) != normalizeText(candText)) {
                return true
            }
            if (
                abs(prevBlock.bounds.left - candBounds.left) > positionTolerancePx ||
                abs(prevBlock.bounds.top - candBounds.top) > positionTolerancePx ||
                abs(prevBlock.bounds.right - candBounds.right) > positionTolerancePx ||
                abs(prevBlock.bounds.bottom - candBounds.bottom) > positionTolerancePx
            ) {
                return true
            }
        }
        return false
    }

    private fun normalizeText(text: String): String =
        text.trim().replace(Regex("\\s+"), " ")
}
