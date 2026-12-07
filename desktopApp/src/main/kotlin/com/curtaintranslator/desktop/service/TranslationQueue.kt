package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.translation.FastWebTranslationProvider
import com.curtaintranslator.desktop.translation.PersistentTranslationCache
import com.curtaintranslator.desktop.translation.ProviderError
import com.curtaintranslator.desktop.translation.ProviderErrorKind
import com.curtaintranslator.desktop.translation.ProviderHealth
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.translation.TranslationEngineType.*
import com.curtaintranslator.desktop.translation.TranslationTuning
import com.curtaintranslator.desktop.translation.logProviderError
import com.curtaintranslator.desktop.translation.translateWithReport
import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.translation.LanguageFilter
import com.curtaintranslator.shared.translation.TranslationCache
import com.curtaintranslator.shared.translation.TranslationProvider
import java.io.IOException
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

internal data class ReadingView(val y: Float, val height: Float, val direction: CurtainDirection, val band: Float) {
    val clip get() = CurtainGeometry.computeTranslatedClip(y, height, direction, band)

    fun prioritize(blocks: List<OcrTextBlock>): List<OcrTextBlock> =
        fullScreenDemand(blocks, OLLAMA_LOCAL).viewport

    fun fullScreenDemand(blocks: List<OcrTextBlock>, engine: TranslationEngineType): FullScreenDemand {
        val visible = clip
        val lookahead = (height * 0.12f).coerceAtMost(144f)
        val valid = blocks.filter { it.bounds.isValid }
        val (viewport, tail) = valid.partition { b ->
            b.bounds.top < visible.bottomPx + lookahead && b.bounds.bottom > visible.topPx - lookahead
        }
        val bySide = compareBy<OcrTextBlock> { !CurtainGeometry.intersectsClip(it.bounds, visible) }
        val byDistance = compareBy<OcrTextBlock> { maxOf(it.bounds.top - y, y - it.bounds.bottom, 0f) }
        return FullScreenDemand(
            viewport.sortedWith(bySide.then(byDistance)),
            if (engine == OLLAMA_LOCAL) emptyList() else
                tail.filter { it.bounds.bottom > 0f && it.bounds.top < height }.sortedWith(byDistance),
        )
    }
}

internal data class FullScreenDemand(val viewport: List<OcrTextBlock>, val tail: List<OcrTextBlock>)

internal data class TranslationRoute(val source: String, val target: String, val engine: TranslationEngineType,
                                    val model: String = "", val credentialRevision: Long = 0) {
    // Opaque namespace for TranslationCache only. Never send it as a language code to a provider.
    val namespace = "${engine.name}:$credentialRevision:${model.length}:$model:$source"
    val context = "$namespace->$target"
}

/** One normalized in-flight key, irrespective of how many frame/viewport subscribers want it.
 * Only dispatched batches outlive their subscribers. Queued priorities belong to live views.
 * Viewport keys coalesce for [coalescingWindowMs] and go out in viewport-only requests. Off-viewport
 * (tail) keys use at most one request per engine, of at most ten keys, and only while no viewport key
 * waits; a viewport batch that finds every lane busy takes the lane of the in-flight tail request,
 * whose keys are requeued and whose reply is never cached; if that is not enough, in-flight viewport
 * requests whose keys left every viewport give their lanes up (their replies are still cached), with
 * at most lanes + 2 requests in flight per engine. After a viewport replacement the first viewport
 * request carries only the keys nearest the curtain. A final provider failure (auth, quota,
 * missing model) stops every request through that provider instance until [resetHealth]. */
