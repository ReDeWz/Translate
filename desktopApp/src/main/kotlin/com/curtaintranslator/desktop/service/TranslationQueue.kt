package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.translation.FastWebTranslationProvider
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.translation.TranslationEngineType.*
import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.translation.LanguageFilter
import com.curtaintranslator.shared.translation.TranslationCache
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

internal data class ReadingView(val y: Float, val height: Float, val direction: CurtainDirection, val band: Float) {
    val clip get() = CurtainGeometry.computeTranslatedClip(y, height, direction, band)

    fun prioritize(blocks: List<OcrTextBlock>): List<OcrTextBlock> {
        val visible = clip
        val lookahead = (height * 0.12f).coerceAtMost(144f)
        return blocks.filter { b -> b.bounds.isValid && b.bounds.top < visible.bottomPx + lookahead &&
            b.bounds.bottom > visible.topPx - lookahead }.sortedWith(compareBy<OcrTextBlock>(
            { !CurtainGeometry.intersectsClip(it.bounds, visible) },
            { maxOf(it.bounds.top - y, y - it.bounds.bottom, 0f) }))
    }
}

internal data class TranslationRoute(val source: String, val target: String, val engine: TranslationEngineType,
                                    val model: String = "", val credentialRevision: Long = 0) {
    // Opaque namespace for TranslationCache only. Never send it as a language code to a provider.
    val namespace = "${engine.name}:$credentialRevision:${model.length}:$model:$source"
    val context = "$namespace->$target"
}

/** One normalized in-flight key, irrespective of how many frame/viewport subscribers want it.
 * Only dispatched batches outlive their subscribers. Queued priorities belong to live views. */
