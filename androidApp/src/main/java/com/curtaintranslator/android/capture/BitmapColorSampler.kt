package com.curtaintranslator.android.capture

import android.graphics.Bitmap
import android.graphics.Color
import com.curtaintranslator.shared.color.ContrastMath
import com.curtaintranslator.shared.model.BoundingBox
import kotlin.math.abs

object BitmapColorSampler {

    data class SampledStyle(
        val backgroundColorArgb: Int,
        val textColorArgb: Int,
        val isBold: Boolean,
    )

    /**
     * Recovers the exact background color outside the OCR box, the exact foreground text color
     * inside the OCR box (e.g., bright white headings vs muted grey body text), and estimates
     * whether the original text is bold so the replacement blends seamlessly with zero borders.
     */
    fun sampleStyle(
        bitmap: Bitmap,
        box: BoundingBox,
        averageLineHeightPx: Float = 0f,
        density: Float = 2.625f,
    ): SampledStyle {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 4 || h <= 4) {
            return SampledStyle(0xFF1E1E2E.toInt(), ContrastMath.LIGHT_TEXT_ARGB, isBold = false)
        }

        val padOut = (5f * density).toInt().coerceIn(4, 14)
        val outLeft = (box.left.toInt() - padOut).coerceIn(0, w - 1)
        val outRight = (box.right.toInt() + padOut).coerceIn(outLeft, w - 1)
        val outTop = (box.top.toInt() - padOut).coerceIn(0, h - 1)
        val outBottom = (box.bottom.toInt() + padOut).coerceIn(outTop, h - 1)

        val bgRs = ArrayList<Int>(28)
        val bgGs = ArrayList<Int>(28)
        val bgBs = ArrayList<Int>(28)

        val hSteps = 8
        for (i in 0..hSteps) {
            val x = outLeft + ((outRight - outLeft) * i) / hSteps
            addRgb(bitmap, x, outTop, bgRs, bgGs, bgBs)
            addRgb(bitmap, x, outBottom, bgRs, bgGs, bgBs)
        }
        val vSteps = 4
        for (i in 1 until vSteps) {
            val y = outTop + ((outBottom - outTop) * i) / vSteps
            addRgb(bitmap, outLeft, y, bgRs, bgGs, bgBs)
            addRgb(bitmap, outRight, y, bgRs, bgGs, bgBs)
        }

        val bgR = median(bgRs, 30)
        val bgG = median(bgGs, 30)
        val bgB = median(bgBs, 30)
        val bgColor = Color.argb(255, bgR, bgG, bgB)

        // Sample interior pixels to recover exact original foreground text color & stroke density
        val inLeft = box.left.toInt().coerceIn(0, w - 1)
        val inRight = box.right.toInt().coerceIn(inLeft, w - 1)
        val inTop = box.top.toInt().coerceIn(0, h - 1)
        val inBottom = box.bottom.toInt().coerceIn(inTop, h - 1)

        data class FgCandidate(val dist: Int, val r: Int, val g: Int, val b: Int)
        val fgPixels = ArrayList<FgCandidate>(64)
        var totalSamples = 0

        val cols = 16
        val rows = 8
        for (rIdx in 1..rows) {
            val y = inTop + ((inBottom - inTop) * rIdx) / (rows + 1)
            for (cIdx in 1..cols) {
                val x = inLeft + ((inRight - inLeft) * cIdx) / (cols + 1)
                val p = bitmap.getPixel(x, y)
                val pr = Color.red(p)
                val pg = Color.green(p)
                val pb = Color.blue(p)
                val dist = abs(pr - bgR) + abs(pg - bgG) + abs(pb - bgB)
                totalSamples++
                if (dist >= 55) {
                    fgPixels.add(FgCandidate(dist, pr, pg, pb))
                }
            }
        }

        val textColor = if (fgPixels.size >= 4) {
            fgPixels.sortByDescending { it.dist }
            val topCount = (fgPixels.size * 0.45f).toInt().coerceAtLeast(3)
            val topSlice = fgPixels.subList(0, topCount)
            val fgR = median(topSlice.map { it.r }, 240)
            val fgG = median(topSlice.map { it.g }, 240)
            val fgB = median(topSlice.map { it.b }, 240)
            val fgDist = abs(fgR - bgR) + abs(fgG - bgG) + abs(fgB - bgB)
            if (fgDist >= 100) {
                Color.argb(255, fgR, fgG, fgB)
            } else {
                ContrastMath.chooseContrastTextColor(bgColor)
            }
        } else {
            ContrastMath.chooseContrastTextColor(bgColor)
        }

        val strokeRatio = if (totalSamples > 0) fgPixels.size.toFloat() / totalSamples else 0f
        val lineHeightDp = if (density > 0f) averageLineHeightPx / density else 0f
        val isBold = lineHeightDp >= 18.0f || (lineHeightDp >= 15.2f && strokeRatio >= 0.21f)

        return SampledStyle(
            backgroundColorArgb = bgColor,
            textColorArgb = textColor,
            isBold = isBold,
        )
    }

    private fun addRgb(
        bitmap: Bitmap,
        x: Int,
        y: Int,
        rs: MutableList<Int>,
        gs: MutableList<Int>,
        bs: MutableList<Int>,
    ) {
        val pixel = bitmap.getPixel(x, y)
        rs.add(Color.red(pixel))
        gs.add(Color.green(pixel))
        bs.add(Color.blue(pixel))
    }

    private fun median(values: List<Int>, fallback: Int): Int {
        if (values.isEmpty()) return fallback
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    fun computeRegionSignature(bitmap: Bitmap, topPx: Int, bottomPx: Int): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val safeTop = topPx.coerceIn(0, (h - 1).coerceAtLeast(0))
        val safeBottom = bottomPx.coerceIn(safeTop, h)
        val regionHeight = safeBottom - safeTop
        if (w < 16 || regionHeight < 32) return IntArray(0)

        val cols = 12
        val rows = 12
        val out = IntArray(cols * rows)
        var idx = 0
        for (r in 0 until rows) {
            val y = safeTop + ((regionHeight - 1) * (r + 1)) / (rows + 1)
            for (c in 0 until cols) {
                val x = ((w - 1) * (c + 1)) / (cols + 1)
                val p = bitmap.getPixel(x, y)
                val luma = (Color.red(p) * 3 + Color.green(p) * 6 + Color.blue(p)) / 10
                out[idx++] = luma
            }
        }
        return out
    }

    fun hasRegionChanged(previous: IntArray?, current: IntArray, threshold: Double = 6.0): Boolean {
        if (previous == null || previous.size != current.size || current.isEmpty()) return true
        var diffSum = 0L
        for (i in current.indices) {
            diffSum += abs(previous[i] - current[i])
        }
        val avgDiff = diffSum.toDouble() / current.size
        return avgDiff >= threshold
    }
}
