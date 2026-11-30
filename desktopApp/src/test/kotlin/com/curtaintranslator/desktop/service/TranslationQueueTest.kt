package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.translation.TranslationEngineType.*
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.CurtainDirection.*
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlin.test.*

internal fun provider(reply: suspend (List<String>) -> Map<String, String>) = object : TranslationProvider {
    override suspend fun translateBatch(texts: List<String>, sourceLang: String, targetLang: String) = reply(texts)
}

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationQueueTest {
    private val route = TranslationRoute("es", "en", FAST_WEB)

    @Test fun normalizedInflightKeysShareOneCallButKeepOriginalSpellings() = runTest {
        val calls = mutableListOf<List<String>>()
        val release = CompletableDeferred<Unit>()
        val p = provider { calls += it; release.await(); it.associateWith { "good morning" } }
        val queue = TranslationQueue(backgroundScope, coalescingWindowMs = 0)
        val outputs = mutableListOf<Map<String,String>>()
        launch { queue.resolve(route, p, listOf(" buenos  días ")) { outputs += it } }
        runCurrent()
        launch { queue.resolve(route, p, listOf("buenos días")) { outputs += it } }
        runCurrent()
        assertEquals(listOf(listOf("buenos días")), calls)
        release.complete(Unit)
        runCurrent()
        assertTrue(mapOf(" buenos  días " to "good morning") in outputs)
        assertTrue(mapOf("buenos días" to "good morning") in outputs)
    }

    @Test fun omittedMiddleRetriesAfterBackoffButAnExplicitIdentityIsCached() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val calls = mutableListOf<List<String>>()
        val p = provider { keys ->
            calls += keys
            if (calls.size == 1) mapOf("uno" to "one", "Lima" to "Lima") else mapOf("dos" to "two")
        }
        val values = linkedMapOf<String,String>()
        val keys = listOf("uno", "dos", "Lima")
        launch { queue.resolve(route, p, keys) { values.putAll(it) } }
        runCurrent()
        assertEquals(mapOf("uno" to "one", "Lima" to "Lima"), values)
        advanceTimeBy(999); runCurrent()
        assertEquals(1, calls.size)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(keys, listOf("dos")), calls)
        assertEquals("two", values["dos"])
        queue.resolve(route, p, keys) { assertEquals(values, it) }
        assertEquals(2, calls.size)
    }

    @Test fun cacheSeparatesModelsEnginesAndLanguagePairs() = runTest {
        val queue = TranslationQueue(backgroundScope, coalescingWindowMs = 0)
        var calls = 0
        suspend fun get(key: TranslationRoute): String? {
            var value: String? = null
            queue.resolve(key, provider { calls++; mapOf("hola" to "result $calls") }, listOf("hola")) { value = it["hola"] }
            return value
        }
        val model = route.copy(engine = OLLAMA_LOCAL, model = "a")
        assertEquals("result 1", get(model))
        assertEquals("result 2", get(model.copy(model = "b")))
        assertEquals("result 3", get(route))
        assertEquals("result 4", get(route.copy(target = "fr")))
        assertEquals("result 1", get(model))
    }

    @Test fun inactiveModelAndCredentialChangesAreCapturedBeforeActivation() {
        val inactive = DesktopCurtainState(engineType = OLLAMA_LOCAL, selectedOllamaModel = "old")
        val route = inactive.route()
        assertNotEquals(route,inactive.copy(selectedOllamaModel = "new").route())
        assertEquals("old",route.model)
        val deepL = inactive.copy(engineType = DEEPL_API)
        assertNotEquals(deepL.route(),deepL.copy(deepLRevision = 1).route())
        assertEquals(deepL.route(),deepL.copy(selectedOllamaModel = "new").route())
    }

    @Test fun displayGateRejectsOtherMonitorsLanguagesProvidersModelsAndCaptureModes() {
        val monitor = com.curtaintranslator.desktop.capture.ScriptedScreen.probe().frame.monitor
        val s = DesktopCurtainState(isActive=true,excludeFromCaptureVerified=true,monitors=listOf(monitor),
            engineType=OLLAMA_LOCAL,selectedOllamaModel="old")
        assertTrue(s.canDisplay(s))
        val invalid = listOf(s.copy(isActive=false),s.copy(snipMode=true),s.copy(excludeFromCaptureVerified=false),
            s.copy(monitors=listOf(monitor.copy(id="different"))),s.copy(engineType=FAST_WEB),
            s.copy(selectedOllamaModel="new"),s.copy(config=s.config.copy(targetLang="fr")))
        invalid.forEach { assertFalse(it.canDisplay(s)) }
    }


    @Test fun partialOmissionAndItsSingletonRetriesDoNotBlockNewKeys() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val calls = mutableListOf<List<String>>()
        val p = provider { keys ->
            calls += keys
            keys.filterNot { it == "bad" }.associateWith { "ok" }
        }
        backgroundScope.launch { queue.resolve(route,p,listOf("good","bad")) {} }
        runCurrent()
        launch { queue.resolve(route,p,listOf("new")) {} }
        runCurrent()
        assertEquals(listOf("new"),calls.last())
        advanceTimeBy(1000); runCurrent()
        assertEquals(listOf("bad"),calls.last())
        launch { queue.resolve(route,p,listOf("later")) {} }
        runCurrent()
        assertEquals(listOf("later"),calls.last())
    }

    @Test fun singletonOmissionDoesNotDelayAnUnrelatedNewKey() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val calls = mutableListOf<List<String>>()
        val p = provider { keys ->
            calls += keys
            keys.filterNot { it == "bad" }.associateWith { "ok" }
        }
        backgroundScope.launch { queue.resolve(route,p,listOf("bad")) {} }
        runCurrent()
        launch { queue.resolve(route,p,listOf("new")) {} }
        runCurrent()
        assertEquals(listOf(listOf("bad"),listOf("new")),calls)
        assertEquals(0L,testScheduler.currentTime)
    }

    @Test fun webCooldownAlsoDefersOtherNewMisses() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val calls = mutableListOf<List<String>>()
        val p = provider { keys ->
            calls += keys
            if (calls.size == 1) emptyMap() else keys.associateWith { "ok" }
        }
        // Simulate a whole-batch outage. A lone absent map entry carries no HTTP status.
        launch { queue.resolve(route,p,listOf("rate limited","also missing")) {} }
        runCurrent()
        launch { queue.resolve(route,p,listOf("new demand")) {} }
        runCurrent()
        assertEquals(1,calls.size)
        advanceTimeBy(1000); runCurrent()
        assertEquals(listOf("rate limited", "also missing", "new demand"), calls.drop(1).flatten())
    }

    @Test fun thrownWebFailureDefersTheLaneEvenForOneKey() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val calls = mutableListOf<List<String>>()
        val p = provider { keys ->
            calls += keys
            if (calls.size == 1) throw java.io.IOException()
            keys.associateWith { "ok" }
        }
        launch { queue.resolve(route,p,listOf("failed")) {} }
        runCurrent()
        launch { queue.resolve(route,p,listOf("new")) {} }
        runCurrent()
        assertEquals(1,calls.size)
        advanceTimeBy(1000); runCurrent()
        assertEquals(listOf("failed", "new"), calls.drop(1).flatten())
    }

    @Test fun translatedSideByDistanceThenOnlyAdjacentLookaheadInBothDirections() {
        fun block(y: Float) = OcrTextBlock(BoundingBox(0f,y,20f,y+5), y.toString(), 1, 5f, emptyList())
        val blocks = listOf(60f,260f,490f,510f,550f,890f).map(::block)
        fun order(direction: com.curtaintranslator.shared.model.CurtainDirection) =
            ReadingView(500f,1000f,direction,100f).prioritize(blocks).map { it.bounds.top }
        assertEquals(listOf(490f,260f,60f,510f,550f), order(ABOVE_TRANSLATED))
        assertEquals(listOf(510f,550f,890f,490f), order(BELOW_TRANSLATED))
        assertEquals(listOf(490f,510f,550f), order(BAND_ONLY))
    }

    @Test fun providerBatchConcurrencyIsBoundedAcrossOverlappingRequests() = runTest {
        for ((engine, limit) in listOf(FAST_WEB to 3, OLLAMA_LOCAL to 1, DEEPL_API to 1)) {
            val queue = TranslationQueue(backgroundScope, coalescingWindowMs = 0)
            var current = 0
            var peak = 0
            val release = CompletableDeferred<Unit>()
            val p = provider { keys ->
                current++; peak = maxOf(peak,current)
                try { release.await(); keys.associateWith { "ok" } } finally { current-- }
            }
            repeat(5) { i ->
                launch { queue.resolve(route.copy(engine = engine), p, listOf("word $i")) {} }
                runCurrent()
            }
            assertEquals(limit, peak)
            release.complete(Unit); runCurrent()
            assertEquals(limit, peak)
        }
    }
}

