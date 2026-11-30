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
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val batchTime: (TranslationRoute, Long) -> Unit = { _, _ -> },
) {
    private data class Key(val route: TranslationRoute, val text: String)
    private data class Retry(val delay: Long, val until: Long)
    private val lock = Any()
    private val cache = TranslationCache(1200)
    private val flights = mutableSetOf<Key>()
    private val running = mutableMapOf<TranslationEngineType, Int>()
    private val retries = LinkedHashMap<Key, Retry>()
    private var webCooldown = Long.MIN_VALUE
    private val version = MutableStateFlow(0L)

    /** Emits deltas by original spelling. An omitted key is never synthesized as an identity. */
    @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
    suspend fun resolve(route: TranslationRoute, provider: TranslationProvider, texts: List<String>,
                        owner: CoroutineScope = scope,
                        deliver: suspend (Map<String,String>) -> Unit) {
        val aliases = texts.distinct().groupBy(cache::normalize).toMutableMap()
        val bypass = linkedMapOf<String,String>()
        for ((normalized, originals) in aliases.toMap()) {
            if (route.source == route.target || !LanguageFilter.hasTranslatableText(normalized, route.source)) {
                originals.forEach { bypass[it] = it }
                aliases.remove(normalized)
            }
        }
        if (bypass.isNotEmpty()) deliver(bypass)
        val started = mutableListOf<Job>()
        var initial = true
        while (aliases.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val hits = linkedMapOf<String,String>()
            val batches = mutableListOf<List<String>>()
            var wakeAt = Long.MAX_VALUE
            val seen = synchronized(lock) {
                val now = nowMs()
                val ready = mutableListOf<String>()
                for ((text, raw) in aliases) {
                    val value = cache.get(route.namespace, route.target, text)
                    val key = Key(route,text)
                    val due = maxOf(retries[key]?.until ?: Long.MIN_VALUE,
                        if (route.engine == FAST_WEB) webCooldown else Long.MIN_VALUE)
                    when {
                        value != null -> raw.forEach { hits[it] = value }
                        key in flights -> Unit
                        due > now -> wakeAt = minOf(wakeAt,due)
                        else -> ready += text
                    }
                }
                val slots = (if (route.engine == FAST_WEB) 2 else 1) - running.getOrDefault(route.engine,0)
                if (slots > 0 && ready.isNotEmpty()) {
                    val groups = when (route.engine) {
                        FAST_WEB -> FastWebTranslationProvider.partitionIntoBatches(ready)
                        DEEPL_API -> ready.chunked(40)
                        OLLAMA_LOCAL -> ready.chunked(12)
                    }
                    for (group in groups.take(slots)) {
                        group.forEach { flights += Key(route,it) }
                        batches += group
                    }
                    running[route.engine] = running.getOrDefault(route.engine,0) + batches.size
                }
                version.value
            }
            started.removeAll { it.isCompleted }
            // ATOMIC enters request's finally even if stop/snip wins just after the slot
            // reservation. The cancellation check inside it precedes any provider access.
            for (batch in batches) started += owner.launch(start = CoroutineStart.ATOMIC) { request(route, provider, batch) }
            if (initial) {
                ReadingLog.event("event=cache_lookup engine=${route.engine} requested=${texts.size} cacheHits=${hits.size}")
                initial = false
            }
            if (hits.isNotEmpty()) {
                hits.keys.forEach { aliases.remove(cache.normalize(it)) }
                try { deliver(hits) }
                catch (e: CancellationException) { throw e } // reprioritization can reuse ongoing I/O
                catch (e: Exception) { started.forEach { it.cancel() }; throw e }
            }
            if (aliases.isEmpty()) return
            if (wakeAt == Long.MAX_VALUE) version.first { it != seen }
            else withTimeoutOrNull((wakeAt - nowMs()).coerceAtLeast(1L)) { version.first { it != seen } }
        }
    }

    private suspend fun request(route: TranslationRoute, provider: TranslationProvider, keys: List<String>) {
        val start = System.nanoTime()
        var reply = emptyMap<String,String>()
        var completed = false
        var failedRequest = false
        try {
            currentCoroutineContext().ensureActive()
            reply = provider.translateBatch(keys,route.source,route.target)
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
                running[route.engine] = running.getValue(route.engine) - 1
                version.value++
            }
            val elapsed = (System.nanoTime()-start)/1_000_000
            if (completed) batchTime(route,elapsed)
            ReadingLog.event("event=provider_batch engine=${route.engine} requested=${keys.size} missing=$missing providerMs=$elapsed")
        }
    }
}

