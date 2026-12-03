package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

        fun offerFull(frame: CapturedFrame = live, startedMs: Long = test.testScheduler.currentTime,
                      endedMs: Long = test.testScheduler.currentTime) {
            frame.readStrips = { _, columns ->
                stall?.await()
                samples += test.testScheduler.currentTime
                columns.map { it.rows(live.image) }
            }
            reader.offer(Probe(frame,startedMs * 1_000_000L,endedMs * 1_000_000L))
        }
        fun full(frame: CapturedFrame = live, startedMs: Long = test.testScheduler.currentTime) {
            // These replay frames are point exposures, even when delivered late.
            offerFull(frame,startedMs,startedMs)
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

    @Test fun quietStripsOnlyTakeExactChecksAndMotionWakesTheFullCamera() = runTest {
        val r = Replay(this)
        val captures = mutableListOf<Long>()
        backgroundScope.launch {
            while (true) {
                captures += currentTime
                r.offerFull()
                r.reader.awaitNextFullProbe()
            }
        }
        r.tick(5_000)
        assertEquals(listOf(0L, 2_000L, 4_000L), captures)

        r.scroll(32)
        r.tick(80)
        assertEquals(4, captures.size)
        assertTrue(captures.last() in 5_000L..5_080L)
        assertEquals(168, r.positions()["Body"])
        val verified = captures.last()
        val verifiedFrame = r.updates.last().scene.anchor
        r.scroll(32)
        // A single changed pixel outside the sampled column still needs the exact check.
        val image = r.live.image
        image.setRGB(70, 180, image.getRGB(70, 180) xor 0xffffff)
        r.tick(verified + 1_999 - currentTime)
        assertEquals(4, captures.size, "Unchanged resync samples cannot cause redundant captures")
        assertTrue(r.reader.matchesLatest(verifiedFrame))
        r.tick(1)
        assertEquals(verified + 2_000, captures.last())
        assertFalse(r.reader.matchesLatest(verifiedFrame))
    }

    @Test fun motionDuringFullCaptureRequestsFollowUpInsteadOfGettingConsumedByIt() = runTest {
        val r = Replay(this)
        val captures = mutableListOf<Long>()
        backgroundScope.launch {
            while (true) {
                val start = currentTime
                captures += start
                val frame = r.live
                if (captures.size == 2) delay(100)
                r.offerFull(frame, start)
                r.reader.awaitNextFullProbe()
            }
        }
        r.tick(2_030)
        assertEquals(listOf(0L, 2_000L), captures)
        r.scroll(27)
        r.tick(70)
        assertEquals(listOf(0L, 2_000L, 2_100L), captures)
        assertEquals(173, r.positions()["Body"])
    }

    @Test fun readablePageOneMillisecondAfterPatchlessCaptureGetsPromptOcr() = runTest {
        val blank = ScriptedScreen.probe().frame
        blank.image.createGraphics().let { g ->
            try { g.clearRect(0,0,blank.image.width,blank.image.height) } finally { g.dispose() }
        }
        var live = blank
        var view = ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f)
        val scans = mutableListOf<Long>()
        val captures = mutableListOf<Long>()
        val reader = ScanCoordinator(backgroundScope,TranslationRoute("es","en",TranslationEngineType.FAST_WEB),
            TranslationQueue(backgroundScope),provider { error("local") }, recognize = {
                if (it.frame === blank) Recognition(emptyList(),0,1) else {
                    scans += currentTime
                    Recognition(listOf(Candidate(ScriptedScreen.block(200,"texto"),"Text")),1,1)
                }
            }, prepare = { _,_,v -> listOf(ScriptedScreen.patch(200,v)) },
            view = { view },show = {},
            nowNs = { currentTime * 1_000_000L })
        backgroundScope.launch {
            while (true) {
                val frame = live
                captures += currentTime
                frame.readStrips = { _,cols -> cols.map { it.rows(live.image) } }
                reader.offer(Probe(frame,currentTime * 1_000_000L))
                reader.awaitNextFullProbe()
            }
        }
        advanceTimeBy(1)
        live = ScriptedScreen.probe().frame
        advanceTimeBy(60); runCurrent()
        assertTrue(scans.size == 1 && scans.single() in 1L..60L, "Readable OCR starts: $scans")
        val lastCapture = captures.last()
        view = view.copy(y=40f)
        reader.viewportChanged(); runCurrent()
        advanceTimeBy(45); runCurrent()
        assertEquals(lastCapture+45,captures.last(), "Losing strip coverage must interrupt the exact-check wait")
    }

    @Test fun offPatchSpinnerDoesNotChainSlowFullGrabsButScrollStillWakesOne() = runTest {
        val r = Replay(this)
        val still = r.live
        val blink = r.screen.probe().frame
        // 32/500 rows exceeds the former "local" damage budget. It is still not scroll.
        for (y in 318 until 350) for (x in 5..10) {
            still.image.setRGB(x,y,0x3377aa)
            blink.image.setRGB(x,y,0xdd8844)
        }
        val spinner = backgroundScope.launch {
            while (true) {
                delay(80)
                r.live = if (r.live === still) blink else still
            }
        }
        val starts = mutableListOf<Long>()
        backgroundScope.launch {
            while (true) {
                val start = currentTime
                val exposure = r.live
                starts += start
                delay(100)
                r.offerFull(exposure,start)
                r.reader.awaitNextFullProbe()
            }
        }
        r.tick(4_250)
        assertTrue(starts.size in 3..4, "Full grabs during local animation: $starts")
        val count = starts.size
        spinner.cancel()
        r.scroll(30); r.tick(90)
        assertEquals(count+1,starts.size)
        assertEquals(170,r.positions()["Body"])
        r.tick(150) // Finish the scroll verification before introducing unrelated damage.
        val verified = starts.size
        val onPatch = r.screen.probe(scroll=30).frame
        for (y in 170..173) for (x in 5..10) onPatch.image.setRGB(x,y,0)
        r.live = onPatch; r.tick(25)
        assertNull(r.positions()["Body"],"Changed displayed ink must hide before the full grab returns")
        assertEquals(10,r.positions()["Header"])
        assertEquals(verified+1,starts.size,"On-patch damage must wake verification")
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
