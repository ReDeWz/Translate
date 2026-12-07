package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.telemetry.TelemetryTuning
import com.curtaintranslator.desktop.telemetry.StallWatchdog
import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.overlay.ReadingPatch
import com.curtaintranslator.desktop.overlay.PageTypography
import com.curtaintranslator.desktop.telemetry.ScanTrace
import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import java.awt.Rectangle
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.EmptyCoroutineContext

internal data class Candidate(val block: OcrTextBlock, val local: String? = null, val token: Any = Any(),
                             val physicalShift: Int = 0, private val origin: OcrTextBlock = block,
                             val inventory: PageTypography? = null, val family: Lazy<String>? = null) {
    fun follow(motion: FrameMotion): Candidate? {
        val frame = motion.from.frame
        val source = origin.bounds.physical(frame).apply { translate(0,physicalShift) }
        val dy = motion.offset(source) ?: return null
        if (dy == 0) return this
        val shift = physicalShift + dy
        // Logical coordinates are for layout/priority. Registration stays in capture pixels.
        // Preserve the renderer's floor(top)/ceil(bottom) even at a fractional monitor scale.
        fun BoundingBox.move(): BoundingBox = offsetPixels(frame,0,shift)
        return copy(physicalShift = shift,block = origin.copy(bounds = origin.bounds.move(),
            lines = origin.lines.map { line -> line.map { it.copy(bounds = it.bounds.move()) } }))
    }
}

internal data class Recognition(val candidates: List<Candidate>, val ocrBlocks: Int, val ocrMs: Long,
                                val mode: String = "full", val language: String = "",
                                val sourceBlocks: List<OcrTextBlock> = candidates.map { it.block },
                                val typography: PageTypography? = null)

private fun OcrTextBlock.wordBoxes(frame: CapturedFrame) =
    lines.flatten().map { it.bounds.physical(frame) }.ifEmpty { listOf(bounds.physical(frame)) }

/** Single writer for scene/coverage. Capture, recognition and provider/layout have independent
 * mailboxes/lifetimes. There is at most one native recognition plus one replaceable frame token.
 * A new coordinator is a new epoch (monitor, languages, provider/model or explicit rescan). */
