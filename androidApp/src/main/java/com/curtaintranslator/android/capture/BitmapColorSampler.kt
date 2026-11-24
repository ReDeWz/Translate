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
    )

    /**
     * Samples pixels along the outer edge of an OCR bounding box to infer the real app background
     * color (e.g., Obsidian dark cards vs white web articles) and computes high-contrast text color.
     */
    fun sampleStyle(bitmap: Bitmap, box: BoundingBox): SampledStyle {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 2 || h <= 2) {
            return SampledStyle(0xEE1E1E2E.toInt(), ContrastMath.LIGHT_TEXT_ARGB)
        }

        val left = (box.left.toInt() - 3).coerceIn(0, w - 1)
        val right = (box.right.toInt() + 3).coerceIn(left, w - 1)
        val top = (box.top.toInt() - 3).coerceIn(0, h - 1)
        val bottom = (box.bottom.toInt() + 3).coerceIn(top, h - 1)

        val rs = ArrayList<Int>(24)
        val gs = ArrayList<Int>(24)
        val bs = ArrayList<Int>(24)

        val horizontalSteps = 6
        for (i in 0..horizontalSteps) {
            val x = left + ((right - left) * i) / horizontalSteps
            addSample(bitmap, x, top, rs, gs, bs)
            addSample(bitmap, x, bottom, rs, gs, bs)
        }
        val verticalSteps = 3
        for (i in 1 until verticalSteps) {
            val y = top + ((bottom - top) * i) / verticalSteps
            addSample(bitmap, left, y, rs, gs, bs)
            addSample(bitmap, right, y, rs, gs, bs)
        }

        if (rs.isEmpty()) {
            return SampledStyle(0xEE1E1E2E.toInt(), ContrastMath.LIGHT_TEXT_ARGB)
        }

        rs.sort()
        gs.sort()
        bs.sort()
        val mid = rs.size / 2
        val bg = Color.argb(255, rs[mid], gs[mid], bs[mid])
        val fg = ContrastMath.chooseContrastTextColor(bg)
        return SampledStyle(bg, fg)
    }

    private fun addSample(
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

    /**
     * Computes a fast downsampled grayscale vector for an untranslated region of the screen
     * so we can detect scrolls or app switches without hiding the overlay on idle screens.
     */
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

    fun hasRegionChanged(previous: IntArray?, current: IntArray, threshold: Double = 8.5): Boolean {
        if (previous == null || previous.size != current.size || current.isEmpty()) return true
        var diffSum = 0L
        for (i in current.indices) {
            diffSum += abs(previous[i] - current[i])
        }
        val avgDiff = diffSum.toDouble() / current.size
        return avgDiff >= threshold
    }
}