internal class TranslationQueue(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = SYSTEM_NOW_MS,
    private val batchTime: (TranslationRoute, Long) -> Unit = { _, _ -> },
    private val coalescingWindowMs: Long = DEFAULT_COALESCING_WINDOW_MS,
) {
    // Keep trailing-lambda callers of the previous constructor source-compatible.
    constructor(scope: CoroutineScope, nowMs: () -> Long = SYSTEM_NOW_MS, onBatch: (TranslationRoute, Long) -> Unit) :
        this(scope, nowMs, onBatch, DEFAULT_COALESCING_WINDOW_MS)

    private data class Key(val route: TranslationRoute, val text: String)
    private data class Retry(val delay: Long, val until: Long)
    // Only batch requests that use the same provider instance and cancellation owner.
    private class DispatchGroup(val route: TranslationRoute, val provider: TranslationProvider, val owner: CoroutineScope) {
        override fun equals(other: Any?) = other is DispatchGroup && route == other.route &&
            provider === other.provider && owner === other.owner

        override fun hashCode() = (route.hashCode() * 31 + System.identityHashCode(provider)) * 31 +
            System.identityHashCode(owner)
    }
    private class Demand(val subscriber: Job?, val texts: MutableSet<String>) {
        val isLive get() = subscriber?.isActive != false
    }
    private class Batch(val texts: List<String>, val queuedAt: Long) {
        var job: Job? = null
        var abandoned = false
    }
    private class Pending {
        val demands = linkedSetOf<Demand>()
        val queuedAt = mutableMapOf<String, Long>()
        val batches = mutableSetOf<Batch>()
        lateinit var worker: Job
    }

    private val lock = Any()
    private val cache = TranslationCache(1200)
    private val pendingGroups = mutableMapOf<DispatchGroup, Pending>()
    private val flights = mutableSetOf<Key>()
    private val running = mutableMapOf<TranslationEngineType, Int>()
    private val retries = LinkedHashMap<Key, Retry>()
    private var webCooldown = Long.MIN_VALUE
    private val version = MutableStateFlow(0L)

    internal class Subscription(
        val collect: suspend (suspend (Map<String,String>) -> Unit) -> Unit,
        val close: () -> Unit,
    )

    /** Emits deltas by original spelling. Pass texts in viewport priority order. */
    suspend fun resolve(route: TranslationRoute, provider: TranslationProvider, texts: List<String>,
                        owner: CoroutineScope = scope, deliver: suspend (Map<String,String>) -> Unit) {
        currentCoroutineContext().ensureActive()
        subscribe(route,provider,texts,owner,currentCoroutineContext()[Job],null).collect(deliver)
    }

    /** Replace the subscription under the dispatch lock, before cancelling layout. A worker
     * can see the old viewport or the new one, never their union or a gap between them. */
    fun replaceViewport(previous: Subscription?, route: TranslationRoute, provider: TranslationProvider,
                        texts: List<String>, owner: CoroutineScope): Subscription =
        subscribe(route,provider,texts,owner,owner.coroutineContext[Job],previous)

    private fun subscribe(route: TranslationRoute, provider: TranslationProvider, texts: List<String>,
                          owner: CoroutineScope, subscriber: Job?, previous: Subscription?): Subscription {
        val aliases = texts.distinct().groupBy(cache::normalize).toMutableMap()
        val bypass = linkedMapOf<String,String>()
        for ((normalized, originals) in aliases.toMap()) {
            if (route.source == route.target || !LanguageFilter.hasTranslatableText(normalized, route.source)) {
                originals.forEach { bypass[it] = it }
                aliases.remove(normalized)
            }
        }
        owner.coroutineContext.ensureActive()
        if (aliases.isEmpty()) {
            previous?.close?.invoke()
            return Subscription({ deliver -> if (bypass.isNotEmpty()) deliver(bypass) },{})
        }
        val group = DispatchGroup(route, provider, owner)
        val demand = Demand(subscriber, aliases.keys.toMutableSet())
        val pending = synchronized(lock) {
            val work = pendingGroups.getOrPut(group) {
                Pending().also { state ->
                    state.worker = owner.launch(start = CoroutineStart.LAZY) { dispatch(group, state) }
                    state.worker.invokeOnCompletion { synchronized(lock) { version.value++ } }
                }
            }
            work.demands += demand
            previous?.close?.invoke()
            val now = nowMs()
            for (text in demand.texts) {
                if (Key(route, text) !in flights) work.queuedAt.putIfAbsent(text, now)
            }
            version.value++
            work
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
                            val value = cache.get(route.namespace, route.target, text) ?: return@removeAll false
                            aliases.getValue(text).forEach { hits[it] = value }
                            true
                        }
                        version.value to demand.texts.isEmpty()
                    }
                    if (initial) {
                        ReadingLog.event("event=cache_lookup engine=${route.engine} requested=${texts.size} cacheHits=${hits.size}")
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

    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    private suspend fun dispatch(group: DispatchGroup, pending: Pending) {
        val route = group.route
        while (currentCoroutineContext().isActive) {
            var wakeAt = Long.MAX_VALUE
            val batches = mutableListOf<Batch>()
            val seen = synchronized(lock) {
                if (pending.demands.isEmpty()) return
                val active = running.getOrDefault(route.engine, 0)
                val slots = concurrency(route.engine) - active
                if (slots > 0) {
                    val now = nowMs()
                    // Preserve each live viewport's supplied priority order. Overlapping
                    // views contribute a key once; canceled views no longer rank it.
                    val wanted = linkedSetOf<String>()
                    pending.demands.filter { it.isLive }.forEach { wanted.addAll(it.texts) }
                    val ready = mutableListOf<String>()
                    var flushAt = Long.MAX_VALUE
                    wanted.removeAll { text ->
                        Key(route, text) in flights || cache.get(route.namespace, route.target, text) != null
                    }
                    pending.queuedAt.keys.retainAll(wanted)
                    for (text in wanted) {
                        val retry = retries[Key(route, text)]
                        val queuedAt = pending.queuedAt.getOrPut(text) { retry?.let { it.until - it.delay } ?: now }
                        val due = maxOf(retry?.until ?: Long.MIN_VALUE,
                            if (route.engine == FAST_WEB) webCooldown else Long.MIN_VALUE)
                        if (due > now) {
                            wakeAt = minOf(wakeAt, due)
                        } else {
                            ready += text
                            // Backoff already held these keys; do not extend it with another window.
                            flushAt = minOf(flushAt, if (due > queuedAt) due else queuedAt + coalescingWindowMs)
                        }
                    }
                    if (flushAt <= now) {
                        for (keys in partition(route.engine, ready).take(slots)) {
                            val oldest = keys.minOf { pending.queuedAt.remove(it)!! }
                            keys.forEach { flights += Key(route, it) }
                            batches += Batch(keys, oldest)
                        }
                        pending.batches.addAll(batches)
                        running[route.engine] = active + batches.size
                    } else {
                        wakeAt = minOf(wakeAt, flushAt)
                    }
                }
                version.value
            }
            // ATOMIC releases every reserved slot even if the owner was canceled just
            // before launch. The check inside request precedes any provider access.
            for (batch in batches) {
                val job = group.owner.launch(start = CoroutineStart.ATOMIC) { request(group, pending, batch) }
                val abandoned = synchronized(lock) { batch.job = job; batch.abandoned }
                if (abandoned) job.cancel()
            }
            if (wakeAt == Long.MAX_VALUE) version.first { it != seen }
            else withTimeoutOrNull((wakeAt - nowMs()).coerceAtLeast(1L)) { version.first { it != seen } }
        }
    }

    private suspend fun request(group: DispatchGroup, pending: Pending, batch: Batch) {
        val route = group.route
        val keys = batch.texts
        val queuedMs = (nowMs() - batch.queuedAt).coerceAtLeast(0L)
        val start = System.nanoTime()
        var reply = emptyMap<String,String>()
        var completed = false
        var failedRequest = false
        try {
            if (synchronized(lock) { batch.abandoned }) currentCoroutineContext().cancel()
            currentCoroutineContext().ensureActive()
            reply = group.provider.translateBatch(keys,route.source,route.target)
            currentCoroutineContext().ensureActive()
            completed = true
        } catch (e: CancellationException) {
            // A provider-local timeout is unresolved; cancellation of the actual epoch is not.
            completed = currentCoroutineContext().isActive
            failedRequest = completed
            throw e
        } catch (e: Exception) {
            ReadingLog.error("translation",e)
            failedRequest = true
            completed = true
        } finally {
            val now = nowMs()
            var missing = 0
            // T3 handles HTTP 429/Retry-After inside the provider. The returned map does
            // not expose status: a single omitted entry, including a retry of one bad
            // key, is not evidence that unrelated requests should stop.
            val stopWebLane = route.engine == FAST_WEB && (failedRequest ||
                (keys.size > 1 && keys.all { reply[it].isNullOrBlank() }))
            synchronized(lock) {
                for (text in keys) {
                    val key = Key(route,text)
                    flights.remove(key)
                    if (!completed) continue
                    val value = reply[text]
                    if (!value.isNullOrBlank()) {
                        cache.put(route.namespace,route.target,text,value)
                        retries.remove(key)
                    } else {
                        missing++
                        val wait = ((retries[key]?.delay ?: 500L) * 2).coerceAtMost(15_000L)
                        retries[key] = Retry(wait,now + wait)
                        if (stopWebLane) webCooldown = maxOf(webCooldown,now + wait)
                    }
                }
                while (retries.size > 1200) retries.remove(retries.keys.first())
                pending.batches.remove(batch)
                running[route.engine] = running.getValue(route.engine) - 1
                version.value++
            }
            val elapsed = (System.nanoTime()-start)/1_000_000
            if (completed) batchTime(route,elapsed)
            ReadingLog.event("event=provider_batch engine=${route.engine} requested=${keys.size} missing=$missing queuedMs=$queuedMs providerMs=$elapsed")
        }
    }

    private companion object {
        val SYSTEM_NOW_MS: () -> Long = { System.nanoTime() / 1_000_000 }
        const val DEFAULT_COALESCING_WINDOW_MS = 25L
        const val FAST_WEB_CONCURRENCY = 3
        const val DEEPL_CONCURRENCY = 1
        const val OLLAMA_CONCURRENCY = 1
        const val DEEPL_BATCH_SIZE = 40
        const val OLLAMA_BATCH_SIZE = 12

        fun concurrency(engine: TranslationEngineType) = when (engine) {
            FAST_WEB -> FAST_WEB_CONCURRENCY
            DEEPL_API -> DEEPL_CONCURRENCY
            OLLAMA_LOCAL -> OLLAMA_CONCURRENCY
        }

        fun partition(engine: TranslationEngineType, ready: List<String>) = when (engine) {
            FAST_WEB -> FastWebTranslationProvider.partitionIntoBatches(ready)
            DEEPL_API -> ready.chunked(DEEPL_BATCH_SIZE)
            OLLAMA_LOCAL -> ready.chunked(OLLAMA_BATCH_SIZE)
        }
    }
}

