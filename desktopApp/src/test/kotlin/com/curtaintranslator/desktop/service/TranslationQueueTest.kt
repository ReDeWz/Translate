package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.translation.LogCapture
import com.curtaintranslator.desktop.translation.ProviderError
import com.curtaintranslator.desktop.translation.ProviderErrorKind
import com.curtaintranslator.desktop.translation.ProviderHealth
import com.curtaintranslator.desktop.translation.ProviderReply
import com.curtaintranslator.desktop.translation.ReportingTranslationProvider
import com.curtaintranslator.desktop.translation.TranslationEngineType.*
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.CurtainDirection.*
import com.curtaintranslator.shared.translation.TranslationProvider
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlin.test.*

internal fun provider(reply: suspend (List<String>) -> Map<String, String>) = object : TranslationProvider {
    override suspend fun translateBatch(texts: List<String>, sourceLang: String, targetLang: String) = reply(texts)
}

internal fun reporting(reply: suspend (List<String>) -> ProviderReply) = object : ReportingTranslationProvider {
    override suspend fun translateReporting(texts: List<String>, sourceLang: String, targetLang: String) = reply(texts)
}

internal fun refusal(kind: ProviderErrorKind, status: Int? = null) = ProviderReply(emptyMap(), listOf(ProviderError(kind, status)))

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

    @Test fun finalFailuresStopTheProviderUntilResetInsteadOfRetryingForever() = runTest {
        for ((kind, status) in listOf(ProviderErrorKind.AUTH to 401, ProviderErrorKind.AUTH to 403,
            ProviderErrorKind.QUOTA to 456, ProviderErrorKind.QUOTA to 402, ProviderErrorKind.MISSING_MODEL to null)) {
            val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
            val calls = mutableListOf<List<String>>()
            var refuse = true
            val p = reporting { keys ->
                calls += keys
                if (refuse) refusal(kind, status) else ProviderReply(keys.associateWith { "translated $it" })
            }
            val values = mutableMapOf<String, String>()
            backgroundScope.launch { queue.resolve(route, p, listOf("hola")) { values += it } }
            runCurrent()
            assertEquals(ProviderHealth.Failed(kind), queue.health.value[FAST_WEB], "$kind $status")
            backgroundScope.launch { queue.resolve(route, p, listOf("adios")) { values += it } }
            advanceTimeBy(120_000); runCurrent()
            assertEquals(listOf(listOf("hola")), calls, "$kind $status was retried")
            assertTrue(values.isEmpty())

            refuse = false
            queue.resetHealth()
            runCurrent()
            assertEquals(setOf("hola", "adios"), calls.drop(1).flatten().toSet())
            assertEquals(mapOf("hola" to "translated hola", "adios" to "translated adios"), values)
            assertEquals(ProviderHealth.Ok, queue.health.value[FAST_WEB])
        }
    }

    @Test fun aNewProviderInstanceIsNotStoppedByAnotherInstancesFinalFailure() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val deepL = route.copy(engine = DEEPL_API)
        backgroundScope.launch { queue.resolve(deepL, reporting { refusal(ProviderErrorKind.AUTH, 403) }, listOf("hola")) {} }
        runCurrent()
        assertEquals(ProviderHealth.Failed(ProviderErrorKind.AUTH), queue.health.value[DEEPL_API])
        var value: String? = null
        queue.resolve(deepL, reporting { keys -> ProviderReply(keys.associateWith { "hello" }) }, listOf("hola")) {
            value = it["hola"]
        }
        assertEquals("hello", value)
        assertEquals(ProviderHealth.Ok, queue.health.value[DEEPL_API])
    }

    @Test fun transientFailuresDegradeHealthFromTheFirstFailureUntilASuccess() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val calls = mutableListOf<Long>()
        val p = reporting { keys ->
            calls += testScheduler.currentTime
            when (calls.size) {
                1 -> refusal(ProviderErrorKind.SERVER, 503)
                2 -> refusal(ProviderErrorKind.THROTTLED, 429)
                else -> ProviderReply(keys.associateWith { "ok" })
            }
        }
        backgroundScope.launch { queue.resolve(route.copy(engine = DEEPL_API), p, listOf("hola")) {} }
        runCurrent()
        assertEquals(ProviderHealth.Degraded(ProviderErrorKind.SERVER, 0), queue.health.value[DEEPL_API])
        advanceTimeBy(1_000); runCurrent()
        assertEquals(ProviderHealth.Degraded(ProviderErrorKind.THROTTLED, 0), queue.health.value[DEEPL_API])
        advanceTimeBy(2_000); runCurrent()
        assertEquals(listOf(0L, 1_000L, 3_000L), calls)
        assertEquals(ProviderHealth.Ok, queue.health.value[DEEPL_API])
        assertEquals(ProviderHealth.Ok, queue.health.value[FAST_WEB])
    }

    @Test fun batchTimeIsReportedOnlyForRequestsThatAnswered() = runTest {
        val times = mutableListOf<TranslationRoute>()
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime },
            batchTime = { r, _ -> times += r }, coalescingWindowMs = 0)
        val p = reporting { keys ->
            when (keys.single()) {
                "thrown" -> throw IOException()
                "typed" -> refusal(ProviderErrorKind.SERVER, 500)
                "silent" -> ProviderReply(emptyMap())
                else -> ProviderReply(keys.associateWith { "ok" })
            }
        }
        val deepL = route.copy(engine = DEEPL_API)
        LogCapture().use { log ->
            for (key in listOf("thrown", "typed", "silent")) {
                backgroundScope.launch { queue.resolve(deepL, p, listOf(key)) {} }
                runCurrent()
            }
            assertTrue(times.isEmpty())
            val thrown = log.named("provider_error").single()
            assertTrue(thrown.startsWith("event=provider_error engine=DEEPL_API kind=NETWORK status=none " +
                "endpoint=primary attempt=1 ms="), thrown)
            assertTrue(thrown.endsWith(" type=IOException"), thrown)
        }
        queue.resolve(deepL, p, listOf("answered")) {}
        assertEquals(listOf(deepL), times)
    }

    // A provider stopped by a final failure must not be shown as Ok while it stays stopped.
    @Test fun healthStaysFailedWhileTheProviderIsBlocked() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val gate = CompletableDeferred<Unit>()
        val calls = mutableListOf<List<String>>()
        val p = reporting { keys ->
            calls += keys
            if ("word 0" in keys) refusal(ProviderErrorKind.QUOTA, 456)
            else { gate.await(); ProviderReply(keys.associateWith { "translated $it" }) }
        }
        backgroundScope.launch { queue.resolve(route, p, (0 until 30).map { "word $it" }) {} }
        runCurrent()
        assertEquals(2, calls.size, "two concurrent batches expected: $calls")
        assertEquals(ProviderHealth.Failed(ProviderErrorKind.QUOTA), queue.health.value[FAST_WEB])

        gate.complete(Unit) // the other in-flight batch of the same provider answers after the final failure
        runCurrent()
        backgroundScope.launch { queue.resolve(route, p, listOf("word nueva")) {} }
        advanceTimeBy(60_000); runCurrent()
        val blocked = calls.size == 2
        assertTrue(blocked, "provider no longer blocked: $calls")
        assertEquals(ProviderHealth.Failed(ProviderErrorKind.QUOTA), queue.health.value[FAST_WEB],
            "health says the engine is fine while the provider stays stopped until resetHealth()")
    }

    // Lane releases and preemption must never leak or double-free a lane.
    @Test fun laneAccountingSurvivesReleaseAbandonAndCompletion() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val r = route.copy(engine = DEEPL_API)
        var current = 0
        var peak = 0
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val p = provider { keys ->
            current++; peak = maxOf(peak, current)
            try {
                gates.getOrPut(keys.first()) { CompletableDeferred() }.await()
                keys.associateWith { "t $it" }
            } finally { current-- }
        }
        var view = queue.replaceViewport(null, r, p, listOf("uno"), backgroundScope)
        advanceTimeBy(30); runCurrent()
        for (text in listOf("dos", "tres", "cuatro", "cinco")) {
            view = queue.replaceViewport(view, r, p, listOf(text), backgroundScope)
            advanceTimeBy(30); runCurrent()
        }
        assertEquals(3, peak, "lanes + 2 in flight at most")
        gates.values.toList().forEach { it.complete(Unit) }
        runCurrent()
        advanceTimeBy(100); runCurrent()
        gates.values.toList().forEach { it.complete(Unit) }
        runCurrent()
        view.close()
        runCurrent()
        assertEquals(0, current)

        // After everything settled, the engine is back to exactly one lane.
        peak = 0
        val hold = CompletableDeferred<Unit>()
        val q = provider { keys -> current++; peak = maxOf(peak, current); try { hold.await(); keys.associateWith { "x" } } finally { current-- } }
        repeat(4) { i -> backgroundScope.launch { queue.resolve(r, q, listOf("palabra $i")) {} }; runCurrent() }
        advanceTimeBy(100); runCurrent()
        assertEquals(1, peak, "a leaked or double-freed lane changes DeepL's concurrency")
        hold.complete(Unit); runCurrent()
    }

    // One key whose Fast Web reply is unreadable (typed PARSE, nothing answered) is not evidence that
    // unrelated requests should stop: only a thrown request or a multi-key batch with no answer cools the lane down.
    @Test fun singleKeyTypedFailureDoesNotDelayAnUnrelatedNewKey() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val calls = mutableListOf<Pair<Long, List<String>>>()
        val p = reporting { keys ->
            calls += testScheduler.currentTime to keys
            if (keys == listOf("malo")) refusal(ProviderErrorKind.PARSE, 200) else ProviderReply(keys.associateWith { "ok" })
        }
        backgroundScope.launch { queue.resolve(route, p, listOf("malo")) {} }
        runCurrent()
        backgroundScope.launch { queue.resolve(route, p, listOf("nuevo")) {} }
        runCurrent()
        assertEquals(listOf(0L to listOf("malo"), 0L to listOf("nuevo")), calls)
    }
}
