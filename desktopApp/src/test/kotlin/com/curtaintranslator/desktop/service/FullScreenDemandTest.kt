package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.capture.Probe
import com.curtaintranslator.desktop.capture.ScriptedScreen
import com.curtaintranslator.desktop.translation.TranslationEngineType.*
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.CurtainDirection.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class FullScreenDemandTest {
    private val route = TranslationRoute("es", "en", FAST_WEB)
    private fun block(y: Int) = OcrTextBlock(BoundingBox(0f, y.toFloat(), 20f, y + 5f),
        "row $y", 1, 5f, emptyList())

    @Test fun translatedSideThenLookaheadThenOriginalSideInBothDirections() {
        val blocks = listOf(980, 100, 550, 995, 1190, 1300, 760).map(::block)
        val above = ReadingView(1000f, 1600f, ABOVE_TRANSLATED, 100f).fullScreenDemand(blocks, FAST_WEB)
        assertEquals(listOf(995, 980, 760, 550, 100).map(::block), above.viewport)
        assertEquals(listOf(1190, 1300).map(::block), above.tail)

        val below = ReadingView(1000f, 1600f, BELOW_TRANSLATED, 100f).fullScreenDemand(blocks, DEEPL_API)
        assertEquals(listOf(1190, 1300, 995, 980).map(::block), below.viewport)
        assertEquals(listOf(760, 550, 100).map(::block), below.tail)

        val band = ReadingView(1000f, 1600f, BAND_ONLY, 100f).fullScreenDemand(blocks, FAST_WEB)
        assertEquals(listOf(995, 980, 1190).map(::block), band.viewport)
        assertEquals(listOf(760, 1300, 550, 100).map(::block), band.tail)
    }

    @Test fun webTailBudgetSurvivesViewportReplacementAndResetsForAnotherPage() = runTest {
        for (engine in listOf(FAST_WEB, DEEPL_API)) {
            val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime },
                coalescingWindowMs = 0)
            val calls = mutableListOf<String>()
            val p = provider { keys -> calls += keys; keys.associateWith { "translated $it" } }
            val above = List(130) { "paragraph $it" }
            val later = List(10) { "later paragraph $it" }
            val r = route.copy(engine = engine)
            suspend fun submit(page: Long, viewport: List<String>, tail: List<String>) {
                queue.replaceViewport(null, r, p, viewport, backgroundScope, page, tail).collect {}
            }
            submit(1, listOf("visible"), above)
            assertEquals(listOf("visible") + above.take(120), calls)
            submit(1, listOf(above.last()), later)
            assertEquals(above.last(), calls.last())
            assertEquals(122, calls.size)
            submit(2, emptyList(), later)
            assertEquals(later, calls.takeLast(10))
        }
    }

    @Test fun ollamaKeepsViewportAndLookaheadOnly() = runTest {
        val blocks = listOf(200, 495, 540, 750).map(::block)
        val demand = ReadingView(500f, 1000f, ABOVE_TRANSLATED, 100f).fullScreenDemand(blocks, OLLAMA_LOCAL)
        assertEquals(listOf(495, 200, 540).map(::block), demand.viewport)
        assertTrue(demand.tail.isEmpty())
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val calls = mutableListOf<String>()
        val p = provider { keys -> calls += keys; keys.associateWith { "translated $it" } }
        queue.replaceViewport(null, route.copy(engine = OLLAMA_LOCAL), p,
            demand.viewport.map { it.text }, backgroundScope, 1, listOf("unexpected tail")).collect {}
        assertEquals(demand.viewport.map { it.text }, calls)
    }

    @Test fun newViewportPreemptsAnOlderTailWaitingForTheProviderSlot() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val calls = mutableListOf<List<String>>()
        val free = CompletableDeferred<Unit>()
        val p = provider { keys ->
            calls += keys
            if (calls.size == 1) free.await()
            keys.associateWith { "translated $it" }
        }
        val visible = List(40) { "visible $it" }
        val tail = List(90) { "tail $it" }
        val r = route.copy(engine = DEEPL_API)
        val first = queue.replaceViewport(null, r, p, visible, backgroundScope, 1, tail)
        val initial = backgroundScope.launch { first.collect {} }
        advanceTimeBy(25); runCurrent()
        assertEquals(listOf(visible), calls)
        val newViewport = listOf("newly visible", tail.last())
        val second = queue.replaceViewport(first, r, p, newViewport, backgroundScope, 1, tail)
        initial.cancel()
        val next = launch { second.collect {} }
        free.complete(Unit)
        runCurrent()
        // The viewport request carries visible keys only; tail follows ten keys at a time.
        assertEquals(newViewport, calls[1])
        assertTrue(calls.drop(2).all { it.size <= 10 }, "${calls.drop(2).map { it.size }}")
        assertEquals(visible + newViewport + tail.dropLast(1), calls.flatten())
        next.join()
    }

    @Test fun coordinatorRequestsTailAfterViewportButPaintsOnlyViewportBlocks() = runTest {
        val s = ScriptedScreen
        val calls = mutableListOf<List<String>>()
        val prepared = mutableListOf<String>()
        val updates = mutableListOf<DisplayUpdate>()
        // Clip [0, 100] plus 60 px lookahead: "visible" is viewport, "near" and "far" are tail.
        val view = ReadingView(100f, 500f, ABOVE_TRANSLATED, 80f)
        val coordinator = ScanCoordinator(backgroundScope, route, TranslationQueue(backgroundScope,
            nowMs = { testScheduler.currentTime }),
            provider { keys -> calls += keys; keys.associateWith { "T:$it" } },
            recognize = {
                val words = listOf(Candidate(s.block(420, "far")), Candidate(s.block(50, "visible")),
                    Candidate(s.block(300, "near")))
                Recognition(words, words.size, 1)
            },
            prepare = { _, c, value -> prepared += c.block.text; listOf(s.patch(c.block.bounds.top.toInt(), value)) },
            view = { view }, automatic = { false }, show = { updates += it },
            nowNs = { testScheduler.currentTime * 1_000_000L })
        coordinator.offer(Probe(s.probe().frame, 0L)); runCurrent()
        advanceTimeBy(10_000); runCurrent()

        assertEquals(listOf("visible", "near", "far"), calls.flatten())
        assertEquals(listOf("visible"), prepared)
        val painted = updates.flatMap { u -> u.scene.patches.flatMap { it.lines } }
        assertTrue("T:visible" in painted, "Viewport translation must be painted: $painted")
        assertTrue(painted.none { it == "T:near" || it == "T:far" }, "Tail must never be painted: $painted")
    }

    @Test fun viewportNeverWaitsBehindTailWorkAndCancelledTailIsNeverCached() = runTest {
        for ((engine, lanes) in listOf(FAST_WEB to 3, DEEPL_API to 1)) {
            class Call(val start: Long, val keys: List<String>) {
                var cancelled = false
                var end = Long.MAX_VALUE
            }
            val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
            val calls = mutableListOf<Call>()
            val r = route.copy(engine = engine)
            // A provider that finishes its HTTP exchange even when cancelled, so a cancelled request has
            // a reply in hand: the queue must still drop it.
            val p = provider { keys ->
                val call = Call(testScheduler.currentTime, keys).also { calls += it }
                withContext(NonCancellable) { delay(600) }
                call.end = testScheduler.currentTime
                call.cancelled = !currentCoroutineContext().isActive
                keys.associateWith { "${calls.indexOf(call)}|$it" }
            }
            val tail = List(100) { "tail paragraph $it" }
            // Every lane but one is busy with visible text; the last one carries tail work.
            val visible = List(25 * (lanes - 1)) { "visible line $it" }
            val first = queue.replaceViewport(null, r, p, visible, backgroundScope, 1, tail)
            backgroundScope.launch { first.collect {} }
            advanceTimeBy(26); runCurrent()
            assertEquals(lanes, calls.size, "$engine")
            val tailCall = calls.last()
            assertTrue(tailCall.keys.all { it in tail } && tailCall.keys.size <= 10, "$engine ${tailCall.keys}")

            advanceTimeBy(74); runCurrent()
            val arrival = testScheduler.currentTime
            val newViewport = listOf("new visible line a", "new visible line b")
            val delivered = linkedMapOf<String, String>()
            val second = queue.replaceViewport(first, r, p, newViewport, backgroundScope, 1, tail)
            backgroundScope.launch { second.collect { delivered += it } }
            advanceTimeBy(30); runCurrent()
            val viewportCall = calls.single { "new visible line a" in it.keys }
            assertTrue(viewportCall.start - arrival in 25L..30L,
                "$engine viewport started ${viewportCall.start - arrival} ms after arriving")
            assertEquals(newViewport, viewportCall.keys)

            // Provider work runs in the background scope: advance past every remaining request.
            advanceTimeBy(30_000); runCurrent()
            assertTrue(tailCall.cancelled, "$engine: the in-flight tail request frees its lane")
            val cancelled = calls.indices.filter { calls[it].cancelled }.toSet()
            assertEquals(setOf(calls.indexOf(tailCall)), cancelled)
            for (key in tail + newViewport) {
                val value = assertNotNull(delivered[key], "$engine $key")
                assertTrue(value.substringBefore('|').toInt() !in cancelled, "$engine cached a cancelled reply: $value")
            }
            // Tail work: at most ten keys per request and one request at a time.
            val tailCalls = calls.filter { call -> call.keys.all { it in tail } && !call.cancelled }
            assertTrue(tailCalls.all { it.keys.size <= 10 }, "$engine ${tailCalls.map { it.keys.size }}")
            for (a in tailCalls) for (b in tailCalls) if (a !== b)
                assertTrue(a.end <= b.start || b.end <= a.start, "$engine overlapping tail requests")
        }
    }

    @Test fun queuedTailCannotTakeTheSlotWhileAnotherViewportCoalesces() = runTest {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime })
        val calls = mutableListOf<Pair<Long, List<String>>>()
        val release = CompletableDeferred<Unit>()
        val r = route.copy(engine = DEEPL_API)
        val p = provider { keys ->
            calls += testScheduler.currentTime to keys
            if (calls.size == 1) release.await()
            keys.associateWith { "translated $it" }
        }
        val initial = List(40) { "visible $it" }
        val old = queue.replaceViewport(null, r, p, initial, backgroundScope, 1, listOf("speculative"))
        backgroundScope.launch { old.collect {} }
        advanceTimeBy(25); runCurrent()
        val foreground = provider { keys ->
            calls += testScheduler.currentTime to keys
            keys.associateWith { "translated $it" }
        }
        launch { queue.resolve(r, foreground, listOf("new viewport")) {} }
        runCurrent()
        release.complete(Unit)
        advanceTimeBy(24); runCurrent()
        assertEquals(listOf(25L to initial), calls)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(25L to initial, 50L to listOf("new viewport"), 50L to listOf("speculative")), calls)
    }
}