internal class TranslationQueue(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = SYSTEM_NOW_MS,
    private val batchTime: (TranslationRoute, Long) -> Unit = { _, _ -> },
    private val coalescingWindowMs: Long = DEFAULT_COALESCING_WINDOW_MS,
    private val diskCache: PersistentTranslationCache? = null,
) {
    // Keep trailing-lambda callers of the previous constructor source-compatible.
    constructor(scope: CoroutineScope, nowMs: () -> Long = SYSTEM_NOW_MS, onBatch: (TranslationRoute, Long) -> Unit) :
        this(scope, nowMs, onBatch, DEFAULT_COALESCING_WINDOW_MS)

    private data class Key(val route: TranslationRoute, val text: String)
    private data class Retry(val delay: Long, val until: Long)
    private data class Tail(val pageSignature: Long, val texts: List<String>)
    private data class PageKey(val owner: CoroutineScope, val route: TranslationRoute, val signature: Long)
    // Only batch requests that use the same provider instance and cancellation owner.
    private class DispatchGroup(val route: TranslationRoute, val provider: TranslationProvider, val owner: CoroutineScope) {
        override fun equals(other: Any?) = other is DispatchGroup && route == other.route &&
            provider === other.provider && owner === other.owner

        override fun hashCode() = (route.hashCode() * 31 + System.identityHashCode(provider)) * 31 +
            System.identityHashCode(owner)
    }
    private class Demand(val subscriber: Job?, val texts: MutableSet<String>, val viewport: Set<String>) {
        val isLive get() = subscriber?.isActive != false
    }
    private class Batch(val texts: List<String>, val queuedAt: Long, val tail: Boolean = false) {
        var job: Job? = null
        var abandoned = false
        /** Its lane went to a viewport batch: whatever this request returns is dropped. */
        var preempted = false
        /** Its keys left every live viewport: it no longer holds a lane, but its reply is still cached. */
        var released = false
    }
    private class Flight(val batch: Batch, val group: DispatchGroup, val pending: Pending)
    private class Pending {
        val demands = linkedSetOf<Demand>()
        val queuedAt = mutableMapOf<String, Long>()
        val batches = mutableSetOf<Batch>()
        /** The viewport was replaced: its next viewport batch carries only the keys nearest the curtain. */
        var smallFirst = false
        lateinit var worker: Job
    }

    private val lock = Any()
    private val cache = TranslationCache(1200)
    private val pendingGroups = mutableMapOf<DispatchGroup, Pending>()
    private val flights = mutableSetOf<Key>()
    // Requests holding one of the engine's lanes, and every request in flight (released ones too).
    private val running = mutableMapOf<TranslationEngineType, Int>()
    private val inFlight = mutableMapOf<TranslationEngineType, Int>()
    // In-flight tail requests in start order, across groups; at most one per engine.
    private val tailFlights = mutableListOf<Flight>()
    // In-flight viewport requests that still hold a lane, in start order, across groups.
    private val viewportFlights = mutableListOf<Flight>()
    private val retries = LinkedHashMap<Key, Retry>()
    private val tailPages = LinkedHashMap<PageKey, MutableSet<String>>(16, 0.75f, true)
    private var webCooldown = Long.MIN_VALUE
    private val version = MutableStateFlow(0L)
    // Provider instances that hit a final failure: they get no request until resetHealth().
    private val blocked = Collections.newSetFromMap(IdentityHashMap<TranslationProvider, Boolean>())
    private val _health = MutableStateFlow(HEALTHY)

    /** Per-engine provider health, for the panel. A success turns an engine back to [ProviderHealth.Ok]. */
    val health: StateFlow<Map<TranslationEngineType, ProviderHealth>> = _health.asStateFlow()

    /** Lets providers stopped by a final failure try again, e.g. after the user changed the key or model. */
    fun resetHealth() {
        synchronized(lock) {
            blocked.clear()
            _health.value = HEALTHY
            version.value++
        }
        ReadingLog.event("event=provider_health_reset")
    }

    /** One engine's load: requests in flight (released ones too), lanes they hold and lanes it has. */
    data class EngineLoad(val engine: TranslationEngineType, val requests: Int, val busyLanes: Int, val lanes: Int)

    /** [pendingKeys] wait for a request; [inFlightKeys] are in a request that has not returned yet. */
    data class Stats(val pendingKeys: Int, val inFlightKeys: Int, val engines: List<EngineLoad>)

    /** Read-only snapshot for the debug panel, taken under the queue lock without changing anything. Any thread. */
    fun stats(): Stats = synchronized(lock) {
        var pendingKeys = 0
        for (work in pendingGroups.values) pendingKeys += work.queuedAt.size
        val engines = TranslationEngineType.entries.map { engine ->
            EngineLoad(engine, inFlight.getOrDefault(engine, 0), running.getOrDefault(engine, 0), concurrency(engine))
        }
        Stats(pendingKeys, flights.size, engines)
    }

    internal class Subscription(
        val collect: suspend (suspend (Map<String,String>) -> Unit) -> Unit,
        val close: () -> Unit,
    )

    /** Emits deltas by original spelling. Pass texts in viewport priority order. */
    suspend fun resolve(route: TranslationRoute, provider: TranslationProvider, texts: List<String>,
                        owner: CoroutineScope = scope, deliver: suspend (Map<String,String>) -> Unit) {
        currentCoroutineContext().ensureActive()
        subscribe(route,provider,texts,owner,currentCoroutineContext()[Job],null,null).collect(deliver)
    }

    /** Replace the subscription under the dispatch lock, before cancelling layout. A worker
     * can see the old viewport or the new one, never their union or a gap between them. */
    fun replaceViewport(previous: Subscription?, route: TranslationRoute, provider: TranslationProvider,
                        texts: List<String>, owner: CoroutineScope): Subscription =
        subscribe(route,provider,texts,owner,owner.coroutineContext[Job],previous,null)

    /** Tail is speculative. Use a page signature stable across viewport replacements in this owner. */
    fun replaceViewport(previous: Subscription?, route: TranslationRoute, provider: TranslationProvider,
                        texts: List<String>, owner: CoroutineScope, pageSignature: Long,
                        tail: List<String>): Subscription =
        subscribe(route,provider,texts,owner,owner.coroutineContext[Job],previous,Tail(pageSignature, tail))

    private fun subscribe(route: TranslationRoute, provider: TranslationProvider, texts: List<String>,
                          owner: CoroutineScope, subscriber: Job?, previous: Subscription?,
                          tail: Tail?): Subscription {
        val bypass = linkedMapOf<String,String>()
        fun eligible(input: List<String>): MutableMap<String, List<String>> =
            input.distinct().groupBy(cache::normalize).filterTo(linkedMapOf()) { (normalized, originals) ->
                val translatable = route.source != route.target && LanguageFilter.hasTranslatableText(normalized, route.source)
                if (!translatable) originals.forEach { bypass[it] = it }
                translatable
            }
        val aliases = eligible(texts)
        val viewport = aliases.keys.toSet()
        val speculative = if (tail == null || route.engine == OLLAMA_LOCAL) emptyMap() else eligible(tail.texts)
        owner.coroutineContext.ensureActive()
        val group = DispatchGroup(route, provider, owner)
        val (pending, demand) = synchronized(lock) {
            if (tail != null && speculative.isNotEmpty()) {
                val page = PageKey(owner, route, tail.pageSignature)
                val admitted = tailPages.getOrPut(page) { mutableSetOf() }
                while (tailPages.size > MAX_TAIL_PAGES) tailPages.remove(tailPages.keys.first())
                for ((text, originals) in speculative) {
                    if (text in viewport) {
                        aliases[text] = (aliases.getValue(text) + originals).distinct()
                    } else if (text in admitted || (admitted.size < MAX_PAGE_TAIL && admitted.add(text))) {
                        aliases[text] = originals
                    }
                }
            }
            if (aliases.isEmpty()) {
                previous?.close?.invoke()
                return Subscription({ deliver -> if (bypass.isNotEmpty()) deliver(bypass) },{})
            }
            val demand = Demand(subscriber, aliases.keys.toMutableSet(), viewport)
            val work = pendingGroups.getOrPut(group) {
                Pending().also { state ->
                    state.worker = owner.launch(start = CoroutineStart.LAZY) { dispatch(group, state) }
                    state.worker.invokeOnCompletion { synchronized(lock) { version.value++ } }
                }
            }
            work.demands += demand
            // Only a replacement is a viewport change; a session's first viewport keeps normal batches.
            if (previous != null && viewport.isNotEmpty()) work.smallFirst = true
            previous?.close?.invoke()
            val now = nowMs()
            for (text in demand.texts) {
                if (Key(route, text) !in flights) work.queuedAt.putIfAbsent(text, now)
            }
            version.value++
            work to demand
        }
        fun detach(deliveryFailed: Boolean) {
            val (empty, abandonedJobs) = synchronized(lock) {
                if (!pending.demands.remove(demand)) return
                val empty = pending.demands.isEmpty()
                if (empty) pendingGroups.remove(group)
                // Preserve ages only for continuously wanted keys, even when dispatch hasn't run.
                else pending.queuedAt.keys.retainAll(pending.demands.flatMap { it.texts }.toSet())
                val abandonedJobs = if (deliveryFailed) pending.batches.mapNotNull { batch ->
                    // A preview failure releases its outstanding I/O unless another
                    // subscriber still needs a key from the same indivisible batch.
                    val shared = pendingGroups.any { (other, work) ->
                        other.route == route && work.demands.any { subscriber ->
                            subscriber.isLive && batch.texts.any { it in subscriber.texts }
                        }
                    }
                    if (shared || batch.texts.none { it in demand.texts }) null
                    else { batch.abandoned = true; batch.job }
                } else emptyList()
                version.value++
                empty to abandonedJobs
            }
            if (empty) pending.worker.cancel()
            abandonedJobs.forEach { it.cancel() }
        }
        pending.worker.start()
        return Subscription({ deliver ->
            var deliveryFailed = false
            try {
                if (bypass.isNotEmpty()) deliver(bypass)
                var initial = true
                while (true) {
                    currentCoroutineContext().ensureActive()
                    owner.coroutineContext.ensureActive()
                    val hits = linkedMapOf<String, String>()
                    val (seen, finished) = synchronized(lock) {
                        demand.texts.removeAll { text ->
                            val value = cached(route, text) ?: return@removeAll false
                            aliases.getValue(text).forEach { hits[it] = value }
                            true
                        }
                        version.value to demand.texts.isEmpty()
                    }
                    if (initial) {
                        ReadingLog.event("event=cache_lookup engine=${route.engine} requested=${aliases.values.sumOf { it.size } + bypass.size} cacheHits=${hits.size}")
                        initial = false
                    }
                    if (hits.isNotEmpty()) deliver(hits)
                    if (finished) break
                    owner.coroutineContext.ensureActive()
                    version.first { it != seen }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                deliveryFailed = true
                throw e
            } finally { detach(deliveryFailed) }
        },{ detach(false) })
    }

    // Called with the queue lock held, just like the shared memory LRU.
    private fun cached(route: TranslationRoute, text: String, wakeCollectors: Boolean = false): String? =
        cache.get(route.namespace, route.target, text) ?: diskCache?.get(route, text)?.also {
            cache.put(route.namespace, route.target, text, it)
            if (wakeCollectors) version.value++
        }

    private fun due(route: TranslationRoute, text: String) = maxOf(
        retries[Key(route, text)]?.until ?: Long.MIN_VALUE,
        if (route.engine == FAST_WEB) webCooldown else Long.MIN_VALUE,
    )

    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    private suspend fun dispatch(group: DispatchGroup, pending: Pending) {
        val route = group.route
        while (currentCoroutineContext().isActive) {
            var wakeAt = Long.MAX_VALUE
            var diskLoading = false
            val batches = mutableListOf<Batch>()
            val preempted = mutableListOf<Job>()
            val seen = synchronized(lock) {
                if (pending.demands.isEmpty()) return
                // A provider stopped by a final failure keeps its demand queued until resetHealth().
                if (group.provider !in blocked) run {
                    val now = nowMs()
                    // Preserve each live viewport's supplied priority order. Overlapping
                    // views contribute a key once; canceled views no longer rank it.
                    val viewport = linkedSetOf<String>()
                    val tail = linkedSetOf<String>()
                    for (demand in pending.demands) {
                        if (!demand.isLive) continue
                        for (text in demand.texts) {
                            if (text in demand.viewport) viewport += text else tail += text
                        }
                    }
                    val wanted = LinkedHashSet(viewport).apply { addAll(tail) }
                    wanted.removeAll { text ->
                        Key(route, text) in flights || cached(route, text, wakeCollectors = true) != null
                    }
                    pending.queuedAt.keys.retainAll(wanted)
                    // The lookups above start the disk load. While it runs, an empty disk index is no
                    // evidence of a miss: hold keys for the load, at most DISK_LOAD_WAIT_MS each.
                    diskLoading = diskCache?.isLoading == true
                    val readyViewport = mutableListOf<String>()
                    val readyTail = mutableListOf<String>()
                    var viewportFlush = Long.MAX_VALUE
                    var tailFlush = Long.MAX_VALUE
                    for (text in wanted) {
                        val retry = retries[Key(route, text)]
                        val queuedAt = pending.queuedAt.getOrPut(text) { retry?.let { it.until - it.delay } ?: now }
                        val due = due(route, text)
                        if (due > now) {
                            wakeAt = minOf(wakeAt, due)
                        } else {
                            // Backoff already held these keys; do not extend it with another window.
                            val window = if (due > queuedAt) due else queuedAt + coalescingWindowMs
                            val flush = if (diskLoading) maxOf(window, queuedAt + TranslationTuning.DISK_LOAD_WAIT_MS) else window
                            if (text in viewport) {
                                readyViewport += text
                                viewportFlush = minOf(viewportFlush, flush)
                            } else {
                                readyTail += text
                                tailFlush = minOf(tailFlush, flush)
                            }
                        }
                    }
                    fun reserve(keys: List<String>, tail: Boolean) {
                        val oldest = keys.minOf { pending.queuedAt.remove(it)!! }
                        keys.forEach { flights += Key(route, it) }
                        val batch = Batch(keys, oldest, tail)
                        (if (tail) tailFlights else viewportFlights) += Flight(batch, group, pending)
                        batches += batch
                        pending.batches += batch
                        running[route.engine] = running.getOrDefault(route.engine, 0) + 1
                        inFlight[route.engine] = inFlight.getOrDefault(route.engine, 0) + 1
                    }
                    // Viewport batches carry visible text only and never wait for tail work: with
                    // every lane busy, the most recent tail request gives its lane up, and then
                    // requests whose keys left every viewport give theirs up too.
                    var viewportWaiting = readyViewport.isNotEmpty()
                    if (viewportWaiting && viewportFlush <= now) {
                        val ready = viewportBatches(pending, route.engine, readyViewport)
                        if (ready.size > slots(route.engine)) preemptTail(route.engine)?.job?.let { preempted += it }
                        if (ready.size > slots(route.engine)) releaseStaleLanes(route.engine, ready.size - slots(route.engine))
                        val slots = slots(route.engine)
                        val sent = ready.take(slots.coerceAtLeast(0))
                        sent.forEach { reserve(it, tail = false) }
                        if (sent.isNotEmpty()) pending.smallFirst = false
                        viewportWaiting = ready.size > slots
                    } else if (viewportWaiting) {
                        wakeAt = minOf(wakeAt, viewportFlush)
                    }
                    // Tail is speculative: one request at a time, at most MAX_TAIL_BATCH keys, and only
                    // while no live viewport of this engine is waiting for a lane or its window.
                    val tailBusy = tailFlights.any { it.group.route.engine == route.engine }
                    if (readyTail.isNotEmpty() && !viewportWaiting && !tailBusy && slots(route.engine) > 0 &&
                        !otherViewportWaiting(group, now)) {
                        if (tailFlush <= now) reserve(partition(route.engine, readyTail).first().take(MAX_TAIL_BATCH), true)
                        else wakeAt = minOf(wakeAt, tailFlush)
                    }
                    if (batches.isNotEmpty()) version.value++
                }
                version.value
            }
            preempted.forEach { it.cancel() }
            // ATOMIC releases every reserved slot even if the owner was canceled just
            // before launch. The check inside request precedes any provider access.
            for (batch in batches) {
                val job = group.owner.launch(start = CoroutineStart.ATOMIC) { request(group, pending, batch) }
                val abandoned = synchronized(lock) { batch.job = job; batch.abandoned || batch.preempted }
                if (abandoned) job.cancel()
            }
            if (wakeAt == Long.MAX_VALUE) awaitChange(seen, diskLoading)
            else withTimeoutOrNull((wakeAt - nowMs()).coerceAtLeast(1L)) { awaitChange(seen, diskLoading) }
        }
    }

    /** Returns on the next queue change or, while [diskLoading], when the disk load completes. */
    private suspend fun awaitChange(seen: Long, diskLoading: Boolean) {
        val disk = diskCache
        if (!diskLoading || disk == null) version.first { it != seen }
        else merge(version.filter { it != seen }.map { }, flow { disk.awaitLoaded(); emit(Unit) }).first()
    }

    // Called with the queue lock held. Another group's viewport of this engine has a key ready to send.
    private fun otherViewportWaiting(group: DispatchGroup, now: Long) = pendingGroups.any { (other, work) ->
        other != group && other.route.engine == group.route.engine && other.provider !in blocked &&
            work.demands.any { demand ->
            demand.isLive && demand.viewport.any { text ->
                text in demand.texts && Key(other.route, text) !in flights &&
                    due(other.route, text) <= now && cached(other.route, text, wakeCollectors = true) == null
            }
        }
    }

    /** Called with the queue lock held. Frees the lane of the most recent in-flight tail request of
     * [engine] at once: its keys go back to the queue and nothing it returns is cached or retried. */
    private fun preemptTail(engine: TranslationEngineType): Batch? {
        val victim = tailFlights.lastOrNull { it.group.route.engine == engine } ?: return null
        tailFlights.remove(victim)
        val batch = victim.batch
        batch.preempted = true
        batch.texts.forEach { flights.remove(Key(victim.group.route, it)) }
        victim.pending.batches.remove(batch)
        running[engine] = running.getValue(engine) - 1
        inFlight[engine] = inFlight.getValue(engine) - 1
        version.value++
        return batch
    }

    /** Called with the queue lock held. Lanes an engine can give a new request: free lanes, but never
     * more than [TranslationTuning.EXTRA_IN_FLIGHT] requests beyond its lanes in flight in total. */
    private fun slots(engine: TranslationEngineType) = minOf(
        concurrency(engine) - running.getOrDefault(engine, 0),
        concurrency(engine) + TranslationTuning.EXTRA_IN_FLIGHT - inFlight.getOrDefault(engine, 0),
    )

    /** Called with the queue lock held. Up to [needed] in-flight viewport requests of [engine] whose keys
     * no live viewport wants stop holding a lane, oldest first. They stay in flight and are cached. */
    private fun releaseStaleLanes(engine: TranslationEngineType, needed: Int) {
        var left = needed
        val iterator = viewportFlights.iterator()
        while (left > 0 && iterator.hasNext()) {
            val flight = iterator.next()
            val route = flight.group.route
            if (route.engine != engine) continue
            val wanted = pendingGroups.any { (other, work) ->
                other.route == route && work.demands.any { demand ->
                    demand.isLive && flight.batch.texts.any { it in demand.viewport && it in demand.texts }
                }
            }
            if (wanted) continue
            iterator.remove()
            flight.batch.released = true
            running[engine] = running.getValue(engine) - 1
            left--
            ReadingLog.event("event=translation_lane_released engine=$engine keys=${flight.batch.texts.size} " +
                "inFlight=${inFlight.getOrDefault(engine, 0)}")
        }
    }

    /** Called with the queue lock held. After a viewport change the first batch carries at most
     * [TranslationTuning.FIRST_VIEWPORT_BATCH] keys, in the viewport's priority order. */
    private fun viewportBatches(pending: Pending, engine: TranslationEngineType, ready: List<String>): List<List<String>> {
        val first = TranslationTuning.FIRST_VIEWPORT_BATCH
        if (!pending.smallFirst || ready.size <= first) return partition(engine, ready)
        return partition(engine, ready.take(first)) + partition(engine, ready.drop(first))
    }

    private suspend fun request(group: DispatchGroup, pending: Pending, batch: Batch) {
        val route = group.route
        val keys = batch.texts
        val queuedMs = (nowMs() - batch.queuedAt).coerceAtLeast(0L)
        val start = System.nanoTime()
        var reply = emptyMap<String,String>()
        var errors = emptyList<ProviderError>()
        var completed = false
        var thrown: Throwable? = null
        try {
            if (synchronized(lock) { batch.abandoned || batch.preempted }) currentCoroutineContext().cancel()
            currentCoroutineContext().ensureActive()
            val outcome = group.provider.translateWithReport(keys,route.source,route.target)
            reply = outcome.values
            errors = outcome.errors
            currentCoroutineContext().ensureActive()
            completed = true
        } catch (e: CancellationException) {
            // A provider-local timeout is unresolved; cancellation of the actual epoch is not.
            completed = currentCoroutineContext().isActive
            if (completed) thrown = e
            throw e
        } catch (e: Exception) {
            // I/O failures are expected; anything else is a defect worth its own error line.
            if (e !is IOException) ReadingLog.error("translation",e)
            thrown = e
            completed = true
        } finally {
            val now = nowMs()
            val elapsed = (System.nanoTime()-start)/1_000_000
            var missing = 0
            val answered = keys.any { !reply[it].isNullOrBlank() }
            // A thrown request is a network failure; typed errors only count when nothing was answered.
            val failure = thrown?.let { ProviderError(ProviderErrorKind.NETWORK) }
                ?: errors.takeIf { !answered && it.isNotEmpty() }?.let { all -> all.firstOrNull { it.kind.isFinal } ?: all.last() }
            if (thrown != null && failure != null) {
                logProviderError(route.engine, failure, endpoint = 0, attempt = 1, ms = elapsed, type = thrown.javaClass.simpleName)
            }
            val final = failure?.kind?.isFinal == true
            var released = false
            // Providers handle HTTP 429/Retry-After themselves. A single omitted entry,
            // including a retry of one bad key with a typed error, is not evidence that
            // unrelated requests should stop: only a thrown request or a multi-key batch
            // with no answer cools the lane down.
            val stopWebLane = route.engine == FAST_WEB && !final && (thrown != null ||
                (keys.size > 1 && !answered))
            // A preempted request already gave its lane and keys back (they may be in flight again).
            val preempted = synchronized(lock) {
                if (batch.preempted) return@synchronized true
                tailFlights.removeAll { it.batch === batch }
                viewportFlights.removeAll { it.batch === batch }
                for (text in keys) {
                    val key = Key(route,text)
                    flights.remove(key)
                    if (!completed) continue
                    val value = reply[text]
                    if (!value.isNullOrBlank()) {
                        cache.put(route.namespace,route.target,text,value)
                        // Provider-confirmed identities remain valid for this process, but
                        // never survive a restart (nor do bypass identities or missing replies).
                        if (diskCache != null && cache.normalize(value) != text) diskCache.put(route, text, value)
                        retries.remove(key)
                    } else {
                        missing++
                        // A final failure waits for resetHealth(), not for a backoff.
                        if (final) continue
                        val wait = ((retries[key]?.delay ?: 500L) * 2).coerceAtMost(15_000L)
                        retries[key] = Retry(wait,now + wait)
                        if (stopWebLane) webCooldown = maxOf(webCooldown,now + wait)
                    }
                }
                while (retries.size > 1200) retries.remove(retries.keys.first())
                pending.batches.remove(batch)
                // A released request gave its lane up when its keys left the viewport.
                released = batch.released
                if (!released) running[route.engine] = running.getValue(route.engine) - 1
                inFlight[route.engine] = inFlight.getValue(route.engine) - 1
                if (completed) recordHealth(route.engine, group.provider, answered, failure, now)
                version.value++
                false
            }
            // Only a request that answered something reports its duration.
            if (completed && !preempted && answered) batchTime(route,elapsed)
            ReadingLog.event("event=provider_batch engine=${route.engine} requested=${keys.size} missing=$missing " +
                "queuedMs=$queuedMs providerMs=$elapsed tail=${if (batch.tail) 1 else 0} preempted=${if (preempted) 1 else 0} " +
                "released=${if (released) 1 else 0}")
        }
    }

    /** Called with the queue lock held after every completed request. */
    private fun recordHealth(engine: TranslationEngineType, provider: TranslationProvider, answered: Boolean,
                             failure: ProviderError?, now: Long) {
        // A provider stopped by a final failure stays Failed until resetHealth(), even when an
        // older request of the same instance answers afterwards: the panel must not say Ok while
        // nothing more is sent.
        if (provider in blocked && failure?.kind?.isFinal != true) return
        val before = _health.value.getValue(engine)
        val after = when {
            failure == null -> if (answered) ProviderHealth.Ok else return
            failure.kind.isFinal -> ProviderHealth.Failed(failure.kind).also { blocked += provider }
            else -> ProviderHealth.Degraded(failure.kind, (before as? ProviderHealth.Degraded)?.sinceMs ?: now)
        }
        if (after == before) return
        _health.value = _health.value + (engine to after)
        val state = when (after) {
            ProviderHealth.Ok -> "ok kind=none"
            is ProviderHealth.Degraded -> "degraded kind=${after.kind}"
            is ProviderHealth.Failed -> "failed kind=${after.kind}"
        }
        ReadingLog.event("event=provider_health engine=$engine state=$state")
    }

    private companion object {
        val SYSTEM_NOW_MS: () -> Long = { System.nanoTime() / 1_000_000 }
        val HEALTHY: Map<TranslationEngineType, ProviderHealth> = TranslationEngineType.entries.associateWith { ProviderHealth.Ok }
        const val DEFAULT_COALESCING_WINDOW_MS = 25L
        const val MAX_PAGE_TAIL = 120
        const val MAX_TAIL_BATCH = 10
        const val MAX_TAIL_PAGES = 64

        fun concurrency(engine: TranslationEngineType) = when (engine) {
            FAST_WEB -> TranslationTuning.FAST_WEB_LANES
            DEEPL_API -> TranslationTuning.DEEPL_LANES
            OLLAMA_LOCAL -> TranslationTuning.OLLAMA_LANES
        }

        fun partition(engine: TranslationEngineType, ready: List<String>) = when (engine) {
            FAST_WEB -> FastWebTranslationProvider.partitionIntoBatches(ready)
            DEEPL_API -> ready.chunked(TranslationTuning.DEEPL_BATCH_SIZE)
            OLLAMA_LOCAL -> ready.chunked(TranslationTuning.OLLAMA_BATCH_SIZE)
        }
    }
}

