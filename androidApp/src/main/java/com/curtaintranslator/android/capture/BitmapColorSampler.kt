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
     * Recovers exact background color outside the OCR box, exact foreground text color inside the box,
     * and bold weight estimate using primitive arrays (minimal GC overhead).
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

        val maxBgSamples = 24
        val bgRs = IntArray(maxBgSamples)
        val bgGs = IntArray(maxBgSamples)
        val bgBs = IntArray(maxBgSamples)
        var bgCount = 0

        val hSteps = 7
        for (i in 0..hSteps) {
            val x = outLeft + ((outRight - outLeft) * i) / hSteps
            bgCount = recordRgb(bitmap.getPixel(x, outTop), bgRs, bgGs, bgBs, bgCount)
            bgCount = recordRgb(bitmap.getPixel(x, outBottom), bgRs, bgGs, bgBs, bgCount)
        }
        val vSteps = 4
        for (i in 1 until vSteps) {
            val y = outTop + ((outBottom - outTop) * i) / vSteps
            bgCount = recordRgb(bitmap.getPixel(outLeft, y), bgRs, bgGs, bgBs, bgCount)
            bgCount = recordRgb(bitmap.getPixel(outRight, y), bgRs, bgGs, bgBs, bgCount)
        }

        val bgR = medianOfPrefix(bgRs, bgCount, 30)
        val bgG = medianOfPrefix(bgGs, bgCount, 30)
        val bgB = medianOfPrefix(bgBs, bgCount, 30)
        val bgColor = Color.argb(255, bgR, bgG, bgB)

        val inLeft = box.left.toInt().coerceIn(0, w - 1)
        val inRight = box.right.toInt().coerceIn(inLeft, w - 1)
        val inTop = box.top.toInt().coerceIn(0, h - 1)
        val inBottom = box.bottom.toInt().coerceIn(inTop, h - 1)

        val cols = 14
        val rows = 7
        val totalSamples = cols * rows
        val fgPacked = LongArray(totalSamples)
        var fgCount = 0

        for (rIdx in 1..rows) {
            val y = inTop + ((inBottom - inTop) * rIdx) / (rows + 1)
            for (cIdx in 1..cols) {
                val x = inLeft + ((inRight - inLeft) * cIdx) / (cols + 1)
                val p = bitmap.getPixel(x, y)
                val pr = Color.red(p)
                val pg = Color.green(p)
                val pb = Color.blue(p)
                val dist = abs(pr - bgR) + abs(pg - bgG) + abs(pb - bgB)
                if (dist >= 55) {
                    // Pack distance in upper 32 bits (negated for descending sort) + RGB in lower 24 bits
                    fgPacked[fgCount++] = ((1000L - dist) shl 24) or (p.toLong() and 0xFFFFFFL)
                }
            }
        }

        val textColor = if (fgCount >= 4) {
            fgPacked.sort(0, fgCount)
            val topCount = (fgCount * 0.45f).toInt().coerceAtLeast(3)
            val fgRs = IntArray(topCount)
            val fgGs = IntArray(topCount)
            val fgBs = IntArray(topCount)
            for (i in 0 until topCount) {
                val rgb = fgPacked[i].toInt()
                fgRs[i] = (rgb ushr 16) and 0xFF
                fgGs[i] = (rgb ushr 8) and 0xFF
                fgBs[i] = rgb and 0xFF
            }
            val fgR = medianOfPrefix(fgRs, topCount, 240)
            val fgG = medianOfPrefix(fgGs, topCount, 240)
            val fgB = medianOfPrefix(fgBs, topCount, 240)
            val fgDist = abs(fgR - bgR) + abs(fgG - bgG) + abs(fgB - bgB)
            if (fgDist >= 100) {
                Color.argb(255, fgR, fgG, fgB)
            } else {
                ContrastMath.chooseContrastTextColor(bgColor)
            }
        } else {
            ContrastMath.chooseContrastTextColor(bgColor)
        }

        val strokeRatio = fgCount.toFloat() / totalSamples
        val lineHeightDp = if (density > 0f) averageLineHeightPx / density else 0f
        val isBold = lineHeightDp >= 18.0f || (lineHeightDp >= 15.2f && strokeRatio >= 0.21f)

        return SampledStyle(
            backgroundColorArgb = bgColor,
            textColorArgb = textColor,
            isBold = isBold,
        )
    }

    /**
     * Single canonical helper for computing a status-bar-immune screen signature across the content area.
     */
    fun computeContentSignature(bitmap: Bitmap, statusBarPx: Int, bottomInsetPx: Int): IntArray {
        val topPx = statusBarPx + 14
        val bottomPx = (bitmap.height - bottomInsetPx / 2).coerceAtLeast(topPx + 80)
        return computeRegionSignature(bitmap, topPx, bottomPx)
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
                out[idx++] = (Color.red(p) * 3 + Color.green(p) * 6 + Color.blue(p)) / 10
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
        return (diffSum.toDouble() / current.size) >= threshold
    }

    private fun recordRgb(pixel: Int, rs: IntArray, gs: IntArray, bs: IntArray, idx: Int): Int {
        if (idx >= rs.size) return idx
        rs[idx] = Color.red(pixel)
        gs[idx] = Color.green(pixel)
        bs[idx] = Color.blue(pixel)
        return idx + 1
    }

    private fun medianOfPrefix(arr: IntArray, count: Int, fallback: Int): Int {
        if (count <= 0) return fallback
        arr.sort(0, count)
        return arr[count / 2]
    }
}
