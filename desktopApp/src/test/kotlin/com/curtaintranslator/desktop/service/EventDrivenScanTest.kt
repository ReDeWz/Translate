package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class EventDrivenScanTest {
    private fun TestScope.reader(scan: suspend (Probe) -> Recognition) = ScanCoordinator(
        backgroundScope,TranslationRoute("es","en",TranslationEngineType.FAST_WEB),TranslationQueue(backgroundScope),
        provider { error("local only") },recognize=scan,prepare={ _,_,v -> listOf(ScriptedScreen.patch(200,v)) },
        view={ ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f) },show={},
        nowNs={ testScheduler.currentTime*1_000_000 })
    private fun TestScope.offer(reader: ScanCoordinator,vararg rows: Int) {
        val frame = ScriptedScreen.probe().frame
        for (row in rows) frame.image.setRGB(35,row,0)
        reader.offer(Probe(frame,currentTime*1_000_000))
        runCurrent()
    }

    @Test fun nonScrollEditsStartAt350MsAfterThePreviousStartWithTheLatestFrame() = runTest {
        val starts = mutableListOf<Pair<Long,Long>>() // start time to frame time, both in ms
        val r = reader { starts += currentTime to it.timeNs/1_000_000; Recognition(emptyList(),1,1) }
        offer(r) // First frame: immediate.
        for (row in listOf(120,140,260,300)) { advanceTimeBy(10); offer(r,row) }
        assertEquals(listOf(0L to 0L,10L to 10L),starts)
        advanceTimeBy(319); runCurrent()
        assertEquals(2,starts.size)
        advanceTimeBy(1); runCurrent()
        assertEquals(360L to 40L,starts.last())
    }

    @Test fun threePhaseIndicatorOffThePatchesIsPacedAt350Ms() = runTest {
        val starts = mutableListOf<Long>()
        val r = reader { starts += currentTime; Recognition(emptyList(),1,1) }
        offer(r)
        // Rows A, B and C light in turn, two at a time: no two consecutive frames damage the same rows.
        val phases = listOf(intArrayOf(100,300),intArrayOf(300,420),intArrayOf(420,100))
        for (i in 0 until 24) { advanceTimeBy(45); offer(r,*phases[i%3]) }
        assertTrue(starts.size >= 3,"OCR must keep running at the paced cadence: $starts")
        assertTrue(starts.drop(1).zipWithNext { a,b -> b-a }.all { it >= 350 },"OCR starts: $starts")
    }

    @Test fun busyWorkerConsumesOnlyLatestChangedFrame() = runTest {
        val starts = mutableListOf<Long>()
        val ordinals = mutableListOf<Long>()
        val gate = CompletableDeferred<Unit>()
        val r = reader {
            starts += it.timeNs
            ordinals += currentCoroutineContext()[OcrObservation]!!.sequence
            gate.await()
            Recognition(emptyList(),1,1)
        }
        offer(r); advanceTimeBy(5); offer(r,120); advanceTimeBy(5); offer(r,270)
        assertEquals(listOf(0L),starts)
        gate.complete(Unit); runCurrent()
        assertEquals(listOf(0L,10_000_000L),starts)
        assertEquals(listOf(1L,3L),ordinals)
    }

    @Test fun fullScreenAnimationDoesNotNeedStationaryLandmarksToBePaced() = runTest {
        val starts=mutableListOf<Long>()
        val r=reader { starts+=currentTime; Recognition(emptyList(),1,1) }
        fun offerPage(i: Int) {
            r.offer(Probe(ScriptedScreen.probe(page=i).frame,currentTime*1_000_000))
            runCurrent()
        }
        offerPage(1); advanceTimeBy(10); offerPage(2); advanceTimeBy(10); offerPage(3)
        assertEquals(listOf(0L,10L),starts)
        advanceTimeBy(340); runCurrent()
        assertEquals(listOf(0L,10L,360L),starts)
    }

    @Test fun quietSampledPageWakesAt900MsAndEvidenceWakesItEarlier() = runTest {
        var live = ScriptedScreen.probe().frame
        val r = reader { Recognition(listOf(Candidate(ScriptedScreen.block(200,"texto"),"Text")),1,1) }
        val captures = mutableListOf<Long>()
        backgroundScope.launch {
            while (true) {
                live.readStrips = { _,cols -> cols.map { it.rows(live.image) } }
                captures += currentTime
                r.offer(Probe(live,currentTime*1_000_000))
                r.awaitNextFullProbe()
            }
        }
        advanceTimeBy(899); runCurrent()
        assertEquals(listOf(0L),captures)
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(0L,900L),captures)
        live = ScriptedScreen.probe(scroll=30).frame
        advanceTimeBy(100); runCurrent()
        assertTrue(captures.last() in 901L..1000L)
    }
}
