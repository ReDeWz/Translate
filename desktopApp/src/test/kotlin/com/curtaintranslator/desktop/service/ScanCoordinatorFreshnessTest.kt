package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.*

/** Displayed paint is judged against the exposure the actor has processed, never a probe still in its mailbox. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanCoordinatorFreshnessTest {
    private val s = ScriptedScreen
    private fun DisplayUpdate.positions() = scene.patches.associate { it.lines.single() to it.box.y }

    private class Reader(test: TestScope, private val gate: () -> CompletableDeferred<Unit>? = { null }) {
        val state = DesktopCurtainState(isActive = true, excludeFromCaptureVerified = true,
            monitors = listOf(ScriptedScreen.probe().frame.monitor))
        val draws = mutableListOf<DisplayUpdate>()
        val coordinator = ScanCoordinator(test.backgroundScope, state.route(), TranslationQueue(test.backgroundScope),
            provider { error("local translations only") },
            recognize = { Recognition(listOf(Candidate(ScriptedScreen.block(200,"body"),"Body")),1,1) },
            prepare = { _,c,text -> listOf(ScriptedScreen.patch(c.block.bounds.top.toInt(),text)) },
            view = { ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f) }, show = { gate()?.await(); draws += it },
            automatic = { false }, nowNs = { test.testScheduler.currentTime * 1_000_000 })
        fun fresh(update: DisplayUpdate) = isReadingPaintFresh(update,state,true,coordinator::matchesLatest)
    }

    @Test fun unprocessedProbeWithAConflictKeepsThePaintUntilTheActorHidesTheLine() = runTest {
        val r = Reader(this)
        r.coordinator.offer(Probe(s.probe().frame,0)); runCurrent()
        val shown = r.draws.last()
        assertEquals(mapOf("Body" to 200),shown.positions())
        advanceTimeBy(45)
        // A caret blinks inside the translated line. The capture loop offered it; the actor has not run.
        val blink = s.probe().frame.also { for (y in 202..206) it.image.setRGB(8,y,0) }
        r.coordinator.offer(Probe(blink,currentTime * 1_000_000))
        assertTrue(r.coordinator.matchesLatest(shown.scene.anchor))
        assertTrue(r.fresh(shown),"an unprocessed probe alone must not blank the overlay")
        runCurrent()
        // Processed: the conflict at the visible box decides exactly as before.
        assertFalse(r.fresh(shown))
        assertEquals(emptyMap(),r.draws.last().positions())
        assertTrue(r.fresh(r.draws.last()))
    }

    @Test fun unprocessedScrollKeepsThePaintAndTheProcessedOneMovesIt() = runTest {
        val r = Reader(this)
        r.coordinator.offer(Probe(s.probe().frame,0)); runCurrent()
        val shown = r.draws.last()
        advanceTimeBy(45)
        r.coordinator.offer(Probe(s.probe(scroll = 30).frame,currentTime * 1_000_000))
        assertTrue(r.fresh(shown))
        runCurrent()
        assertFalse(r.fresh(shown))
        assertEquals(mapOf("Body" to 170),r.draws.last().positions())
    }

    @Test fun paintStaysFreshWhileTheActorIsStillFollowingAScroll() = runTest {
        var during: (() -> Unit)? = null
        val draws = mutableListOf<DisplayUpdate>()
        lateinit var coordinator: ScanCoordinator
        coordinator = ScanCoordinator(backgroundScope,TranslationRoute("es","en",
            com.curtaintranslator.desktop.translation.TranslationEngineType.FAST_WEB),TranslationQueue(backgroundScope),
            provider { error("local translations only") },
            recognize = { Recognition(listOf(Candidate(s.block(200,"body"),"Body")),1,1) },
            prepare = { _,c,text -> listOf(s.patch(c.block.bounds.top.toInt(),text)) },
            // The actor asks for the view while it arranges the followed lines, before it publishes them.
            view = { during?.invoke(); during = null; ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f) },
            show = { draws += it }, automatic = { false }, nowNs = { testScheduler.currentTime * 1_000_000 })
        coordinator.offer(Probe(s.probe().frame,0)); runCurrent()
        val shown = draws.last()
        var midway: Boolean? = null
        during = { midway = coordinator.matchesLatest(shown.scene.anchor) }
        advanceTimeBy(45)
        coordinator.offer(Probe(s.probe(scroll = 30).frame,currentTime * 1_000_000)); runCurrent()
        assertEquals(true,midway,"a paint while the actor is still following the scroll must keep the overlay")
        assertFalse(coordinator.matchesLatest(shown.scene.anchor))
        assertEquals(mapOf("Body" to 170),draws.last().positions())
    }

    @Test fun identicalProcessedProbeKeepsThePaintFreshWithoutANewDisplay() = runTest {
        val r = Reader(this)
        val frame = s.probe().frame
        r.coordinator.offer(Probe(frame,0)); runCurrent()
        val shown = r.draws.last()
        val draws = r.draws.size
        advanceTimeBy(900)
        r.coordinator.offer(Probe(s.probe().frame,currentTime * 1_000_000)); runCurrent()
        assertTrue(r.fresh(shown))
        assertEquals(draws,r.draws.size)
    }

    @Test fun trackingReportsHowLongAnOfferedExposureWaitedForTheActor() = runTest {
        var gate: CompletableDeferred<Unit>? = null
        val r = Reader(this) { gate }
        val events = mutableListOf<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { if ("event=tracking " in record.message) events += record.message }
            override fun flush() {}
            override fun close() {}
        }
        val logger = Logger.getLogger("curtain.reading")
        logger.addHandler(handler)
        try {
            r.coordinator.offer(Probe(s.probe().frame,0)); runCurrent()
            gate = CompletableDeferred()
            advanceTimeBy(45)
            r.coordinator.offer(Probe(s.probe(scroll = 30).frame,currentTime * 1_000_000)); runCurrent()
            advanceTimeBy(15) // The actor is still handing the moved line to Swing.
            r.coordinator.offer(Probe(s.probe(scroll = 30).frame,currentTime * 1_000_000)); runCurrent()
            advanceTimeBy(20)
            gate!!.complete(Unit); runCurrent()
            advanceTimeBy(5_000 - currentTime)
            r.coordinator.offer(Probe(s.probe(scroll = 30).frame,currentTime * 1_000_000)); runCurrent()
        } finally { logger.removeHandler(handler) }
        val tracking = events.single()
        assertTrue("probes=4 " in tracking,tracking)
        assertTrue(" processLagMsAvg=5 " in tracking,tracking)
        assertTrue(" processLagMsMax=20 " in tracking,tracking)
    }
}
