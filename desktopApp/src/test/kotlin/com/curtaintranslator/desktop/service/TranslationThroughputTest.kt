package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.translation.PersistentTranslationCache
import com.curtaintranslator.desktop.translation.TranslationEngineType.*
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.CurtainDirection.ABOVE_TRANSLATED
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class TranslationThroughputTest {
    private val route = TranslationRoute("es", "en", FAST_WEB)

    @Test fun densePageCoalescesTwentyTricklingRequestsIntoAtMostElevenBatches() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val texts = List(250) { "paragraph $it" }
        val batches = mutableListOf<List<String>>()
        val delivered = mutableMapOf<String, String>()
        var running = 0
        var peak = 0
        val p = provider { batch ->
            batches += batch
            peak = maxOf(peak, ++running)
            try {
                delay(367)
                batch.associateWith { "translated $it" }
            } finally {
                running--
            }
        }

        repeat(20) { i ->
            launch {
                delay(i * 5L / 2)
                queue.resolve(route, p, texts.subList(i * texts.size / 20, (i + 1) * texts.size / 20)) {
                    delivered.putAll(it)
                }
            }
        }
        advanceTimeBy(2_000)
        runCurrent()

        assertTrue(batches.size <= 11, "batch sizes: ${batches.map { it.size }}")
        assertTrue(batches.all { it.size in 1..25 })
        assertEquals(3, peak)
        assertEquals(texts, batches.flatten())
        assertEquals(texts.associateWith { "translated $it" }, delivered)
    }

    @Test fun oneVisibleMissLeavesWithinTheDefaultWindow() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val sent = mutableListOf<Long>()
        launch {
            queue.resolve(route, provider { keys ->
                sent += testScheduler.currentTime
                keys.associateWith { "hello" }
            }, listOf("hola")) {}
        }
        runCurrent()
        assertTrue(sent.isEmpty())
        advanceTimeBy(30)
        runCurrent()
        assertTrue(sent.single() in 20L..30L)
    }

    @Test fun currentViewSendsNearestTranslatedSideBeforeLookahead() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val view = ReadingView(500f, 1000f, ABOVE_TRANSLATED, 100f)
        val blocks = ((200..490 step 10).toList() + listOf(520, 510, 750)).map { y ->
            OcrTextBlock(BoundingBox(0f, y.toFloat(), 20f, y + 5f), "row $y", 1, 5f, emptyList())
        }
        val batches = mutableListOf<List<String>>()
        val p = provider { keys -> batches += keys; keys.associateWith { "translated $it" } }
        val obsolete = launch { queue.resolve(route, p, listOf("row 510", "row 750", "row 490")) {} }
        runCurrent()
        advanceTimeBy(5)
        obsolete.cancel()
        launch { queue.resolve(route, p, view.prioritize(blocks).map { it.text }) {} }
        advanceTimeBy(30)
        runCurrent()

        assertEquals((490 downTo 250 step 10).map { "row $it" }, batches.first())
        assertEquals((240 downTo 200 step 10).map { "row $it" } + listOf("row 510", "row 520"), batches.last())
        assertEquals(2, batches.size)
    }

    @Test fun allProvidersRespectTheirBatchPayloadLimits() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val longTexts = List(25) { "${"é".repeat(60)} $it" }
        for ((engine, texts, expectedSizes) in listOf(
            Triple(FAST_WEB, longTexts, listOf(13, 12)),
            Triple(DEEPL_API, List(45) { "item $it" }, listOf(40, 5)),
            Triple(OLLAMA_LOCAL, List(25) { "item $it" }, listOf(12, 12, 1)),
        )) {
            val calls = mutableListOf<List<String>>()
            queue.resolve(route.copy(engine = engine), provider { keys ->
                calls += keys
                keys.associateWith { "translated $it" }
            }, texts) {}
            assertEquals(expectedSizes, calls.map { it.size })
            assertEquals(texts, calls.flatten())
            if (engine == FAST_WEB) assertTrue(calls.all { keys ->
                keys.joinToString("&") { "q=" + URLEncoder.encode(it, StandardCharsets.UTF_8) }.length <= 4800
            })
        }
    }

    @Test fun cooldownExpiryFlushesWaitingMissesWithoutAnotherWindow() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val calls = mutableListOf<Pair<Long, List<String>>>()
        val p = provider { keys ->
            calls += testScheduler.currentTime to keys
            if (calls.size == 1) emptyMap() else keys.associateWith { "translated $it" }
        }
        launch { queue.resolve(route, p, listOf("first", "second")) {} }
        advanceTimeBy(30)
        val firstDispatch = calls.single().first
        launch { queue.resolve(route, p, listOf("new miss")) {} }
        advanceTimeBy(firstDispatch + 1_000 - testScheduler.currentTime)
        assertEquals(1, calls.size)
        runCurrent()
        assertEquals(firstDispatch + 1_000 to listOf("first", "second", "new miss"), calls.last())
    }

    @Test fun canceledSubscriberCanHandOffAnAlreadyDispatchedKey() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<List<String>>()
        val p = provider { keys ->
            calls += keys
            release.await()
            keys.associateWith { "hello" }
        }
        val obsolete = launch { queue.resolve(route, p, listOf("hola")) { fail("obsolete delivery") } }
        advanceTimeBy(30)
        runCurrent()
        assertEquals(listOf(listOf("hola")), calls)
        obsolete.cancel()
        var delivered = emptyMap<String, String>()
        launch { queue.resolve(route, p, listOf(" hola ")) { delivered = it } }
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(listOf("hola")), calls)
        assertEquals(mapOf(" hola " to "hello"), delivered)
    }

    @Test fun replacedViewportFreesItsLaneButLateRepliesStillReachBothCaches() = runTest {
        val directory = Files.createTempDirectory("curtain-lanes-test")
        try {
            val disk = PersistentTranslationCache(directory, StandardTestDispatcher(testScheduler))
            val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, diskCache = disk)
            val r = route.copy(engine = DEEPL_API)
            val calls = mutableListOf<Pair<Long, List<String>>>()
            val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
            val p = provider { keys ->
                calls += testScheduler.currentTime to keys
                gates.getOrPut(keys.first()) { CompletableDeferred() }.await()
                keys.associateWith { "translated $it" }
            }
            var view = queue.replaceViewport(null, r, p, listOf("uno"), backgroundScope)
            advanceTimeBy(30); runCurrent()
            assertEquals(listOf(25L to listOf("uno")), calls)

            // DeepL has one lane: "uno" left the screen, so "dos" goes out after its own 25 ms window.
            view = queue.replaceViewport(view, r, p, listOf("dos"), backgroundScope)
            advanceTimeBy(24); runCurrent()
            assertEquals(1, calls.size)
            advanceTimeBy(1); runCurrent()
            assertEquals(55L to listOf("dos"), calls.last())
            advanceTimeBy(5)
            view = queue.replaceViewport(view, r, p, listOf("tres"), backgroundScope)
            advanceTimeBy(30); runCurrent()
            assertEquals(85L to listOf("tres"), calls.last())

            // Lane limit + 2: a fourth request waits for one of the three in flight.
            advanceTimeBy(5)
            view = queue.replaceViewport(view, r, p, listOf("cuatro"), backgroundScope)
            advanceTimeBy(500); runCurrent()
            assertEquals(3, calls.size)
            gates.getValue("uno").complete(Unit)
            runCurrent()
            assertEquals(listOf("cuatro"), calls.last().second)

            queue.resolve(r, provider { fail("a late reply must stay cached") }, listOf("uno")) {
                assertEquals(mapOf("uno" to "translated uno"), it)
            }
            assertEquals("translated uno", disk.get(r, "uno"))
            gates.values.forEach { it.complete(Unit) }
            view.close()
            disk.flushAndClose()
        } finally {
            Files.walk(directory).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        }
    }

    @Test fun firstBatchAfterAViewportChangeCarriesTheEightKeysNearestTheCurtain() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val batches = mutableListOf<Pair<Long, List<String>>>()
        val p = provider { keys -> batches += testScheduler.currentTime to keys; keys.associateWith { "translated $it" } }
        val start = queue.replaceViewport(null, route, p, listOf("inicio"), backgroundScope)
        advanceTimeBy(100); runCurrent()
        assertEquals(listOf(25L to listOf("inicio")), batches)

        val view = ReadingView(500f, 1000f, ABOVE_TRANSLATED, 100f)
        val blocks = ((200..490 step 10).toList() + listOf(520, 510, 750)).map { y ->
            OcrTextBlock(BoundingBox(0f, y.toFloat(), 20f, y + 5f), "row $y", 1, 5f, emptyList())
        }
        val ordered = view.prioritize(blocks).map { it.text }
        val changed = queue.replaceViewport(start, route, p, ordered, backgroundScope)
        advanceTimeBy(24); runCurrent()
        assertEquals(1, batches.size)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(125L to ordered.take(8), 125L to ordered.drop(8)), batches.drop(1))
        assertEquals((490 downTo 420 step 10).map { "row $it" }, batches[1].second)
        changed.close()
    }

    @Test fun batchLogReportsWaitFromTheOldestKeyRatherThanTheLatestArrival() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 25)
        val events = mutableListOf<String>()
        val logger = Logger.getLogger("curtain.reading")
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { events += record.message }
            override fun flush() = Unit
            override fun close() = Unit
        }
        logger.addHandler(handler)
        try {
            val p = provider { keys -> keys.associateWith { "translated $it" } }
            launch { queue.resolve(route, p, listOf("first")) {} }
            launch { delay(24); queue.resolve(route, p, listOf("second")) {} }
            advanceTimeBy(25)
            runCurrent()
            val event = events.single { it.startsWith("event=provider_batch ") }
            assertTrue("requested=2" in event, event)
            assertTrue("queuedMs=25" in event, event)
        } finally {
            logger.removeHandler(handler)
        }
    }
}
