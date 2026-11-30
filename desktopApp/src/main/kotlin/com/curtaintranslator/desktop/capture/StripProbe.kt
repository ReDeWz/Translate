package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.util.ReadingLog
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.roundToInt

/** Robot requests logical desktop coordinates; registration always uses monitor-local physical pixels. */
internal data class StripColumn(val bounds: Rectangle, val x: Int, val width: Int) {
    fun rows(image: BufferedImage, left: Int = x): StripRows {
        val pixels = IncrementalOcr.packed(image)
        val rows = IntArray(image.height) { y ->
            var hash = 1
            val start = y * image.width + left
            for (i in 0 until width) {
                val p = pixels?.get(start+i) ?: image.getRGB(left+i,y)
                hash = 31*hash + (p and 0xffffff)
            }
            hash
        }
        return StripRows(this,rows)
    }

    companion object {
        fun plan(frame: CapturedFrame, boxes: List<Rectangle>): List<StripColumn> {
            val monitor = frame.monitor.logicalBounds
            val sx = frame.captureToLogicalX
            val w = frame.image.width
            // Robot rounds each logical offset at device DPI. The ratio measured across the
            // entire monitor can differ slightly when its logical width was itself rounded.
            val scale = frame.monitor.scaleX.takeIf { abs(monitor.width*it-w) <= 1 } ?: (1.0/sx)
            val logicalWidth = (48/scale).roundToInt().coerceIn(1,monitor.width)
            val centres = boxes.filter { !it.isEmpty && it.maxX > 0 && it.x < w }.map { it.centerX.toInt() }.sorted()
            val picks = if (centres.isEmpty()) listOf(w/2)
                else listOf(centres[centres.size/2],centres.first(),centres.last())
            val columns = mutableListOf<StripColumn>()
            for (centre in picks) {
                if (columns.any { centre in it.x until it.x+it.width }) continue
                val left = (centre/scale-logicalWidth/2.0).roundToInt().coerceIn(0,monitor.width-logicalWidth)
                val x = (left*scale).roundToInt().coerceIn(0,w-1)
                val end = ((left+logicalWidth)*scale).roundToInt().coerceIn(x+1,w)
                columns += StripColumn(Rectangle(monitor.x+left,monitor.y,logicalWidth,monitor.height),x,end-x)
            }
            return columns.sortedBy { it.x }
        }
    }
}

internal class StripRows(val column: StripColumn, val hashes: IntArray) {
    fun same(other: StripRows) = column == other.column && hashes.contentEquals(other.hashes)
}

/** Compare absolute samples to the VERIFIED anchor, not to the previous prediction. Each
 * column owns its own changed band and shift: a scrolling pane must not drag a fixed sidebar. */
internal class StripRegistration(frame: CapturedFrame, samples: List<StripRows>) {
    private class Lane(val old: StripRows, val now: StripRows) {
        val column = now.column
        private val a = old.hashes
        private val b = now.hashes
        val first = a.indices.firstOrNull { a[it] != b[it] } ?: a.size
        private val last = a.indices.lastOrNull { a[it] != b[it] } ?: -1
        val shift by lazy { ScrollEstimator.stripShift(a,b)?.let { -it } }

        fun offset(box: Rectangle, sampled: Boolean): Int? {
            val y = box.y
            val end = y+box.height
            if (end <= first || y > last) return 0
            if (!sampled || y < 0 || end > a.size) return null
            val rows = y until end
            // Inside a changed band, blank rows alone cannot locate a sprite.
            if (rows.all { a[it] == a[y] }) return null
            val dy = shift ?: return null
            val moved = y+dy >= 0 && end+dy <= b.size && rows.all { a[it] == b[it+dy] }
            val fixed = rows.all { a[it] == b[it] }
            return when {
                moved && !fixed -> dy
                fixed && !moved -> 0
                else -> null
            }
        }
    }
    private val lanes = samples.map { Lane(it.column.rows(frame.image),it) }
    val changed = lanes.any { it.first < frame.image.height }

    fun shifts() = lanes.filter { it.first < it.old.hashes.size }.mapNotNull { it.shift }.distinct()

    fun offset(box: Rectangle): Int? {
        val sampled = lanes.filter { box.x < it.column.x+it.column.width && box.maxX > it.column.x }
        if (sampled.isEmpty()) {
            // No direct evidence for this pane: hide rather than extrapolate another pane's shift.
            return 0.takeIf { lanes.all { it.offset(box,false) == 0 } }
        }
        val dy = sampled.first().offset(box,true) ?: return null
        return dy.takeIf { sampled.drop(1).all { it.offset(box,true) == dy } }
    }
}

internal class StripSample(val basis: CapturedFrame, val startedNs: Long, val observedNs: Long,
                          val strips: List<StripRows>)

/** The epoch owns the camera. Absolute rows can be conflated without accumulating displacement.
 * With no visible layout there is no camera or polling timer. */
internal class StripWatcher(private val scope: CoroutineScope, private val nowNs: () -> Long) {
    val changes = Channel<StripSample>(Channel.CONFLATED)
    private data class Target(val anchor: Probe, val columns: List<StripColumn>)
    @Volatile private var target: Target? = null
    private var camera: Job? = null
    private val samples = AtomicLong()
    private val recheck = AtomicLong()
    @Volatile private var cadenceMs = 0L

    fun metrics() = "stripProbes=${samples.getAndSet(0)} probeCadenceMs=$cadenceMs"

    fun recheckAfterVerification() { recheck.incrementAndGet() }

    fun watch(anchor: Probe, visible: List<Rectangle>) {
        target = if (visible.isEmpty() || anchor.frame.readStrips == null) null
            else Target(anchor,StripColumn.plan(anchor.frame,visible))
        if (target == null) {
            camera?.cancel()
            camera = null
        } else if (camera?.isActive != true) camera = scope.launch { sample() }
    }

    private suspend fun sample() {
        var previous: List<StripRows>? = null
        var previousTarget: Target? = null
        var previousCheck = -1L
        var lastChange = nowNs()
        var lastStart: Long? = null
        while (currentCoroutineContext().isActive) {
            val plan = target ?: break
            val basis = plan.anchor.frame
            val read = basis.readStrips ?: break
            val check = recheck.get()
            val start = nowNs()
            lastStart?.let { cadenceMs = (start-it)/1_000_000 }
            lastStart = start
            val rows = try { read(basis,plan.columns) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ReadingLog.error("strip_capture",e)
                delay(1_000)
                continue
            }
            val observed = nowNs()
            val old = previous
            val changed = old == null || rows.size != old.size || rows.indices.any { !rows[it].same(old[it]) }
            if (changed) lastChange = observed
            if (changed || plan != previousTarget || check != previousCheck)
                changes.send(StripSample(basis,start,observed,rows))
            previous = rows
            previousTarget = plan
            previousCheck = check
            samples.incrementAndGet()
            val interval = if (observed-lastChange > 1_000_000_000L) 80L else 10L
            delay((interval-(nowNs()-start)/1_000_000).coerceAtLeast(1L))
        }
    }
}
