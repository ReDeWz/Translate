package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.translation.TranslationEngineType.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationQueueStatsTest {
    private val lanes = mapOf(FAST_WEB to 3, DEEPL_API to 1, OLLAMA_LOCAL to 1)

    /** One entry per engine, in enum order. */
    private val idle = TranslationEngineType.entries.map {
        TranslationQueue.EngineLoad(it, requests = 0, busyLanes = 0, lanes = lanes.getValue(it))
    }

    private fun TranslationQueue.deepl() = stats().engines.single { it.engine == DEEPL_API }

    @Test
    fun statsCountQueuedKeysKeysAndRequestsInFlightAndBusyLanesPerEngine() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        assertEquals(TranslationQueue.Stats(pendingKeys = 0, inFlightKeys = 0, engines = idle), queue.stats())

        val route = TranslationRoute("es", "en", DEEPL_API)
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val provider = provider { keys ->
            gates.getOrPut(keys.first()) { CompletableDeferred() }.await()
            keys.associateWith { "t $it" }
        }

        var view = queue.replaceViewport(null, route, provider, listOf("uno"), backgroundScope)
        advanceTimeBy(30); runCurrent()
        assertEquals(TranslationQueue.Stats(pendingKeys = 0, inFlightKeys = 1, engines = idle.map {
            if (it.engine == DEEPL_API) it.copy(requests = 1, busyLanes = 1) else it
        }), queue.stats())

        // The new viewport takes the only DeepL lane: "uno" stays in flight without holding it.
        view = queue.replaceViewport(view, route, provider, listOf("dos", "tres"), backgroundScope)
        advanceTimeBy(30); runCurrent()
        assertEquals(3, queue.stats().inFlightKeys)
        assertEquals(TranslationQueue.EngineLoad(DEEPL_API, requests = 2, busyLanes = 1, lanes = 1), queue.deepl())

        // "cuatro" has no lane left: it waits.
        view = queue.replaceViewport(view, route, provider, listOf("dos", "tres", "cuatro"), backgroundScope)
        advanceTimeBy(30); runCurrent()
        assertEquals(1, queue.stats().pendingKeys)
        assertEquals(3, queue.stats().inFlightKeys)
        assertEquals(TranslationQueue.EngineLoad(DEEPL_API, requests = 2, busyLanes = 1, lanes = 1), queue.deepl())

        repeat(3) {
            gates.values.toList().forEach { it.complete(Unit) }
            advanceTimeBy(30); runCurrent()
        }
        view.close()
        runCurrent()
        assertEquals(TranslationQueue.Stats(pendingKeys = 0, inFlightKeys = 0, engines = idle), queue.stats())
    }
}
