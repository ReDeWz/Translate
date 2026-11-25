package com.curtaintranslator.shared.color

import com.curtaintranslator.shared.model.BoundingBox
import kotlin.math.abs

fun interface ArgbPixelReader {
    fun getArgb(x: Int, y: Int): Int
}

data class SampledStyle(
    val backgroundColorArgb: Int,
    val textColorArgb: Int,
    val isBold: Boolean,
)

/**
 * Shared platform-agnostic pixel sampler recovering exact background color outside an OCR box,
 * exact foreground text color inside the box, bold weight heuristic, and fast screen signatures.
 * Uses primitive arrays only to avoid GC pressure on real-time capture loops.
 */
object PixelStyleSampler {

    fun sampleStyle(
        width: Int,
        height: Int,
        box: BoundingBox,
        averageLineHeightPx: Float = 0f,
        scaleFactor: Float = 1.0f,
        pixels: ArgbPixelReader,
    ): SampledStyle {
        if (width <= 4 || height <= 4) {
            return SampledStyle(0xFF1E1E2E.toInt(), ContrastMath.LIGHT_TEXT_ARGB, isBold = false)
        }

        val safeScale = scaleFactor.coerceAtLeast(0.5f)
        val padOut = (5f * safeScale).toInt().coerceIn(3, 14)
        val outLeft = (box.left.toInt() - padOut).coerceIn(0, width - 1)
        val outRight = (box.right.toInt() + padOut).coerceIn(outLeft, width - 1)
        val outTop = (box.top.toInt() - padOut).coerceIn(0, height - 1)
        val outBottom = (box.bottom.toInt() + padOut).coerceIn(outTop, height - 1)

        val maxBgSamples = 24
        val bgRs = IntArray(maxBgSamples)
        val bgGs = IntArray(maxBgSamples)
        val bgBs = IntArray(maxBgSamples)
        var bgCount = 0

        val hSteps = 7
        for (i in 0..hSteps) {
            val x = outLeft + ((outRight - outLeft) * i) / hSteps
            bgCount = recordRgb(pixels.getArgb(x, outTop), bgRs, bgGs, bgBs, bgCount)
            bgCount = recordRgb(pixels.getArgb(x, outBottom), bgRs, bgGs, bgBs, bgCount)
        }
        val vSteps = 4
        for (i in 1 until vSteps) {
            val y = outTop + ((outBottom - outTop) * i) / vSteps
            bgCount = recordRgb(pixels.getArgb(outLeft, y), bgRs, bgGs, bgBs, bgCount)
            bgCount = recordRgb(pixels.getArgb(outRight, y), bgRs, bgGs, bgBs, bgCount)
        }

        val bgR = medianOfPrefix(bgRs, bgCount, 30)
        val bgG = medianOfPrefix(bgGs, bgCount, 30)
        val bgB = medianOfPrefix(bgBs, bgCount, 30)
        val bgColor = argb(255, bgR, bgG, bgB)

        val inLeft = box.left.toInt().coerceIn(0, width - 1)
        val inRight = box.right.toInt().coerceIn(inLeft, width - 1)
        val inTop = box.top.toInt().coerceIn(0, height - 1)
        val inBottom = box.bottom.toInt().coerceIn(inTop, height - 1)

        val cols = 14
        val rows = 7
        val totalSamples = cols * rows
        val fgPacked = LongArray(totalSamples)
        var fgCount = 0

        for (rIdx in 1..rows) {
            val y = inTop + ((inBottom - inTop) * rIdx) / (rows + 1)
            for (cIdx in 1..cols) {
                val x = inLeft + ((inRight - inLeft) * cIdx) / (cols + 1)
                val p = pixels.getArgb(x, y)
                val pr = red(p)
                val pg = green(p)
                val pb = blue(p)
                val dist = abs(pr - bgR) + abs(pg - bgG) + abs(pb - bgB)
                if (dist >= 55) {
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
                argb(255, fgR, fgG, fgB)
            } else {
                ContrastMath.chooseContrastTextColor(bgColor)
            }
        } else {
            ContrastMath.chooseContrastTextColor(bgColor)
        }

        val strokeRatio = fgCount.toFloat() / totalSamples
        val lineHeightDp = averageLineHeightPx / safeScale
        val isBold = lineHeightDp >= 18.0f || (lineHeightDp >= 15.2f && strokeRatio >= 0.21f)

        return SampledStyle(
            backgroundColorArgb = bgColor,
            textColorArgb = textColor,
            isBold = isBold,
        )
    }

    fun computeRegionSignature(
        width: Int,
        height: Int,
        topPx: Int,
        bottomPx: Int,
        cols: Int = 12,
        rows: Int = 12,
        pixels: ArgbPixelReader,
    ): IntArray {
        val safeTop = topPx.coerceIn(0, (height - 1).coerceAtLeast(0))
        val safeBottom = bottomPx.coerceIn(safeTop, height)
        val regionHeight = safeBottom - safeTop
        if (width < 16 || regionHeight < 32) return IntArray(0)

        val out = IntArray(cols * rows)
        var idx = 0
        for (r in 0 until rows) {
            val y = safeTop + ((regionHeight - 1) * (r + 1)) / (rows + 1)
            for (c in 0 until cols) {
                val x = ((width - 1) * (c + 1)) / (cols + 1)
                val p = pixels.getArgb(x, y)
                out[idx++] = (red(p) * 3 + green(p) * 6 + blue(p)) / 10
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
        rs[idx] = red(pixel)
        gs[idx] = green(pixel)
        bs[idx] = blue(pixel)
        return idx + 1
    }

    private fun medianOfPrefix(arr: IntArray, count: Int, fallback: Int): Int {
        if (count <= 0) return fallback
        arr.sort(0, count)
        return arr[count / 2]
    }

    private fun red(argb: Int): Int = (argb ushr 16) and 0xFF
    private fun green(argb: Int): Int = (argb ushr 8) and 0xFF
    private fun blue(argb: Int): Int = argb and 0xFF
    private fun argb(a: Int, r: Int, g: Int, b: Int): Int =
        ((a and 0xFF) shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
}
