package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.overlay.ReadingPatch
import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import java.awt.Rectangle
import java.util.concurrent.atomic.AtomicLong

internal data class Candidate(val block: OcrTextBlock, val local: String? = null, val token: Any = Any()) {
    fun follow(motion: FrameMotion): Candidate? {
        val frame = motion.from.frame
        val dy = motion.offset(block.bounds.physical(frame)) ?: return null
        if (dy == 0) return this
        val offset = dy * frame.captureToLogicalY
        fun BoundingBox.move() = copy(top = top+offset,bottom = bottom+offset)
        return copy(block = block.copy(bounds = block.bounds.move(),
            lines = block.lines.map { line -> line.map { it.copy(bounds = it.bounds.move()) } }))
    }
}

internal data class Recognition(val candidates: List<Candidate>, val ocrBlocks: Int, val ocrMs: Long,
                                val mode: String = "full", val language: String = "")
/** Single writer for scene/coverage. Capture, recognition and provider/layout have independent
 * mailboxes/lifetimes. There is at most one native recognition plus one replaceable frame token.
 * A new coordinator is a new epoch (monitor, languages, provider/model or explicit rescan). */
internal class ScanCoordinator(
    private val scope: CoroutineScope,
    private val route: TranslationRoute,
    private val queue: TranslationQueue,
    private val provider: TranslationProvider,
    private val recognize: suspend (Probe) -> Recognition,
    private val prepare: suspend (Probe, Candidate, String) -> List<ReadingPatch>,
    private val view: () -> ReadingView,
    private val show: suspend (DisplayUpdate) -> Unit,
    private val status: (Boolean, Recognition?) -> Unit = { _, _ -> },
    private val automatic: () -> Boolean = { true },
    private val nowNs: () -> Long = System::nanoTime,
) {
    private data class Ticket(val revision: Long, val pageId: Long, val frame: Probe, val paint: ScanPaint)
    private sealed interface Result {
        data class Ocr(val ticket: Ticket, val page: Recognition?) : Result
        data class Layout(val generation: Long, val source: Probe, val items: Map<Candidate,List<ReadingPatch>>,
                          val scan: ScanPaint?, val elapsedMs: Long) : Result
    }
    private val frames = Channel<Probe>(Channel.CONFLATED)
    private val ocr = Channel<Ticket>(Channel.CONFLATED)
    private val viewport = Channel<Unit>(Channel.CONFLATED)
    private val results = Channel<Result>(Channel.UNLIMITED)
    @Volatile private var latest: Probe? = null
    @Volatile private var exactPair: Pair<Probe,Probe>? = null
    private var revision = 0L
    private var pageId = 0L
    private var generation = 0L
    private var scene: ReadingScene? = null
    private var traces = emptyMap<ReadingPatch,PaintTrace>()
    private var publication: String? = null
    private var publicationStartNs = 0L
    private var candidates = emptyList<Candidate>()
    private var finished = emptySet<Any>()
    private var scan: ScanPaint? = null
    private var haveCoverage = false
    private var retryAt = Long.MAX_VALUE
    private var retryMs = 1000L
    private var layout: Job? = null
    private var layoutPlan = emptyList<Any>()
    private var readingView: ReadingView? = null
    @Volatile private var missedDisplay = false
    private var reportAt = System.nanoTime()
    private var probes = 0
    private var moved = 0
    private var hidden = 0

    init {
        scope.launch {
            for (wakeup in ocr) {
                val ticket = ocr.tryReceive().getOrNull() ?: wakeup
                val start = System.nanoTime()
                val page = try { recognize(ticket.frame) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { ReadingLog.error("recognition",e); null }
                ReadingLog.event("event=recognition id=${ticket.paint.id} captureMs=${ticket.frame.captureMs} " +
                    "ocrMs=${(System.nanoTime()-start)/1_000_000} ocrMode=${page?.mode} ocrBlocks=${page?.ocrBlocks}")
                results.send(Result.Ocr(ticket,page))
            }
        }
        scope.launch {
            while (isActive) select<Unit> {
                frames.onReceive { track(frames.tryReceive().getOrNull() ?: it) }
                results.onReceive { accept(it) }
                viewport.onReceive { if (readingView != view()) arrange() }
            }
        }
    }

    @Synchronized fun offer(frame: Probe) {
        if (latest?.let { it.timeNs > frame.timeNs } == true) return
        latest = frame
        frames.trySend(frame)
    }

    fun viewportChanged() { viewport.trySend(Unit) }

    /** Re-check at the final EDT handoff too: a capture can overtake a queued Swing update. */
    fun matchesLatest(frame: Probe): Boolean {
        val current = latest ?: return false
        if (current === frame || exactPair?.let { it.first === frame && it.second === current } == true) return true
        if (!FrameMotion(frame,current).identical) return false
        exactPair = frame to current
        return latest === current
    }

    fun deferDisplay() { missedDisplay = true }

    private suspend fun track(frame: Probe) {
        probes++
        if (frame.timeNs - reportAt >= 5_000_000_000L) {
            ReadingLog.event("event=tracking probes=$probes hiddenSamples=$hidden movedSamples=$moved windowMs=${(frame.timeNs-reportAt)/1_000_000}")
            reportAt = frame.timeNs
            probes = 0; moved = 0; hidden = 0
        }
        val old = scene
        val motion = old?.let { FrameMotion(it.anchor,frame) }
        if (motion?.identical == true) {
            exactPair = motion.from to frame
            if (missedDisplay) publish()
            if (automatic() && frame.timeNs >= retryAt) schedule(frame)
            return
        }
        revision++
        val related = motion?.related == true
        val next = mutableListOf<ReadingPatch>()
        val movedTraces = mutableMapOf<ReadingPatch,PaintTrace>()
        val movement = MotionPaint(frame.timeNs)
        if (old != null && motion != null && related) {
            for (patch in old.patches) {
                val dy = motion.offset(patch.box) ?: continue
                if (dy != 0) moved++
                val placed = if (dy == 0) patch else patch.copy(box = Rectangle(patch.box).apply { translate(0,dy) })
                next += placed
                val previous = traces[patch]
                movedTraces[placed] = if (dy == 0 && previous != null) previous
                    else PaintTrace(previous?.scan,movement.takeIf { dy != 0 },previous?.blockId ?: patch)
            }
        }
        hidden += (old?.patches?.size ?: 0) - next.size
        traces = movedTraces
        scene = ReadingScene(frame,next,route.context)
        val carried = if (motion != null && related) candidates.mapNotNull { it.follow(motion) }
            else emptyList()
        finished = finished.intersect(carried.map { it.token }.toSet())
        candidates = carried
        if (!related) { scan = null; pageId++; retryMs = 1000L }
        publication = null
        haveCoverage = haveCoverage && motion?.fullyCovered == true
        if (!haveCoverage && (old == null || automatic())) schedule(frame)
        arrange()
        publish()
    }

    private fun schedule(frame: Probe) {
        retryAt = Long.MAX_VALUE
        status(true,null)
        ocr.trySend(Ticket(revision,pageId,frame,ScanPaint(ids.incrementAndGet(),frame.timeNs)))
    }

    private suspend fun accept(result: Result) {
        when (result) {
            is Result.Ocr -> {
                if (result.ticket.pageId != pageId) {
                    if (!automatic()) status(false,result.page)
                    return
                }
                val page = result.page
                val oldByBlock = candidates.associateBy { it.block }
                if (result.ticket.revision != revision) {
                    if (!automatic()) status(false,page)
                    // The newer full-frame request still owns coverage. Install ONLY the
                    // individual OCR boxes proven identical on this same page in the meantime.
                    val frame = scene?.anchor ?: return
                    val motion = FrameMotion(result.ticket.frame,frame)
                    val overlap = page?.candidates.orEmpty().mapNotNull { it.follow(motion) }
                    if (overlap.isNotEmpty()) {
                        scan = result.ticket.paint
                        candidates += overlap.filterNot { it.block in oldByBlock }
                        arrange()
                    }
                    return
                }
                status(false,page)
                val stamp = result.ticket.paint
                haveCoverage = page != null && page.ocrBlocks > 0
                publication = "event=scan id=${stamp.id} pair=${route.source}-${route.target} engine=${route.engine} " +
                    "ocrBlocks=${page?.ocrBlocks ?: 0} eligible=${page?.candidates?.size ?: 0} prepared=0 retained=${traces.size}"
                publicationStartNs = stamp.startNs
                if (!haveCoverage) {
                    retryAt = nowNs()+retryMs*1_000_000
                    retryMs = (retryMs*2).coerceAtMost(15_000L)
                    publish()
                    return
                }
                retryMs = 1000L
                scan = result.ticket.paint
                candidates = checkNotNull(page).candidates.map { c -> oldByBlock[c.block]?.takeIf { it.local == c.local } ?: c }
                finished = finished.intersect(candidates.map { it.token }.toSet())
                // Some scans contain only verified/cached lines. Count their next actual
                // visible paint too; don't substitute the time at which we installed them.
                traces = traces.mapValues { (_,previous) -> previous.copy(scan = stamp) }
                arrange()
                publish()
            }
            is Result.Layout -> {
                if (result.generation != generation) return
                val old = scene ?: return
                val live = candidates.associateBy { it.token }
                val additions = linkedMapOf<ReadingPatch,PaintTrace>()
                for ((c,sprites) in result.items) {
                    val current = live[c.token] ?: continue
                    val dy = current.block.bounds.physical(old.anchor.frame).y - c.block.bounds.physical(result.source.frame).y
                    // A form/control sprite can extend outside the source word rectangle.
                    // Verify that extra space too before accepting layout that crossed motion.
                    val verified = result.source === old.anchor || sprites.all {
                        ReadingScene.samePatch(result.source.frame.image,old.anchor.frame.image,it,dy)
                    }
                    if (verified) {
                        finished = finished + c.token
                        val trace = PaintTrace(result.scan,blockId = c.token)
                        for (sprite in sprites) {
                            val placed = if (dy == 0) sprite else sprite.copy(box = Rectangle(sprite.box).apply { translate(0,dy) })
                            additions[placed] = trace
                        }
                    } else {
                        layoutPlan = emptyList()
                    }
                }
                if (layoutPlan.isEmpty()) arrange()
                val patches = additions.keys.toList()
                if (patches.isEmpty()) return
                val merged = ReadingScene(old.anchor,patches,old.context).keepingVerified(old)
                traces = merged.patches.associateWith { additions[it] ?: traces.getValue(it) }
                scene = merged
                publication = "event=scan id=${result.scan?.id} engine=${route.engine} prepared=${patches.size} " +
                    "retained=${merged.patches.size-patches.size} layoutMs=${result.elapsedMs}"
                publicationStartNs = result.scan?.startNs ?: result.source.timeNs
                publish()
            }
        }
    }

    private fun arrange() {
        val frame = scene?.anchor ?: return
        val currentView = view()
        readingView = currentView
        val pending = candidates.filterNot { it.token in finished }.associateBy { it.block }
        val wanted = currentView.prioritize(pending.keys.toList()).map { pending.getValue(it) }
        val plan = wanted.map { it.token }
        if (plan == layoutPlan) return
        layoutPlan = plan
        val gen = ++generation
        layout?.cancel()
        if (wanted.isEmpty()) return
        val origin = scan
        layout = scope.launch {
            suspend fun build(values: List<Pair<Candidate,String>>) {
                var start = System.nanoTime()
                var preview = true
                val patches = linkedMapOf<Candidate,List<ReadingPatch>>()
                for ((i,item) in values.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val (c,value) = item
                    val sprites = if (value.trim().equals(c.block.text.trim(),ignoreCase=true)) emptyList() else prepare(frame,c,value)
                    patches[c] = sprites
                    val elapsed = (System.nanoTime()-start)/1_000_000
                    // Do not hold the first usable pixel behind the rest of a costly cache-hit layout.
                    if ((preview && sprites.isNotEmpty()) || elapsed >= 16 || i == values.lastIndex) {
                        results.send(Result.Layout(gen,frame,patches.toMap(),origin,elapsed))
                        if (sprites.isNotEmpty()) preview = false
                        patches.clear()
                        start = System.nanoTime()
                    }
                }
            }
            try {
                coroutineScope {
                    val remote = wanted.filter { it.local == null }
                    launch {
                        queue.resolve(route,provider,remote.map { it.block.text }, owner = scope) { values ->
                            build(remote.mapNotNull { c -> values[c.block.text]?.let { c to it } })
                        }
                    }
                    build(wanted.mapNotNull { c -> c.local?.let { c to it } })
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { ReadingLog.error("layout",e) }
        }
    }

    private suspend fun publish() {
        val value = scene ?: return
        if (!matchesLatest(value.anchor)) { missedDisplay = true; return }
        missedDisplay = false
        show(DisplayUpdate(value,traces,publication,publicationStartNs))
        if (!missedDisplay) publication = null
    }

    companion object { private val ids = AtomicLong() }
}

