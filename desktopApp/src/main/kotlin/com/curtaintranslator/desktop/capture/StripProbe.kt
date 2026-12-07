package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.util.ReadingLog
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.nio.IntBuffer
import java.util.BitSet
import java.util.concurrent.atomic.AtomicLong
import java.util.function.LongSupplier
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.math.abs
import kotlin.math.roundToInt

/** The fallback Robot uses logical bounds; registration uses monitor-local physical pixels. */
internal data class StripColumn(val bounds: Rectangle, val x: Int, val width: Int) {
    // Windows Robot uses the monitor's unscaled desktop origin plus scaled local offsets.
    // Using the full frame's pixel offsets avoids rounding the same offset a second time.
    fun physicalX(frame: CapturedFrame) = frame.monitor.logicalBounds.x + x
    fun physicalBounds(frame: CapturedFrame) = Rectangle(physicalX(frame), frame.monitor.logicalBounds.y, width, frame.image.height)

    fun rows(image: BufferedImage, left: Int = x): StripRows {
        val pixels = IncrementalOcr.packed(image)
        return hashRows(image.height) { i, y ->
            pixels?.get(y * image.width + left + i) ?: image.getRGB(left + i, y)
        }
    }

    fun rows(pixels: IntArray, stride: Int, height: Int): StripRows =
        hashRows(height) { i, y -> pixels[y * stride + i] }

    fun rows(pixels: IntBuffer, stride: Int, height: Int, left: Int, start: Long, end: Long): StripRows =
        hashRows(height, start, end) { i, y -> pixels.get(y * stride + left + i) }

    private inline fun hashRows(
        height: Int, start: Long = Long.MIN_VALUE, end: Long = Long.MIN_VALUE,
        crossinline pixel: (Int, Int) -> Int,
    ): StripRows {
        val rows = IntArray(height) { y ->
            var hash = 1
            for (i in 0 until width) {
                hash = 31*hash + (pixel(i, y) and 0xffffff)
            }
            hash
        }
        return StripRows(this,rows,start,end)
    }

