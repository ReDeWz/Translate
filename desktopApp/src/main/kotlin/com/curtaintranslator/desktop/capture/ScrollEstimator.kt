package com.curtaintranslator.desktop.capture

import kotlin.math.abs

/**
 * Estimates vertical page scroll between two captures using a 1-D row luminance profile.
 * Lets the translated overlay follow the page in real time instead of ghosting over new content.
 */
object ScrollEstimator {

    /** Mean luminance per capture row (sampled over [COLS] columns). */
    fun rowProfile(frame: CapturedFrame): FloatArray {
        val img = frame.image
        val w = img.width
        val h = img.height
        val profile = FloatArray(h)
        val step = (w / COLS).coerceAtLeast(1)
        val pixels = IncrementalOcr.packed(img)
        val xs = IntArray(COLS) { (it * step + step / 2).coerceAtMost(w - 1) }
        for (y in 0 until h) {
            var sum = 0
            for (x in xs) {
                val p = pixels?.get(y * w + x) ?: img.getRGB(x, y)
                sum += (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
            }
            profile[y] = sum.toFloat() / xs.size
        }
        return profile
    }

    /**
     * @return s such that `current[y] ≈ anchor[y + s]` (content moved UP by s capture px when s > 0),
     * or null when no reliable match exists (page changed, video, navigation...).
     */
    fun estimateShift(anchor: FloatArray, current: FloatArray): Int? {
        if (anchor.size != current.size) return null
        val h = current.size
        if (h < 200) return null
        val margin = (h * 0.06f).toInt()
        val lo = margin
        val hi = h - margin
        val maxShift = (h * 0.6f).toInt()

        // Reject flat profiles (nothing to lock on to)
        var mean = 0f
        for (y in lo until hi) mean += current[y]
        mean /= (hi - lo)
        var variance = 0f
        for (y in lo until hi) variance += (current[y] - mean) * (current[y] - mean)
        if (variance / (hi - lo) < 4f) return null

        fun cost(s: Int): Float {
            var sum = 0f
            var n = 0
            for (y in lo until hi step 3) {
                val ay = y + s
                if (ay !in lo until hi) continue
                sum += abs(current[y] - anchor[ay])
                n++
            }
            return if (n * 3 < (hi - lo) * 0.30f) Float.MAX_VALUE else sum / n
        }

        val zero = cost(0)
        if (zero < 1.2f) return 0

        var best = 0
        var bestCost = zero
        var total = 0f
        var count = 0
        for (s in -maxShift..maxShift) {
            if (s == 0) continue
            val c = cost(s)
            if (c == Float.MAX_VALUE) continue
            total += c
            count++
            if (c < bestCost) {
                bestCost = c
                best = s
            }
        }
        if (count == 0) return null
        val avg = total / count
        // Must be a clear, sharp minimum, not noise
        return if (bestCost < 4.0f && bestCost < avg * 0.45f) best else null
    }

    private const val COLS = 96
}
