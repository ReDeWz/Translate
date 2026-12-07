package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import kotlin.test.*

/** The actor, a stale OCR result and the EDT freshness check share one comparison per frame pair. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanCoordinatorComparisonTest {
    private val s = ScriptedScreen
    private fun DisplayUpdate.positions() = scene.patches.associate { it.lines.single() to it.box.y }
    private fun TestScope.probe(vararg rows: Int) =
        Probe(s.probe().frame.also { f -> for (y in rows) f.image.setRGB(60,y,0) },currentTime * 1_000_000)

    @Test fun eachFramePairIsComparedOnceAcrossActorStaleResultAndPaint() = runTest {
        val verdicts = FrameMotionVerdicts()
        val gate = CompletableDeferred<Unit>()
        val draws = mutableListOf<DisplayUpdate>()
        var reads = 0
        val r = ScanCoordinator(backgroundScope,TranslationRoute("es","en",TranslationEngineType.FAST_WEB),
            TranslationQueue(backgroundScope),provider { error("local translations only") },
            recognize = {
                if (++reads == 2) gate.await()
                Recognition(listOf(Candidate(s.block(200,"body"),"Body")),1,1)
            },
            prepare = { _,c,text -> listOf(s.patch(c.block.bounds.top.toInt(),text)) },
            view = { ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f) }, show = { draws += it },
            nowNs = { testScheduler.currentTime * 1_000_000 }, verdicts = verdicts)
        r.offer(probe()); runCurrent()
        val shown = draws.last()
        val anchor = shown.scene.anchor
        assertEquals(0,verdicts.compared)

        // Same pixels in a new exposure: one comparison by the actor, none by paints before or after it.
        advanceTimeBy(45)
        r.offer(probe())
        assertTrue(r.matchesLatest(anchor))
        runCurrent()
        repeat(3) { assertTrue(r.matchesLatest(anchor)) }
        assertEquals(1,verdicts.compared)

        // A change off the line: the actor compares once and starts a read that blocks; paints reuse it.
        advanceTimeBy(45)
        r.offer(probe(400)); runCurrent()
        assertEquals(2,reads)
        repeat(3) { assertTrue(r.matchesLatest(draws.last().scene.anchor)) }
        assertFalse(r.matchesLatest(anchor))
        assertEquals(2,verdicts.compared)

        // A newer change arrives during the read; its stale result reuses the actor's comparison.
        advanceTimeBy(45)
        r.offer(probe(420)); runCurrent()
        assertEquals(3,verdicts.compared)
        gate.complete(Unit); runCurrent()
        assertEquals(3,verdicts.compared)
        assertEquals(mapOf("Body" to 200),draws.last().positions())
    }
}
