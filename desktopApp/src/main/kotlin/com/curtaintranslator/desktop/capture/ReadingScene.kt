package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.overlay.ReadingPatch
import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.util.Arrays
import kotlin.math.ceil
import kotlin.math.floor

/** Frames and patch coordinates are physical pixels until Swing paints them. */
internal class Probe(val frame: CapturedFrame, val timeNs: Long, val endNs: Long = timeNs) {
    val captureMs = (endNs - timeNs) / 1_000_000
    val profile by lazy { ScrollEstimator.rowProfile(frame) }
    val lanes by lazy { List(3) { i ->
        ScrollEstimator.rowProfile(frame,i*frame.image.width/3,(i+1)*frame.image.width/3)
    } }
}

internal fun BoundingBox.physical(frame: CapturedFrame): Rectangle {
    val x = floor(left / frame.captureToLogicalX + 0.0001f).toInt()
    val y = floor(top / frame.captureToLogicalY + 0.0001f).toInt()
    return Rectangle(x,y,ceil(right / frame.captureToLogicalX - 0.0001f).toInt()-x,
        ceil(bottom / frame.captureToLogicalY - 0.0001f).toInt()-y)
}

/** One motion analysis per adjacent pair, shared by OCR coverage and all patch/word verifiers.
 * A profile only proposes a placement: it is never proof that any rectangle may paint.
 * The whole-frame comparison runs on first use, once per pair across the holders of [verdicts]. */
internal class FrameMotion(val from: Probe, val to: Probe, private val predictions: List<Int> = emptyList(),
                           private val verdicts: FrameMotionVerdicts? = null) {
    private val a = from.frame
    private val b = to.frame
    val compatible = a.sameGeometry(b)
    val identical by lazy {
        compatible && (from === to || (verdicts?.identical(from,to) ?: IncrementalOcr.samePixels(a.image,b.image)))
    }
    private val shifts by lazy {
        val full = ScrollEstimator.landmarkShift(from.profile,to.profile)
        // A stationary sidebar corrupts a full-width mean. Vote within separate columns;
        // these are motion hypotheses, never OCR crops.
        val parts = from.lanes.indices.mapNotNull { ScrollEstimator.landmarkShift(from.lanes[it],to.lanes[it]) }
        val votes = (listOfNotNull(full) + parts).distinct()
        votes.ifEmpty { listOfNotNull(ScrollEstimator.approximateShift(from.profile,to.profile)) }
            .filter { it != 0 }.map { -it }
    }
    private val coverage by lazy { classify() }
    // Narrow panes can move without giving the full-width profiles a landmark. A hint
    // adds a position to CHECK, never evidence of page identity, coverage or a pixel match.
    private val placements by lazy { if (predictions.isEmpty()) shifts else (shifts+predictions).distinct() }
    val related get() = compatible && (identical || coverage.related)
    val fullyCovered get() = compatible && (identical || coverage.covered)
    val verifiedScroll get() = compatible && !identical && coverage.moved

    fun offset(box: Rectangle): Int? = when {
        !compatible -> null
        identical -> 0.takeIf { Rectangle(0,0,b.image.width,b.image.height).contains(box) }
        sameRegion(a.image,b.image,box,0) -> 0
        else -> placements.filter { sameRegion(a.image,b.image,box,it) }.singleOrNull()
    }

    private data class Coverage(val related: Boolean = false, val covered: Boolean = false, val moved: Boolean = false)

    private fun classify(): Coverage {
        val old = IncrementalOcr.packed(a.image) ?: return Coverage()
        val cur = IncrementalOcr.packed(b.image) ?: return Coverage()
        val w = b.image.width
        val h = b.image.height
        val offsets = shifts
        var changed = 0
        var fixedEvidence = 0
        var movingRows = 0
        var informative = 0
        var covered = offsets.isNotEmpty()
        // A fixed sidebar and moving body can occupy the same y. Exact comparisons in
        // column tiles permit both; a straddling tile fails closed (full-frame OCR).
        val tile = (w/8).coerceAtLeast(1)
        for (y in 0 until h) {
            var rowChanged = false
            var rowMoved = false
            var blankRow: Boolean? = null
            for (x in 0 until w step tile) {
                val n = minOf(tile,w-x)
                val i = y*w+x
                val fixed = Arrays.equals(old,i,i+n,cur,i,i+n)
                if (!fixed) rowChanged = true
                val moved = !fixed && offsets.any { dy ->
                    val j = i-dy*w
                    y-dy in 0 until h && Arrays.equals(old,j,j+n,cur,i,i+n)
                }
                val ink = (1 until n).any { cur[i+it] != cur[i] }
                if (ink) {
                    informative++
                    if (fixed) fixedEvidence++
                    if (moved) rowMoved = true
                }
                if (covered && !fixed && !moved) {
                    // The only unmatched input that doesn't require OCR is new blank paper.
                    // Test the WHOLE row for blankness (a solid-colored tile may be a glyph).
                    if (blankRow == null) blankRow = (1 until w).all { cur[y*w+it] == cur[y*w] }
                    if (blankRow != true || offsets.none { y-it !in 0 until h }) covered = false
                }
            }
            if (rowChanged) changed++
            if (rowMoved) movingRows++
        }
        val related = changed <= maxOf(2,h/16) || movingRows >= 4 ||
            (fixedEvidence > 0 && fixedEvidence*2 >= informative)
        return Coverage(related,covered && related,movingRows >= 4)
    }

    companion object {
        fun sameRegion(a: BufferedImage, b: BufferedImage, r: Rectangle, dy: Int): Boolean {
            if (r.isEmpty || r.x < 0 || r.y < 0 || r.y+dy < 0 || r.x+r.width > minOf(a.width,b.width) ||
                r.y+r.height > a.height || r.y+r.height+dy > b.height) return false
            val p = IncrementalOcr.packed(a)
            val q = IncrementalOcr.packed(b)
            for (y in r.y until r.y+r.height) {
                if (p != null && q != null) {
                    val i = y*a.width+r.x
                    val j = (y+dy)*b.width+r.x
                    if (!Arrays.equals(p,i,i+r.width,q,j,j+r.width)) return false
                } else for (x in r.x until r.x+r.width) if (a.getRGB(x,y) != b.getRGB(x,y+dy)) return false
            }
            return true
        }
    }
}