    companion object {
        fun plan(frame: CapturedFrame, boxes: List<Rectangle>): List<StripColumn> {
            val monitor = frame.monitor.logicalBounds
            val sx = frame.captureToLogicalX
            val w = frame.image.width
            // Round each logical offset at device DPI. The ratio measured across the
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

internal class StripRows(val column: StripColumn, val hashes: IntArray,
                         val startNs: Long = Long.MIN_VALUE, val endNs: Long = Long.MIN_VALUE) {
    fun during(start: Long, end: Long) = StripRows(column,hashes,start,end)
}

/** A caret above a paragraph and a spinner below it do not change the intervening rows. */
private class RowChanges(a: IntArray, b: IntArray) {
    val runs = mutableListOf<IntRange>()
    var count = 0
        private set
    init {
        var y = 0
        while (y < a.size) {
            if (a[y] == b[y]) { y++; continue }
            val first = y++
            while (y < a.size && a[y] != b[y]) y++
            runs += first until y
            count += y-first
        }
    }
    fun scroll(a: IntArray, b: IntArray): Int? {
        if (count == 0) return null
        val shift = ScrollEstimator.stripShift(a,b) ?: return null
        for (run in runs) for (y in run) if (y+shift in a.indices && b[y] == a[y+shift]) return -shift
        return null
    }

    fun touches(box: Rectangle) = runs.any { it.first < box.y+box.height && box.y <= it.last }

    // Broad damage still fences an uninstalled layout conservatively. It is not a scroll vote.
    fun sparse(height: Int) = count <= maxOf(12,height/20) &&
        runs.zipWithNext().count { (x,y) -> y.first-x.last > 12 } <= 3
}

/** Contradictory overlapping exposures establish no ordering. A later overlapping exposure
 * that happens to agree is not proof either; release those rows only past BOTH end times. */
internal class StripConflicts {
    private class Mark(var until: Long, val rows: BitSet = BitSet())
    private val marks = mutableMapOf<StripColumn,Mark>()

    fun verifiedFull(start: Long) { marks.entries.removeIf { it.value.until <= start } }

    fun observe(column: StripColumn, start: Long, overlapEnd: Long?, differences: List<IntRange>): BitSet? {
        marks[column]?.let { if (start >= it.until) marks.remove(column) }
        if (overlapEnd != null && differences.isNotEmpty()) {
            val mark = marks.getOrPut(column) { Mark(overlapEnd) }
            mark.until = maxOf(mark.until,overlapEnd)
            for (r in differences) mark.rows.set(r.first,r.last+1)
        }
        return marks[column]?.rows
    }
}

/** Compare absolute samples to the verified anchor. Each lane proposes its own shift;
 * the rows of each patch decide whether its fixed or shifted placement fits. */
internal class StripRegistration(frame: CapturedFrame, samples: List<StripRows>, full: Probe? = null,
                                stripArrivedLast: Boolean = true, conflicts: StripConflicts = StripConflicts()) {
    private class Lane(private val source: BufferedImage, old: StripRows, now: StripRows, overlapEnd: Long?,
                       newerFull: Boolean, conflicts: StripConflicts) {
        val column = now.column
        private val a = old.hashes
        private val b = now.hashes
        val changes = if (newerFull) null else RowChanges(a,b)
        private val proposedShift by lazy { changes?.scroll(a,b) }
        // Unordered observations can rule out a placement, but cannot authorize a move.
        val shift by lazy { if (overlapEnd == null) proposedShift else null }
        val disputed = conflicts.observe(column,now.startNs,overlapEnd,changes?.runs.orEmpty())
        fun conflictAt(box: Rectangle) = disputed?.nextSetBit(maxOf(0,box.y))?.let { it >= 0 && it < box.y+box.height } == true

        /** Called only after all row fingerprints matched at dy. Inspect the part of the
         * verified source inside the patch: texture elsewhere in the column is not evidence. */
        private fun hasMoveEvidence(box: Rectangle, dy: Int): Boolean {
            val left = maxOf(column.x,box.x)
            val right = minOf(column.x+column.width,box.x+box.width)
            if (left >= right) return false
            val y = box.y
            val end = y+box.height
            if (left == column.x && right == column.x+column.width && (y+1 until end).any { a[it] != a[y] }) return true

            val packed = IncrementalOcr.packed(source)
            fun rgb(x: Int, row: Int) = (packed?.get(row*source.width+x) ?: source.getRGB(x,row)) and 0xffffff
            val first = rgb(left,y)
            for (row in y until end) for (x in left until right) if (rgb(x,row) != first) return true

            // A one-scanline rule has no interior vertical contrast. Require BOTH ink
            // edges to travel with it, and not simply land on paper already of that colour.
            val target = y+dy
            if (box.height != 1 || left != column.x || right != column.x+column.width) return false
            if (y <= 0 || y+1 >= a.size || target <= 0 || target+1 >= b.size) return false
            if (a[y-1] != b[target-1] || a[y+1] != b[target+1]) return false
            if (a.indices.any { it != y && a[it] == a[y] } || b.indices.any { it != target && b[it] == b[target] }) return false
            return (left until right).any { x ->
                val paper = rgb(x,y-1)
                paper != first && paper == rgb(x,y+1) && rgb(x,target) != first
            }
        }

        fun offset(box: Rectangle, sampled: Boolean): Int? {
            if (conflictAt(box)) return null
            val fixed = changes?.touches(box) != true
            val dy = proposedShift ?: return if (fixed) 0 else null
            val y = box.y
            val end = y+box.height
            if (box.height <= 0 || y < 0 || end > a.size) return null
            val moved = y+dy >= 0 && end+dy <= b.size && (y until end).all { a[it] == b[it+dy] }
            return when {
                fixed && !moved -> 0
                moved && !fixed && sampled && shift != null && hasMoveEvidence(box,dy) -> dy
                else -> null // Ambiguous or uninformative: wait for full-frame verification.
            }
        }
    }
    private val lanes = samples.map { s ->
        val after = full == null || s.startNs >= full.endNs
        val before = full != null && s.endNs <= full.timeNs
        val overlapEnd = if (!before && !after && full != null) maxOf(full.endNs,s.endNs) else null
        Lane(frame.image,s.column.rows(frame.image),s,overlapEnd,before && !(after && stripArrivedLast),conflicts)
    }
    val hasConflict = lanes.any { it.disputed != null }
    val changed = hasConflict || lanes.any { (it.changes?.count ?: 0) > 0 }
    fun shifts() = lanes.filter { (it.changes?.count ?: 0) > 0 }.mapNotNull { it.shift }.distinct()

    fun conflictAt(box: Rectangle): Boolean {
        val sampled = lanes.filter { box.x < it.column.x+it.column.width && box.maxX > it.column.x }
        return sampled.ifEmpty { lanes }.any { it.conflictAt(box) }
    }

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
                          val strips: List<StripRows>, val generation: Long)

/** A stamp identifies evidence consumed by the actor, not the camera's counter at show time. */
internal class StripStamp(val generation: Long, private val fresh: (Long,List<Rectangle>) -> Boolean) {
    fun current(boxes: List<Rectangle>) = fresh(generation,boxes)
}

/** The EDT reads a single immutable snapshot. Local animations invalidate only ink that
 * intersects the changed rows in the sampled pane, including across conflated samples. */
private class StripEvidence {
    private class Snapshot(val version: Long, val global: Long, val local: Map<StripColumn,LongArray>)
    @Volatile private var latest = Snapshot(0,0,emptyMap())
    val version get() = latest.version

    fun stamp(generation: Long) = StripStamp(generation) { v, boxes ->
        val e = latest
        v == e.version || (v >= e.global && boxes.none { box ->
            val sampled = e.local.keys.filter { box.x < it.x+it.width && box.maxX > it.x }
            sampled.ifEmpty { e.local.keys.toList() }.any { col ->
                val rows = e.local.getValue(col)
                (maxOf(0,box.y) until minOf(rows.size,box.y+box.height)).any { rows[it] > v }
            }
        })
    }

    // Identical pixels from a new exposure can resolve a disputed time interval.
    fun confirm() {
        val e = latest
        latest = Snapshot(e.version+1,e.global,e.local)
    }

    /** Return true when the change should wake the fast cadence. */
    fun record(resetOrScroll: Boolean, rows: List<StripRows>, diff: List<RowChanges>): Boolean {
        val old = latest
        val next = old.version+1
        if (resetOrScroll) {
            latest = Snapshot(next,next,emptyMap())
            return true
        }
        var novel = false
        val touched = rows.indices.associate { i ->
            val col = rows[i].column
            val previous = old.local[col] ?: LongArray(0)
            col to if (diff[i].count == 0) previous else previous.copyOf(rows[i].hashes.size).also { ages ->
                for (run in diff[i].runs) for (y in run) {
                    if (ages[y] == 0L) novel = true
                    ages[y] = next
                }
            }
        }
        val fence = if (rows.indices.all { diff[it].sparse(rows[it].hashes.size) }) old.global else next
        latest = Snapshot(next,fence,touched)
        return novel
    }
}

/**
 * One primitive atomic snapshot per reading epoch: monotonic milliseconds and a rolling count.
 * The hook worker is the sole writer; packing also counts multiple intents in the same millisecond.
 * Each intent also drops a token in a conflated mailbox so an idle camera wakes at once.
 */
internal class ScrollIntentSignal(private val clock: LongSupplier = LongSupplier(System::nanoTime)) :
    AbstractCoroutineContextElement(Key) {
    private val origin = clock.asLong
    private val latest = AtomicLong()
    // trySend on a conflated channel never blocks or suspends: safe in the native hook callback.
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    @Volatile var installed = false

    fun record() {
        if (!installed) return
        val tick = (clock.asLong - origin) / NS_PER_MS + 1
        latest.set((tick shl COUNT_BITS) or ((latest.get() + 1) and COUNT_MASK))
        wakeups.trySend(Unit)
    }

    /** Suspend until the next [record] or [timeoutMs]; true when an intent arrived. The mailbox is
     * conflated, so its token may predate this call: confirm a wake-up with [recent]. */
    suspend fun awaitIntent(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { wakeups.receive() } != null

    fun recent(now: Long): Boolean {
        if (!installed) return false
        val tick = latest.get() ushr COUNT_BITS
        return tick != 0L && now - origin - (tick - 1) * NS_PER_MS < FAST_WINDOW_NS
    }

    fun count() = latest.get() and COUNT_MASK

    companion object Key : CoroutineContext.Key<ScrollIntentSignal> {
        private const val COUNT_BITS = 20
        private const val COUNT_MASK = (1L shl COUNT_BITS) - 1
        fun since(previous: Long, current: Long) = (current - previous) and COUNT_MASK
    }
}

private const val NS_PER_MS = 1_000_000L
private const val FAST_WINDOW_NS = 1_000 * NS_PER_MS
private const val FAST_INTERVAL_MS = 10L
private const val IDLE_INTERVAL_MS = 80L
private const val MAX_SKIPPED_WAIT_MS = 1L

/** The epoch owns the camera. Absolute rows can be conflated without accumulating displacement.
 * With no visible layout there is no camera or polling timer. */
internal class StripWatcher(private val scope: CoroutineScope, private val nowNs: () -> Long) {
    private val scrollIntent = scope.coroutineContext[ScrollIntentSignal]
    val changes = Channel<StripSample>(Channel.CONFLATED)
    // Independent of the paint mailbox: verifying never consumes paint evidence or waits for the EDT.
    val pacingChanges = Channel<Unit>(Channel.CONFLATED)
    @Volatile var verifyAfterNs = Long.MIN_VALUE
        private set
    @Volatile var sampledCoverage = false
        private set
    private data class Target(val anchor: Probe, val columns: List<StripColumn>)
    @Volatile private var target: Target? = null
    private var camera: Job? = null
    private val timings = StripTimings()
    private val recheck = AtomicLong()
    private val evidence = StripEvidence()
    private var cameraId = 0L
    fun stamp(generation: Long) = evidence.stamp(generation)
    fun metrics() = timings.drain(scrollIntent?.count() ?: 0L)

    fun recheckAfterVerification() { recheck.incrementAndGet() }

    @Synchronized fun requestVerification(observed: Long) {
        if (observed <= verifyAfterNs) return
        verifyAfterNs = observed
        pacingChanges.trySend(Unit)
    }

    private fun coverage(available: Boolean) {
        if (sampledCoverage == available) return
        sampledCoverage = available
        pacingChanges.trySend(Unit)
    }

    @Volatile private var displayedBoxes = emptyList<Rectangle>()
    fun displaying(boxes: List<Rectangle>) { displayedBoxes = boxes }

    @Synchronized fun watch(anchor: Probe, visible: List<Rectangle>) {
        val previous = target
        target = if (visible.isEmpty() || anchor.frame.readStrips == null) null
            else Target(anchor,StripColumn.plan(anchor.frame,visible))
        if (target?.columns != previous?.columns) coverage(false)
        if (target == null) {
            if (camera != null) cameraId++
            camera?.cancel()
            camera = null
        } else if (camera?.isActive != true) {
            val id = ++cameraId
            camera = scope.launch { sample(id) }
        }
    }

    private suspend fun sample(id: Long) {
        var previous: List<StripRows>? = null
        var previousTarget: Target? = null
        var previousCheck = -1L
        var lastChange = nowNs()
        var lastStart: Long? = null
        var wasFast = false
        while (currentCoroutineContext().isActive) {
            val plan = target ?: break
            val basis = plan.anchor.frame
            val read = basis.readStrips ?: break
            val check = recheck.get()
            val start = nowNs()
            val captured = try { read(basis,plan.columns) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ReadingLog.error("strip_capture",e)
                synchronized(this) {
                    if (cameraId != id) return
                    coverage(false)
                }
                lastStart = null
                wasFast = false
                delay(1_000)
                continue
            }
            val observed = nowNs()
            currentCoroutineContext().ensureActive()
            val rows = captured.map { if (it.startNs == Long.MIN_VALUE) it.during(start,observed) else it }
            val old = previous
            val comparable = old != null && rows.size == old.size && rows.indices.all {
                rows[it].column == old[it].column && rows[it].hashes.size == old[it].hashes.size
            }
            val base = if (comparable) checkNotNull(old) else rows.map { it.column.rows(basis.image) }
            val delta = rows.indices.map { RowChanges(base[it].hashes,rows[it].hashes) }
            val reset = !comparable && (old != null || evidence.version != 0L)
            val changed = reset || delta.any { it.count > 0 }
            val resync = plan != previousTarget || check != previousCheck
            // A recheck with identical camera pixels may be NEW evidence relative to the
            // last full grab. Fence those rows, not unrelated ink or the idle cadence.
            val reference = if (resync && !changed && comparable) rows.map { it.column.rows(basis.image) } else base
            val diff = if (reference === base) delta else rows.indices.map { RowChanges(reference[it].hashes,rows[it].hashes) }
            val damage = reset || diff.any { it.count > 0 }
            val scrolling = rows.indices.any { i -> diff[i].scroll(reference[i].hashes,rows[i].hashes) != null }
            synchronized(this) {
                if (cameraId != id) return // Cancellation may race the return from a native grab.
                if (plan.columns == target?.columns) coverage(rows.isNotEmpty() && rows.size == plan.columns.size)
                if (damage) {
                    if (evidence.record(reset || scrolling,rows,diff) && changed) lastChange = observed
                } else if (resync) evidence.confirm()
                if (changed || resync) changes.trySend(StripSample(basis,start,observed,rows,evidence.version))
                // A reset fences pending paints, but neither a reset nor the number of
                // dirty rows proves movement. The coordinator separately wakes on disputes.
                if (damage && (scrolling || displayedBoxes.any { box ->
                        val lanes = rows.indices.filter { i ->
                            val col = rows[i].column
                            box.x < col.x+col.width && box.maxX > col.x
                        }
                        lanes.ifEmpty { rows.indices.toList() }.any { diff[it].touches(box) }
                    })) requestVerification(rows.maxOfOrNull { it.endNs } ?: observed)
            }
            previous = rows
            previousTarget = plan
            previousCheck = check
            timings.record(observed - start, lastStart?.let { start - it }, wasFast)
            lastStart = start
            val pixelFast = observed - lastChange <= FAST_WINDOW_NS
            wasFast = awaitNextBatch(start, pixelFast)
        }
    }

    private suspend fun awaitNextBatch(start: Long, pixelFast: Boolean): Boolean {
        val signal = scrollIntent
        val now = nowNs()
        val fast = pixelFast || signal?.recent(now) == true
        val interval = if (fast) FAST_INTERVAL_MS else IDLE_INTERVAL_MS
        var remaining = interval - (now - start) / NS_PER_MS
        if (!fast && signal?.installed == true) {
            // While idle with visible patches, a wheel or navigation intent wakes the camera at
            // once. A conflated token older than the fast window is stale: keep waiting.
            while (remaining > MAX_SKIPPED_WAIT_MS) {
                if (signal.awaitIntent(remaining) && signal.recent(nowNs())) return true
                remaining = IDLE_INTERVAL_MS - (nowNs() - start) / NS_PER_MS
            }
        } else if (remaining > MAX_SKIPPED_WAIT_MS) {
            delay(remaining)
            return fast
        }
        // Sleeping the last millisecond costs a whole timer tick (~15.6 ms at the default Windows
        // resolution), and a batch slower than the interval needs no pause at all.
        yield()
        return fast
    }
}

/** Successful batch duration (including dispatch and hashing) and actual start-to-start gaps. */
private class StripTimings {
    private data class Timing(val capture: Long, val gap: Long?, val fast: Boolean)
    private val window = ArrayDeque<Timing>()
    private var count = 0L
    private var lastIntentCount = 0L

    @Synchronized fun record(captureNs: Long, gapNs: Long?, fast: Boolean) {
        count++
        if (window.size == 1024) window.removeFirst()
        window.addLast(Timing(captureNs, gapNs, fast))
    }

    fun drain(intentCount: Long): String {
        val (samples, reads, intents) = synchronized(this) {
            Triple(count, window.toList(), ScrollIntentSignal.since(lastIntentCount, intentCount)).also {
                count = 0
                window.clear()
                lastIntentCount = intentCount
            }
        }
        return "stripProbes=$samples scrollIntent=$intents stripCaptureMs=${medianMs(reads.map { it.capture })} " +
            "probeCadenceMs=${medianMs(reads.mapNotNull { it.gap })} " +
            "fastProbeCadenceMs=${medianMs(reads.filter { it.fast }.mapNotNull { it.gap })}"
    }

    private fun medianMs(values: List<Long>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return (sorted[(sorted.size - 1) / 2] / 2.0 + sorted[sorted.size / 2] / 2.0) / 1_000_000
    }
}
