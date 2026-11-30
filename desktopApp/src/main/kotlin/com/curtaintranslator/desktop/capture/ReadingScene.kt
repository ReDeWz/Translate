package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.overlay.ReadingPatch
import java.awt.image.BufferedImage
import kotlin.math.abs

/** Frames and patch coordinates are physical pixels until Swing paints them. */
internal class Probe(val frame: CapturedFrame, val timeNs: Long) {
    val captureMs = (System.nanoTime() - timeNs) / 1_000_000
    val profile by lazy { ScrollEstimator.rowProfile(frame) }
}

internal class ReadingScene(val anchor: Probe, val patches: List<ReadingPatch>, val context: String = "") {
    /** Null = no safe placement. Fixed headers and moving text can coexist on the same screen. */
    fun positions(now: Probe): List<Int?> {
        val old = anchor.frame
        val cur = now.frame
        if (old.monitor.id != cur.monitor.id || old.image.width != cur.image.width ||
            old.image.height != cur.image.height || old.captureToLogicalY != cur.captureToLogicalY ||
            old.captureToLogicalX != cur.captureToLogicalX) return List(patches.size) { null }
        if (patches.isEmpty()) return emptyList()
        if (now === anchor || IncrementalOcr.samePixels(old.image, cur.image)) return List(patches.size) { 0 }
        val dy = ScrollEstimator.estimateShift(anchor.profile, now.profile)?.let { -it }
        return patches.map {
            when {
                samePatch(old.image, cur.image, it, 0) -> 0
                dy != null && dy != 0 && samePatch(old.image, cur.image, it, dy) -> dy
                else -> null
            }
        }
    }

    internal fun verifyOffsets(now: Probe, offsets: List<Int?>): List<Int?> {
        val old = anchor.frame
        val cur = now.frame
        if (old.monitor.id != cur.monitor.id || old.image.width != cur.image.width ||
            old.image.height != cur.image.height || old.captureToLogicalX != cur.captureToLogicalX ||
            old.captureToLogicalY != cur.captureToLogicalY) return List(patches.size) { null }
        return offsets.mapIndexed { i, dy -> dy?.takeIf { samePatch(old.image, cur.image, patches[i], it) } }
    }

    /** A partial cache result is not a reason to remove a still-valid translation. Carry
     * only entire unchanged rectangles, never a clipped/occluded block or an old language. */
    fun keepingVerified(previous: ReadingScene?): ReadingScene {
        if (previous == null || previous.context != context || previous.patches.isEmpty()) return this
        val offsets = previous.positions(anchor)
        val old = previous.anchor.frame.image
        val image = anchor.frame.image
        val merged = patches.toMutableList()
        for ((i, patch) in previous.patches.withIndex()) {
            val dy = offsets[i] ?: continue
            val box = java.awt.Rectangle(patch.box).apply { translate(0, dy) }
            if (box.y < 0 || box.y + box.height > image.height || merged.any { it.box.intersects(box) }) continue
            var identical = true
            check@ for (y in box.y until box.y + box.height) for (x in box.x until box.x + box.width) {
                if (old.getRGB(x, y-dy) != image.getRGB(x, y)) { identical = false; break@check }
            }
            if (identical) merged.add(patch.copy(box = box))
        }
        return if (merged.size == patches.size) this else ReadingScene(anchor, merged, context)
    }

    companion object {
        internal fun samePatch(a: BufferedImage, b: BufferedImage, patch: ReadingPatch, dy: Int): Boolean {
            val box = patch.box
            var samples = 0
            var changed = 0
            for (y in box.y until box.y + box.height step (box.height / 20).coerceAtLeast(1)) {
                if (y + dy !in 0 until b.height) continue
                for (x in box.x until box.x + box.width step (box.width / 48).coerceAtLeast(1)) {
                    // Ignore untouched whitespace; a large blank paragraph is not evidence of a match.
                    if ((patch.pixels.getRGB(x - box.x, y - box.y) ushr 24) == 0) continue
                    val p = a.getRGB(x, y)
                    val q = b.getRGB(x, y + dy)
                    samples++
                    if (abs((p ushr 16 and 255) - (q ushr 16 and 255)) +
                        abs((p ushr 8 and 255) - (q ushr 8 and 255)) + abs((p and 255) - (q and 255)) > 50) changed++
                }
            }
            return samples > 0 && changed <= samples * 0.025
        }
    }
}

