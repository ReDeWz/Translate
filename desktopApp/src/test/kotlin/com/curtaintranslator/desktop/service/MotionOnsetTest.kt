package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlin.test.*

/** Only the strip camera sees live pixels between offerFull calls. No Robot or wall-clock sleeps. */
@OptIn(ExperimentalCoroutinesApi::class)
class MotionOnsetTest {
    private class Replay(val test: TestScope, val late: CompletableDeferred<Unit>? = null) {
        val screen = ScriptedScreen
        var live = screen.probe().frame
        var stall: CompletableDeferred<Unit>? = null
        val samples = mutableListOf<Long>()
        val updates = mutableListOf<DisplayUpdate>()
        var scans = 0
        private fun clock() = test.testScheduler.currentTime * 1_000_000L
        val reader = ScanCoordinator(test.backgroundScope,
            TranslationRoute("es","en",TranslationEngineType.FAST_WEB),TranslationQueue(test.backgroundScope),
            provider { error("local translations only") },
            recognize = {
                scans++
                val local = listOf(Candidate(screen.block(10,"head"),"Header"),Candidate(screen.block(200,"body"),"Body"))
                val labels = if (late == null) local else local+Candidate(screen.block(140,"late"),"Later")
                Recognition(labels,labels.size,1)
            },
            prepare = { _,c,text ->
                if (text == "Later") late?.await()
                listOf(screen.patch(c.block.bounds.top.toInt(),text))
            },
            view = { ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f) },
            automatic = { false }, show = { updates += it }, nowNs = ::clock)

        fun full(frame: CapturedFrame = live, startedMs: Long = test.testScheduler.currentTime) {
            frame.readStrips = { _, columns ->
                stall?.await()
                samples += test.testScheduler.currentTime
                columns.map { it.rows(live.image) }
            }
            reader.offer(Probe(frame,startedMs * 1_000_000L))
            test.runCurrent()
        }
        fun tick(ms: Long = 12) { test.advanceTimeBy(ms); test.runCurrent() }
        fun scroll(n: Int) { live = screen.probe(scroll = n).frame }
        fun positions() = updates.last().scene.patches.associate { it.lines.single() to it.box.y }
    }

    @Test fun oneStripUpdateMovesPatchBeforeNextFullFrameAndKeepsPaintTiming() = runTest {
        val r = Replay(this)
        r.full()
        val before = r.updates.size
        r.scroll(31); r.tick()
        assertEquals(before+1,r.updates.size)
        assertEquals(169,r.positions()["Body"])
        val painted = mutableListOf<String>()
        val u = r.updates.last()
        u.painted(u.scene.patches.single { it.lines == listOf("Body") }.box,20_000_000L) { painted += it }
        assertTrue(painted.any { "motionToPaintMs=" in it })
        r.full()
        assertEquals(169,r.positions()["Body"])
        assertEquals(1,r.scans)
    }

    @Test fun ambiguousChangeHidesImmediatelyAndIdenticalFullFrameRestores() = runTest {
        val r = Replay(this)
        val original = r.live
        r.full()
        r.live = r.screen.probe().frame
        for (y in 190..225) for (x in 0 until r.live.image.width)
            r.live.image.setRGB(x,y,0) // Changed rows, no scroll correspondence.
        r.tick()
        assertEquals(mapOf("Header" to 10),r.positions())
        r.live = original
        r.full()
        assertEquals(mapOf("Body" to 200,"Header" to 10),r.positions())
    }

    @Test fun stationaryHeaderIsNotMovedOrHiddenAlongWithBody() = runTest {
        val r = Replay(this)
        r.full()
        val header = r.updates.last().scene.patches.single { it.box.y == 10 }
        r.scroll(40); r.tick()
        assertSame(header,r.updates.last().scene.patches.single { it.lines == listOf("Header") })
        assertEquals(160,r.positions()["Body"])
    }

    @Test fun fullFrameRejectsOrCorrectsPredictionWithoutApplyingItTwice() = runTest {
        val r = Replay(this)
        r.full(); r.scroll(33); r.tick()
        assertEquals(167,r.positions()["Body"])
        r.scroll(18); r.full()
        assertEquals(182,r.positions()["Body"])
        r.scroll(31); r.tick()
        assertEquals(169,r.positions()["Body"])
        r.live.image.setRGB(6,170,r.live.image.getRGB(6,170) xor 0xffffff)
        r.full()
        assertEquals(mapOf("Header" to 10),r.positions())
    }

    @Test fun repeatedScrollCannotRenewDeadlineEvenIfTheCameraStopsAnswering() = runTest {
        val r = Replay(this)
        r.full(); r.scroll(20); r.tick()
        r.tick(88); r.scroll(30); r.tick()
        assertEquals(170,r.positions()["Body"])
        r.stall = CompletableDeferred()
        r.tick(52)
        assertEquals(mapOf("Header" to 10),r.positions())
        r.full()
        assertEquals(170,r.positions()["Body"])
    }

    @Test fun fullCaptureAlreadyInFlightCannotUndoNewerStripEvidence() = runTest {
        val r = Replay(this)
        val old = r.live
        r.full(); r.scroll(23); r.tick()
        val before = r.updates.size
        r.full(old,startedMs = 1)
        assertEquals(177,r.positions()["Body"])
        assertTrue(r.updates.drop(before).none { it.scene.patches.any { p -> p.box.y == 200 } })
    }

    @Test fun staticCadenceBacksOffAndMotionWakesTheFastCadence() = runTest {
        val r = Replay(this)
        r.full(); r.tick(1400)
        val idle = r.samples.takeLast(4).zipWithNext { a,b -> b-a }
        assertTrue(idle.size == 3 && idle.all { it in 60L..100L },"idle intervals: $idle")
        r.scroll(32); r.tick(105)
        assertEquals(168,r.positions()["Body"])
        assertTrue(r.samples.takeLast(2).let { it.last()-it.first() } in 8L..12L)
    }

    @Test fun delayedLayoutCannotRepublishOldPositionsBetweenStripAndVerifier() = runTest {
        val gate = CompletableDeferred<Unit>()
        val r = Replay(this,gate)
        r.full(); r.scroll(30); r.tick()
        assertEquals(170,r.positions()["Body"])
        gate.complete(Unit); runCurrent()
        assertEquals(mapOf("Body" to 170,"Header" to 10,"Later" to 110),r.positions())
    }

    @Test fun olderChangedFullFrameRebasesButDoesNotDoubleApplyNewerPrediction() = runTest {
        val r = Replay(this)
        r.full()
        val inFlight = r.screen.probe(scroll = 11).frame
        r.scroll(37); r.tick()
        val before = r.updates.size
        r.full(inFlight,startedMs = 1)
        assertEquals(163,r.positions()["Body"])
        assertTrue(r.updates.drop(before).none { it.scene.patches.any { p -> p.lines == listOf("Body") && p.box.y != 163 } })
    }

    @Test fun cameraRechecksAfterFullCorrectionEvenIfConsecutiveStripsAreIdentical() = runTest {
        val r = Replay(this)
        val old = r.live
        r.full(); r.scroll(29); r.tick()
        assertEquals(171,r.positions()["Body"])
        r.full(old)
        assertEquals(200,r.positions()["Body"])
        r.tick()
        assertEquals(171,r.positions()["Body"])
    }
}
