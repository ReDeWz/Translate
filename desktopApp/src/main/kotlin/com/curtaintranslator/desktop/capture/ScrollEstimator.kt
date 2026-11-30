package com.curtaintranslator.desktop.capture

import kotlin.math.abs

/**
 * Estimates vertical page scroll between two captures using a 1-D row luminance profile.
 * Lets the translated overlay follow the page in real time instead of ghosting over new content.
 */
object ScrollEstimator {

    /** Mean luminance per capture row (sampled over [COLS] columns). */
    fun rowProfile(frame: CapturedFrame): FloatArray = rowProfile(frame,0,frame.image.width)

    internal fun rowProfile(frame: CapturedFrame, left: Int, right: Int): FloatArray {
        val img = frame.image
        val w = img.width
        val h = img.height
        val profile = FloatArray(h)
        val pixels = IncrementalOcr.packed(img)
        val span = (right-left).coerceAtLeast(1)
        val columns = minOf(span,COLS)
        val xs = IntArray(columns) { (left + (2*it+1)*span/(2*columns)).coerceIn(0,w-1) }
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
    internal fun landmarkShift(anchor: FloatArray, current: FloatArray): Int? {
        if (anchor.size != current.size) return null
        val h = current.size
        // Vote with non-flat three-row landmarks over the entire screen. A fixed header
        // votes for zero; it must not drown out a separate, verified body displacement.
        // Common landmarks (blank paper, repeated rulings) are not useful evidence.
        fun landmark(rows: FloatArray, y: Int): Long {
            fun level(i: Int) = (rows[i] * 16).toLong()
            return (level(y) shl 26) or (level(y + 1) shl 13) or level(y + 2)
        }
        val index = HashMap<Long,MutableList<Int>>()
        for (y in 0 until h - 2) {
            if (anchor[y] == anchor[y+1] && anchor[y] == anchor[y+2]) continue
            val positions = index.getOrPut(landmark(anchor,y)) { mutableListOf() }
            if (positions.size <= 8) positions += y
        }
        val votes = IntArray(2*h + 1)
        for (y in 0 until h - 2) {
            val matches = index[landmark(current,y)] ?: continue
            if (matches.size <= 8) for (old in matches) if (old != y) votes[h + old - y]++
        }
        val bestIndex = votes.indices.maxByOrNull { votes[it] } ?: return null
        val countBest = votes[bestIndex]
        if (countBest >= 6 && votes.indices.none { it != bestIndex && votes[it] * 2 >= countBest })
            return bestIndex - h

        return null
    }

    fun estimateShift(anchor: FloatArray, current: FloatArray): Int? =
        landmarkShift(anchor,current) ?: approximateShift(anchor,current)

    internal fun approximateShift(anchor: FloatArray, current: FloatArray): Int? {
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