internal class ReadingScene(val anchor: Probe, val patches: List<ReadingPatch>, val context: String = "") {
    fun positions(now: Probe): List<Int?> {
        val motion = FrameMotion(anchor,now)
        return patches.map { motion.offset(it.box) }
    }

    internal fun verifyOffsets(now: Probe, offsets: List<Int?>): List<Int?> {
        val motion = FrameMotion(anchor,now)
        if (!motion.compatible) return List(patches.size) { null }
        return offsets.mapIndexed { i, dy -> dy?.takeIf { samePatch(anchor.frame.image,now.frame.image,patches[i],it) } }
    }

    fun keepingVerified(previous: ReadingScene?): ReadingScene {
        if (previous == null || previous.context != context || previous.patches.isEmpty()) return this
        val motion = FrameMotion(previous.anchor,anchor)
        val kept = previous.patches.mapNotNull { p ->
            val dy = motion.offset(p.box) ?: return@mapNotNull null
            val box = Rectangle(p.box).apply { translate(0,dy) }
            if (patches.any { it.box.intersects(box) }) null else if (dy == 0) p else p.copy(box = box)
        }
        return if (kept.isEmpty()) this else ReadingScene(anchor,patches+kept,context)
    }

    companion object {
        internal fun samePatch(a: BufferedImage, b: BufferedImage, patch: ReadingPatch, dy: Int) =
            FrameMotion.sameRegion(a,b,patch.box,dy)

        /** Translate/layout a whole paragraph once, but verify and retain complete source lines.
         * Do not slice overlapping baselines or assign translated word fragments to source words. */
        fun linePatches(frame: CapturedFrame, block: OcrTextBlock, patch: ReadingPatch): List<ReadingPatch> {
            if (block.lines.size < 2 || block.lines.size != patch.lines.size) return listOf(patch)
            val boxes = block.lines.map { row ->
                row.map { it.bounds.physical(frame) }.reduceOrNull(Rectangle::union)?.intersection(patch.box)
                    ?: return listOf(patch)
            }
            if (boxes.any { it.isEmpty } || boxes.zipWithNext().any { (a,b) -> a.y+a.height > b.y }) return listOf(patch)
            return boxes.mapIndexed { i, box ->
                patch.copy(pixels = patch.pixels.getSubimage(box.x-patch.box.x,box.y-patch.box.y,box.width,box.height),
                    box = box, lines = listOf(patch.lines[i]), lineInks = patch.lineInks.drop(i).take(1))
            }
        }
    }
}