internal class ScanCoordinator(
    private val scope: CoroutineScope,
    private val route: TranslationRoute,
    private val queue: TranslationQueue,
    private val provider: TranslationProvider,
    private val recognize: suspend (Probe) -> Recognition,
    // null awaits same-frame inventory; an empty list is a definitive no-sprite result.
    private val prepare: suspend (Probe, Candidate, String) -> List<ReadingPatch>?,
    private val view: () -> ReadingView,
    private val show: suspend (DisplayUpdate) -> Unit,
    private val status: (Boolean, Recognition?) -> Unit = { _, _ -> },
    private val automatic: () -> Boolean = { true },
    private val nowNs: () -> Long = System::nanoTime,
    // Shared by the actor, stale OCR results and matchesLatest (any thread): one comparison per frame pair.
    private val verdicts: FrameMotionVerdicts = FrameMotionVerdicts(),
) {
    private data class Exposure(val frame: Probe,val number: Long,val offeredNs: Long)
    // settled: the page had been unchanged for ScanTuning.SETTLED_NS before this exposure (not a stream).
    private data class Ticket(val revision: Long,val pageId: Long,val observation: OcrObservation,val paint: ScanPaint,
                              val paced: Boolean,val settled: Boolean = false) {
        val frame get() = observation.probe
    }
    private data class Prepared(val translation: String, val sprites: List<ReadingPatch>?)
    private sealed interface Result {
        /** The scan whose log lines the processing of this result carries, if any. */
        val scanId: Long? get() = null
        data class Ocr(val ticket: Ticket, val page: Recognition?) : Result {
            override val scanId get() = ticket.paint.id
        }
        data class Layout(val generation: Long, val source: Probe, val items: Map<Candidate,Prepared>,
                          val scan: ScanPaint?, val elapsedMs: Long) : Result {
            override val scanId get() = scan?.id
        }
        data class LayoutFailure(val generation: Long) : Result
        data class RetryLayout(val generation: Long) : Result
        data class ExpirePrediction(val since: Long) : Result
    }
    private val frames = Channel<Exposure>(Channel.CONFLATED)
    private var offered = 0L // guarded by offer's monitor, including publication to the mailbox
    private val ocr = Channel<Ticket>(Channel.CONFLATED)
    // Time of the last change after which the actor found the page settled; wakes a paced wait.
    private val settledChanges = Channel<Long>(Channel.CONFLATED)
    private val viewport = Channel<Unit>(Channel.CONFLATED)
    private val results = Channel<Result>(Channel.UNLIMITED)
    private val strips = StripWatcher(scope,nowNs)
    // Display-only state. OCR, coverage, candidate shifts and layout always use scene.anchor.
    // The newest exposure the actor has processed: set once track has decided what to show for it, just
    // before publishing, so a paint during its motion analysis still judges the displayed scene against
    // the previous one. Written only by the actor (track); read by matchesLatest on the EDT and the
    // capture thread, hence volatile.
    @Volatile private var lastFull: Probe? = null
    private val stripConflicts = StripConflicts()
    private var consumedEvidence = 0L
    private var sample: StripSample? = null
    private var registration: StripRegistration? = null
    private var stripPaint: MotionPaint? = null
    private var leaseStart: Long? = null
    private var expiry: Job? = null
    private val unverified = mutableSetOf<ReadingPatch>()
    private val concealed = mutableSetOf<ReadingPatch>()
    private var displayed: DisplayUpdate? = null
    // The newest offered probe; written under offer's monitor, read by awaitNextFullProbe and matchesLatest.
    @Volatile private var latest: Probe? = null
    private var revision = 0L
    private var pageId = 0L
    private var generation = 0L
    private var scene: ReadingScene? = null
    // Newest exposure found identical to scene.anchor, or null since the last change (actor-confined).
    private var quietNs: Long? = null
    private var traces = emptyMap<ReadingPatch,PaintTrace>()
    private var publication: String? = null
    private var publicationStartNs = 0L
    private var candidates = emptyList<Candidate>()
    private var finished = emptySet<Any>()
    private val translations = mutableMapOf<Any,String>()
    private var inventory: PageTypography? = null
    private var pageFamily: Lazy<String>? = null
    // On the same frame the layout which evicted a neighbour wins a persistent collision.
    // Try the neighbour again once (its new layout may fit), never ping-pong over one box.
    private val repairAfterOverlap = mutableSetOf<Any>()
    private val occluded = mutableSetOf<Any>()
    private var scan: ScanPaint? = null
    private var haveCoverage = false
    private data class UiStatus(val busy: Boolean, val blocks: Int?, val eligible: Int?, val ms: Long?, val language: String?)
    private var lastStatus: UiStatus? = null
    private var retryAt = Long.MAX_VALUE
    private var retryMs = 1000L
    private var layout: Job? = null
    private var viewportDemand: TranslationQueue.Subscription? = null
    private var layoutRetry: Job? = null
    private var layoutRetryMs = INITIAL_LAYOUT_RETRY_MS
    private var layoutPlan = emptyList<Any>()
    private var readingView: ReadingView? = null
    @Volatile private var missedDisplay = false
    private var reportAt = nowNs()
    private var probes = 0
    // Offer-to-processed delay of the exposures in the tracking window (actor-confined).
    private var lagSumNs = 0L
    private var lagMaxNs = 0L
    private var moved = 0
    private var hidden = 0

    init {
        scope.launch {
            val pacing = OcrPacing() // Confined to this loop, like settledAfterNs.
            var settledAfterNs = Long.MIN_VALUE
            for (wakeup in ocr) {
                var ticket = ocr.tryReceive().getOrNull() ?: wakeup
                val idleNs = nowNs()
                // The first frame and a verified scroll start at once. A paced change waits for the
                // pacing guards; a newer frame replaces it during the wait (latest wins), and a verified
                // scroll or the page settling after the change interrupts it.
                while (true) {
                    settledChanges.tryReceive().getOrNull()?.let { settledAfterNs = maxOf(settledAfterNs,it) }
                    val settled = ticket.settled || settledAfterNs >= ticket.frame.timeNs
                    val remaining = (pacing.earliestStartNs(ticket.paced,settled) ?: break) - nowNs()
                    if (remaining <= 0) break
                    @OptIn(ExperimentalCoroutinesApi::class)
                    val event = select<Any?> {
                        ocr.onReceive { it }
                        settledChanges.onReceive { it }
                        onTimeout((remaining+999_999)/1_000_000) { null }
                    } ?: break
                    if (event is Long) settledAfterNs = maxOf(settledAfterNs,event)
                    // A settle signal is sent after the ticket of its change: pick that ticket up first.
                    ticket = ocr.tryReceive().getOrNull() ?: event as? Ticket ?: ticket
                }
                // The read and its log lines carry the id of the exposure that scheduled it.
                traced(ticket.paint.id) {
                    val startNs = nowNs()
                    val start = System.nanoTime()
                    val page = try { withContext(ticket.observation) { recognize(ticket.frame) } }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { ReadingLog.error("recognition",e); null }
                    pacing.ran(ticket.paced,startNs,nowNs())
                    ReadingLog.event("event=recognition id=${ticket.paint.id} captureMs=${ticket.frame.captureMs} " +
                        "paceWaitMs=${(startNs-idleNs)/1_000_000} ocrMs=${(System.nanoTime()-start)/1_000_000} " +
                        "ocrMode=${page?.mode} ocrBlocks=${page?.ocrBlocks}")
                    results.send(Result.Ocr(ticket,page))
                }
            }
        }
        scope.launch {
            while (isActive) select<Unit> {
                frames.onReceive {
                    val exposure = frames.tryReceive().getOrNull() ?: it
                    // Each processed exposure is one scan: its tracking, the read it schedules and the
                    // layout and displays that follow log scan=<id>.
                    val id = ids.incrementAndGet()
                    traced(id) { step("tracking") { track(exposure,id) } }
                }
                strips.changes.onReceive { step("strip_tracking") { onStrip(it) } }
                results.onReceive { result -> traced(result.scanId) { step("scan_result") { accept(result) } } }
                viewport.onReceive { step("viewport") {
                    if (readingView != view()) {
                        arrange()
                        scene?.let(::watchVisible)
                    }
                } }
            }
        }
    }

    /** Runs [action] with scan=<[id]> on every log record it emits, on whichever thread it continues
     * (the EDT included); restores the caller's trace when it suspends or ends. */
    private suspend fun traced(id: Long?, action: suspend () -> Unit) {
        if (id == null) action() else withContext(ScanTrace(id)) { action() }
    }

    /** One actor step. It holds the watchdog's coordinator token while it runs, so a stuck step logs a stall. */
    private suspend fun step(stage: String, action: suspend () -> Unit) {
        StallWatchdog.busy(TelemetryTuning.COMPONENT_COORDINATOR).use {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ReadingLog.error(stage,e)
                missedDisplay = true
            }
        }
    }

    @Synchronized fun offer(frame: Probe) {
        if (latest?.let { it.timeNs > frame.timeNs } == true) return
        latest = frame
        frames.trySend(Exposure(frame,++offered,nowNs()))
    }

    /** Replaces the capture ticker's fixed delay. Wait before taking the next exposure so its
     * timestamps never include the idle wait. The exact check also covers unsampled panes. */
    suspend fun awaitNextFullProbe() {
        val full = latest ?: return
        while (true) {
            val deadline = when {
                !strips.sampledCoverage -> full.endNs + ScanTuning.FULL_VERIFY_INTERVAL_NS
                strips.verifyAfterNs > full.timeNs -> full.timeNs + ScanTuning.FULL_VERIFY_INTERVAL_NS
                else -> full.timeNs + ScanTuning.FULL_EXACT_INTERVAL_NS
            }
            val remaining = deadline - nowNs()
            if (remaining <= 0) return
            withTimeoutOrNull((remaining + 999_999L) / 1_000_000L) {
                strips.pacingChanges.receive()
            } ?: return
        }
    }

    fun viewportChanged() { viewport.trySend(Unit) }

    /** True while [frame] holds the pixels of the newest exposure the actor has PROCESSED. A probe still
     * waiting in the actor's mailbox never makes the displayed paint stale by itself: once the actor
     * processes it, motion follow, strip conflicts at visible boxes and missedDisplay decide as usual.
     * Re-checked at the final EDT handoff too: the actor can process a newer exposure while a Swing update
     * is queued. Before the first processed exposure, the newest offered probe is the only evidence. */
    fun matchesLatest(frame: Probe): Boolean {
        val current = lastFull ?: latest ?: return false
        if (current === frame) return true
        // Usually answered by the actor's own comparison of this pair, positive or negative.
        if (!verdicts.identical(frame,current)) return false
        return (lastFull ?: latest) === current
    }

    fun deferDisplay() { missedDisplay = true }

    private fun visibleBoxes(value: ReadingScene): List<Rectangle> {
        val clip = view().clip
        val sy = value.anchor.frame.captureToLogicalY
        return value.patches.map { it.box }.filter {
            it.y*sy < clip.bottomPx && it.maxY*sy > clip.topPx
        }
    }

    private fun watchVisible(value: ReadingScene) {
        strips.watch(value.anchor,visibleBoxes(value))
        displayed?.let { strips.displaying(visibleBoxes(it.scene)) }
    }

    private fun register(s: StripSample, full: Probe, stripLast: Boolean) =
        if (full.frame.sameGeometry(s.basis)) StripRegistration(full.frame,s.strips,full,stripLast,stripConflicts) else null

    private fun recheckDisputes(s: StripSample, full: Probe) {
        val motion = registration ?: return
        if (!motion.hasConflict) return
        strips.recheckAfterVerification()
        // A contradictory full grab may arrive after its strip; it didn't exist yet
        // when the camera classified the damage. Seek independent proof for affected ink.
        if (scene?.let(::visibleBoxes)?.any(motion::conflictAt) == true)
            strips.requestVerification(maxOf(full.endNs,s.strips.maxOf { it.endNs }))
    }

    private fun installStrip(s: StripSample): Boolean {
        consumedEvidence = s.generation
        val full = lastFull ?: return false
        if (s.strips.all { it.endNs <= full.timeNs && it.startNs < full.endNs }) {
            strips.recheckAfterVerification()
            return missedDisplay || displayed?.motionIsCurrent() == false
        }
        registration = register(s,full,true) ?: return missedDisplay
        recheckDisputes(s,full)
        sample = s
        stripPaint = MotionPaint(s.startedNs)
        return registration?.changed == true || unverified.isNotEmpty() || missedDisplay || displayed?.motionIsCurrent() == false
    }

    private suspend fun onStrip(s: StripSample) {
        if (installStrip(s)) publish(stripOnly = true,onset = s.observedNs)
    }

    private fun clearLease() {
        expiry?.cancel()
        leaseStart = null
        concealed.clear()
        unverified.clear()
    }

    private suspend fun track(exposure: Exposure, scanId: Long) {
        val frame=exposure.frame
        probes++
        val lag = (nowNs()-exposure.offeredNs).coerceAtLeast(0L)
        lagSumNs += lag
        lagMaxNs = maxOf(lagMaxNs,lag)
        if (frame.timeNs - reportAt >= 5_000_000_000L) {
            ReadingLog.event("event=tracking probes=$probes ${strips.metrics()} hiddenSamples=$hidden movedSamples=$moved " +
                "processLagMsAvg=${lagSumNs/probes/1_000_000} processLagMsMax=${lagMaxNs/1_000_000} windowMs=${(frame.timeNs-reportAt)/1_000_000}")
            reportAt = frame.timeNs
            probes = 0; moved = 0; hidden = 0
            lagSumNs = 0L; lagMaxNs = 0L
        }
        val old = scene
        val motion = old?.let { FrameMotion(it.anchor,frame,registration?.shifts().orEmpty(),verdicts) }
        // Record the verdict before publishing the exposure, so matchesLatest never compares this pair again.
        val unchanged = motion?.identical == true
        stripConflicts.verifiedFull(frame.timeNs)
        val pending = sample
        val wasProjected = unverified.isNotEmpty()
        // A slow full grab may arrive AFTER motion seen by the independent camera. Never
        // roll the display back to its older pixels; register the newer rows on the new base.
        if (pending == null || pending.strips.all { it.endNs <= frame.timeNs }) {
            if (wasProjected) strips.recheckAfterVerification()
            clearLease()
            sample = null
            registration = null
        } else {
            if (leaseStart?.let { frame.timeNs >= it } == true) clearLease()
            registration = register(pending,frame,false)
            recheckDisputes(pending,frame)
        }
        if (motion != null && unchanged) {
            lastFull = frame
            quietNs = frame.timeNs
            if (settled(motion.from)) settledChanges.trySend(motion.from.timeNs)
            if (missedDisplay || wasProjected || registration?.changed == true) publish()
            if (automatic() && frame.timeNs >= retryAt)
                schedule(exposure,scanId,motion,paced = true,settled = settled(motion.from))
            return
        }
        // A change that follows a settled page is not part of a stream (video, carousel, animation).
        val settledBefore = old != null && settled(old.anchor)
        quietNs = null
        revision++
        val related = motion?.related == true
        inventory = null // Positions of other OCR blocks are not evidence on the new frame.
        if (!related) pageFamily = null
        val next = mutableListOf<ReadingPatch>()
        val movedTraces = mutableMapOf<ReadingPatch,PaintTrace>()
        val movement = MotionPaint(frame.timeNs,scanId)
        if (old != null && motion != null && related) {
            for (patch in old.patches) {
                val dy = motion.offset(patch.box) ?: continue
                if (dy != 0) moved++
                val placed = if (dy == 0) patch else patch.copy(box = Rectangle(patch.box).apply { translate(0,dy) })
                next += placed
                val previous = traces[patch]
                movedTraces[placed] = if (dy == 0 && previous != null) previous
                    else PaintTrace(previous?.scan,if (dy != 0) displayed?.traces?.get(placed)?.motion ?: movement else null,
                        previous?.blockId ?: patch,previous?.sourceWords.orEmpty().map { Rectangle(it).apply { translate(0,dy) } })
            }
        }
        hidden += (old?.patches?.size ?: 0) - next.size
        val retryOccluded = occluded.isNotEmpty()
        repairAfterOverlap.retainAll(occluded)
        occluded.clear()
        val lost = installTraces(movedTraces)
        scene = ReadingScene(frame,next,route.context)
        val carried = if (motion != null && related) candidates.mapNotNull { it.follow(motion) }
            else emptyList()
        val carriedTokens = carried.mapTo(mutableSetOf()) { it.token }
        translations.keys.retainAll(carriedTokens)
        finished = finished.intersect(carriedTokens)
        candidates = carried
        if (!related) { scan = null; pageId++; retryMs = 1000L }
        publication = null
        haveCoverage = haveCoverage && motion?.fullyCovered == true
        if (!haveCoverage && (old == null || automatic()))
            schedule(exposure,scanId,motion,paced = old != null && motion?.verifiedScroll != true,settled = settledBefore)
        arrange(force = lost.any { it in carriedTokens } || retryOccluded)
        lastFull = frame
        publish()
    }

    /** A token with a lost line needs repair even if another of its lines survived.
     * Identity translations and rejected artwork never owned pixels and stay finished. */
    private fun installTraces(next: Map<ReadingPatch,PaintTrace>, replaced: Set<Any> = emptySet()): Set<Any> {
        val before = traces.values.groupingBy { it.blockId }.eachCount()
        val after = next.values.groupingBy { it.blockId }.eachCount()
        val lost = before.keys.filterTo(mutableSetOf()) { it !in replaced && after.getOrDefault(it,0) < before.getValue(it) }
        traces = next
        finished = finished - lost
        return lost
    }

    private fun reportStatus(busy: Boolean, page: Recognition?) {
        if (busy && lastStatus?.busy == true) return
        val next = UiStatus(busy,page?.ocrBlocks,page?.candidates?.size,page?.ocrMs,page?.language)
        if (next == lastStatus) return
        lastStatus = next
        status(busy,page)
    }

    private fun settled(anchor: Probe) = quietNs?.let { it - anchor.timeNs >= ScanTuning.SETTLED_NS } == true

    private fun schedule(exposure: Exposure,scanId: Long,motion: FrameMotion?,paced: Boolean,settled: Boolean = false) {
        retryAt = Long.MAX_VALUE
        reportStatus(true,null)
        ocr.trySend(Ticket(revision,pageId,OcrObservation(exposure.number,exposure.frame,motion),
            ScanPaint(scanId,exposure.frame.timeNs),paced,settled))
    }

    private suspend fun accept(result: Result) {
        when (result) {
            is Result.ExpirePrediction -> if (leaseStart == result.since) publish(stripOnly = true)
            is Result.LayoutFailure -> if (result.generation == generation) {
                val wait = layoutRetryMs
                layoutRetryMs = (wait*2).coerceAtMost(4000L)
                layoutRetry = scope.launch {
                    delay(wait)
                    results.send(Result.RetryLayout(result.generation))
                }
            }
            is Result.RetryLayout -> if (result.generation == generation) {
                arrange(force = true,retry = true)
            }
            is Result.Ocr -> {
                if (result.ticket.pageId != pageId) {
                    if (!automatic()) reportStatus(false,result.page)
                    return
                }
                val page = result.page
                val oldByBlock = candidates.associateBy { it.block }
                if (result.ticket.revision != revision) {
                    if (!automatic()) reportStatus(false,page)
                    // The newer full-frame request still owns coverage. Install ONLY the
                    // individual OCR boxes proven identical on this same page in the meantime.
                    val frame = scene?.anchor ?: return
                    val motion = FrameMotion(result.ticket.frame,frame,verdicts = verdicts)
                    val overlap = page?.candidates.orEmpty().mapNotNull { it.follow(motion) }
                    if (overlap.isNotEmpty()) {
                        scan = result.ticket.paint
                        if (pageFamily == null) pageFamily = page?.typography?.family
                        candidates += overlap.filterNot { it.block in oldByBlock }
                        arrange()
                    }
                    return
                }
                reportStatus(false,page)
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
                val authoritative = checkNotNull(page)
                val gainedInventory = inventory == null && authoritative.typography != null
                inventory = authoritative.typography
                val family = inventory?.family
                val oldFamily = pageFamily
                // A new, unevaluated vote is not proof of the old family. Do not block
                // tracking on glyph rasterization to decide whether to reuse a sprite.
                val restyle = oldFamily != null && family != null && oldFamily !== family &&
                    !(oldFamily.isInitialized() && family.isInitialized() && oldFamily.value == family.value)
                pageFamily = family
                candidates = authoritative.candidates.map { c -> oldByBlock[c.block]?.takeIf { it.local == c.local } ?: c }
                retireRegroupedWords(authoritative.sourceBlocks)
                // A verified neighbour omitted by OCR may still own a sprite. Retain its
                // source and translation for restyling, but never resurrect regrouped words.
                val owned = traces.values.mapTo(mutableSetOf()) { it.blockId }
                owned.removeAll(candidates.map { it.token }.toSet())
                candidates += oldByBlock.values.filter { it.token in owned }
                if (restyle) {
                    scene = scene?.let { ReadingScene(it.anchor,emptyList(),it.context) }
                    traces = emptyMap()
                    finished = emptySet()
                    repairAfterOverlap.clear()
                    occluded.clear()
                }
                val liveTokens = candidates.mapTo(mutableSetOf()) { it.token }
                translations.keys.retainAll(liveTokens)
                finished = finished.intersect(liveTokens)
                // Some scans contain only verified/cached lines. Count their next actual
                // visible paint too; don't substitute the time at which we installed them.
                traces = traces.mapValues { (_,previous) -> previous.copy(scan = stamp) }
                arrange(force = gainedInventory || restyle)
                publish()
            }
            is Result.Layout -> {
                if (result.generation != generation) return
                val old = scene ?: return
                val live = candidates.associateBy { it.token }
                val additions = linkedMapOf<ReadingPatch,PaintTrace>()
                val replaced = mutableSetOf<Any>()
                for ((c,prepared) in result.items) {
                    val current = live[c.token] ?: continue
                    translations[c.token] = prepared.translation
                    val sprites = prepared.sprites ?: continue
                    val dy = current.physicalShift - c.physicalShift
                    // A form/control sprite can extend outside the source word rectangle.
                    // Verify that extra space too before accepting layout that crossed motion.
                    val verified = result.source === old.anchor || sprites.all {
                        ReadingScene.samePatch(result.source.frame.image,old.anchor.frame.image,it,dy)
                    }
                    if (verified) {
                        val trace = PaintTrace(result.scan,blockId = c.token,sourceWords = current.block.wordBoxes(old.anchor.frame))
                        val placed = sprites.map { sprite ->
                            if (dy == 0) sprite else sprite.copy(box = Rectangle(sprite.box).apply { translate(0,dy) })
                        }
                        if (c.token in repairAfterOverlap && placed.any { p -> old.patches.any {
                                traces[it]?.blockId != c.token && it.box.intersects(p.box)
                            } }) {
                            occluded += c.token
                            continue
                        }
                        finished = finished + c.token
                        replaced += c.token
                        placed.forEach { additions[it] = trace }
                    } else {
                        layoutPlan = emptyList()
                    }
                }
                if (layoutPlan.isEmpty()) arrange()
                val patches = additions.keys.toList()
                if (patches.isEmpty() && traces.values.none { it.blockId in replaced }) return
                val previous = ReadingScene(old.anchor,old.patches.filterNot { traces.getValue(it).blockId in replaced },old.context)
                val merged = ReadingScene(old.anchor,patches,old.context).keepingVerified(previous)
                val lost = installTraces(merged.patches.associateWith { additions[it] ?: traces.getValue(it) },replaced)
                scene = merged
                if (lost.isNotEmpty()) {
                    repairAfterOverlap.addAll(lost)
                    arrange(force = true)
                }
                publication = "event=scan id=${result.scan?.id} engine=${route.engine} prepared=${patches.size} " +
                    "retained=${merged.patches.size-patches.size} layoutMs=${result.elapsedMs}"
                publicationStartNs = result.scan?.startNs ?: result.source.timeNs
                publish()
            }
        }
    }

    private fun retireRegroupedWords(sourceBlocks: List<OcrTextBlock>) {
        val old = scene ?: return
        val live = candidates.mapTo(mutableSetOf()) { it.token }
        val orphans = traces.values.filter { it.blockId !in live }
        if (orphans.isEmpty()) return
        val owners = sourceBlocks.map { it.bounds.physical(old.anchor.frame) to it.wordBoxes(old.anchor.frame) }
        val retired = orphans.filter { trace -> trace.sourceWords.any { word ->
            owners.any { (box,words) -> box.intersects(word) && words.any(word::sameWordArea) }
        } }.mapTo(mutableSetOf()) { it.blockId }
        if (retired.isEmpty()) return
        installTraces(traces.filterValues { it.blockId !in retired })
        scene = ReadingScene(old.anchor,old.patches.filter { it in traces },old.context)
    }

    private fun arrange(force: Boolean = false, retry: Boolean = false) {
        val frame = scene?.anchor ?: return
        val currentView = view()
        readingView = currentView
        val pending = candidates.filterNot { it.token in finished || it.token in occluded }.associateBy { it.block }
        val demandTiers = currentView.fullScreenDemand(pending.keys.toList(),route.engine)
        val wanted = demandTiers.viewport.map { pending.getValue(it) }
        val tail = demandTiers.tail.map { pending.getValue(it) }
        // Both tiers rank the subscription, so a priority change in either replaces it.
        val plan = wanted.map { it.token } + if (tail.isEmpty()) emptyList() else listOf(TAIL_TIER) + tail.map { it.token }
        if (!force && plan == layoutPlan) return
        layoutPlan = plan
        val gen = ++generation
        val known = wanted.mapNotNull { c -> (c.local ?: translations[c.token])?.let { c to it } }
        val remote = wanted.filter { it.local == null && it.token !in translations }
        val speculative = tail.filter { it.local == null && it.token !in translations }.map { it.block.text }
        val demand = queue.replaceViewport(viewportDemand,route,provider,remote.map { it.block.text },scope,
            pageId,speculative)
        viewportDemand = demand
        layout?.cancel()
        layoutRetry?.cancel()
        if (!retry) layoutRetryMs = INITIAL_LAYOUT_RETRY_MS
        // Tail-only demand is still collected; overlays are built only for viewport blocks.
        if (wanted.isEmpty() && speculative.isEmpty()) return
        val origin = scan
        val page = inventory
        val family = pageFamily
        // Layout, its prepare calls and their log lines carry the scan whose read produced the candidates.
        layout = scope.launch(origin?.let { ScanTrace(it.id) } ?: EmptyCoroutineContext) {
            suspend fun build(values: List<Pair<Candidate,String>>) {
                var start = System.nanoTime()
                var preview = true
                val patches = linkedMapOf<Candidate,Prepared>()
                for ((i,item) in values.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val (c,value) = item
                    val sprites = if (value.trim() == c.block.text.trim()) emptyList() else
                        prepare(frame,c.copy(inventory=page,family=family),value)
                    patches[c] = Prepared(value,sprites)
                    val visible = !sprites.isNullOrEmpty()
                    val elapsed = (System.nanoTime()-start)/1_000_000
                    // Do not hold the first usable pixel behind the rest of a costly cache-hit layout.
                    if ((preview && visible) || elapsed >= 16 || i == values.lastIndex) {
                        results.send(Result.Layout(gen,frame,patches.toMap(),origin,elapsed))
                        if (visible) preview = false
                        patches.clear()
                        start = System.nanoTime()
                    }
                }
            }
            try {
                coroutineScope {
                    launch {
                        demand.collect { values ->
                            build(remote.mapNotNull { c -> values[c.block.text]?.let { c to it } })
                        }
                    }
                    build(known)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ReadingLog.error("layout",e)
                results.send(Result.LayoutFailure(gen))
            }
        }.also { job -> job.invokeOnCompletion { demand.close() } }
    }

    private fun projected(value: ReadingScene): DisplayUpdate {
        val motion = registration
        if (motion == null || (!motion.changed && unverified.isEmpty()))
            return DisplayUpdate(value,traces,publication,publicationStartNs,strips.stamp(consumedEvidence))
        val visible = linkedMapOf<ReadingPatch,PaintTrace>()
        val now = nowNs()
        for (patch in value.patches) {
            val dy = motion.offset(patch.box)
            if (dy != 0) {
                unverified += patch
                if (dy == null && !motion.conflictAt(patch.box)) concealed += patch
                if (leaseStart == null) {
                    val since = checkNotNull(sample).observedNs
                    leaseStart = since
                    expiry = scope.launch {
                        delay(((since+PREDICTION_NS-nowNs()+999_999)/1_000_000).coerceAtLeast(0L))
                        results.send(Result.ExpirePrediction(since))
                    }
                }
            }
            if (dy == null || patch in concealed ||
                (patch in unverified && now-checkNotNull(leaseStart) >= PREDICTION_NS)) continue
            val trace = traces.getValue(patch)
            if (dy == 0) visible[patch] = trace
            else {
                val placed = patch.copy(box = Rectangle(patch.box).apply { translate(0,dy) })
                visible[placed] = trace.copy(motion = stripPaint)
            }
        }
        return DisplayUpdate(ReadingScene(value.anchor,visible.keys.toList(),value.context),visible,publication,publicationStartNs,
            strips.stamp(consumedEvidence))
    }

    private suspend fun publish(stripOnly: Boolean = false, onset: Long? = null) {
        val value = scene ?: return
        if (!stripOnly) watchVisible(value)
        if (!matchesLatest(value.anchor)) { missedDisplay = true; return }
        // Verification/layout can run while the camera is sampling. Rebase before handing
        // off even one display, not in a second update after showing the older frame.
        val newest = strips.changes.tryReceive().getOrNull()
        val detected = if (newest != null && installStrip(newest)) newest.observedNs else onset
        val update = projected(value)
        val changed = displayed?.scene?.patches != update.scene.patches
        if (stripOnly && !missedDisplay && !changed && displayed?.motionIsCurrent() == true) return
        step("show") {
            missedDisplay = false
            show(update)
            if (!missedDisplay) {
                publication = null
                displayed = update
                strips.displaying(visibleBoxes(update.scene))
                if (detected != null && changed) ReadingLog.event("event=motion_onset motionOnsetMs=${(nowNs()-detected)/1_000_000}")
            }
        }
    }

    companion object {
        private val ids = AtomicLong()
        private const val INITIAL_LAYOUT_RETRY_MS = 250L
        private val TAIL_TIER = Any()
        private const val PREDICTION_NS = 150_000_000L
    }
}

/** While a page keeps changing, paced reads start at most once per [ScanTuning.PACED_INTERVAL_NS] and never
 * back to back (duty-cycle guard). A change after a settled page starts as soon as the worker is free. The
 * first read and verified scrolls are not paced and do not count. Confined to the OCR loop coroutine. */
private class OcrPacing {
    private var startNs = 0L
    private var endNs: Long? = null // Of the previous paced read.

    /** Earliest start of a ticket, or null when it may start at once. */
    fun earliestStartNs(paced: Boolean, settled: Boolean): Long? {
        val end = endNs
        if (!paced || settled || end == null) return null
        return maxOf(end + (end-startNs)/ScanTuning.PACED_IDLE_DIVISOR,startNs + ScanTuning.PACED_INTERVAL_NS)
    }

    fun ran(paced: Boolean, startNs: Long, endNs: Long) {
        if (!paced) return
        this.startNs = startNs
        this.endNs = endNs
    }
}

