package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.telemetry.TraceContext
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.*

/** Everything the coordinator does for one exposure carries that exposure's scan id in the log. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanCoordinatorTraceTest {
    private val s = ScriptedScreen

    @Test fun oneScanIdTagsRecognitionLayoutDisplayAndFirstPaint() = runTest {
        val seen = mutableListOf<Pair<String,String?>>()
        val logged = mutableListOf<Pair<String,String?>>()
        val draws = mutableListOf<DisplayUpdate>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { logged += record.message to TraceContext.current() }
            override fun flush() {}
            override fun close() {}
        }
        val logger = Logger.getLogger("curtain.reading")
        logger.addHandler(handler)
        try {
            val r = ScanCoordinator(backgroundScope,TranslationRoute("es","en",TranslationEngineType.FAST_WEB),
                TranslationQueue(backgroundScope),provider { error("local translations only") },
                recognize = {
                    seen += "recognize" to TraceContext.current()
                    Recognition(listOf(Candidate(s.block(200,"body"),"Body")),1,1)
                },
                prepare = { _,c,text ->
                    seen += "prepare" to TraceContext.current()
                    listOf(s.patch(c.block.bounds.top.toInt(),text))
                },
                view = { ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f) },
                show = { seen += "show" to TraceContext.current(); draws += it },
                nowNs = { testScheduler.currentTime * 1_000_000 })
            r.offer(Probe(s.probe().frame,0)); runCurrent()
            val update = draws.last()
            val id = update.traces.values.single().scan!!.id
            val token = "scan=$id"
            // Tracking shows the empty scene, then recognition, its display, the layout and the display of the line.
            assertEquals(listOf("show","recognize","show","prepare","show"),seen.map { it.first })
            assertTrue(seen.all { it.second == token },"$seen")
            val recognition = logged.single { "event=recognition " in it.first }
            assertTrue(" id=$id " in recognition.first)
            assertEquals(token,recognition.second)

            update.painted(update.scene.patches.single().box,50_000_000L) { logged += it to TraceContext.current() }
            assertEquals(token,logged.single { "event=first_paint " in it.first }.second)

            // The next exposure is a new scan: its tracking, read, layout and display carry a new id, and so
            // does the first paint of the line it moved.
            seen.clear()
            advanceTimeBy(45)
            val shown = draws.size
            r.offer(Probe(s.probe(scroll = 30).frame,currentTime * 1_000_000)); runCurrent()
            val next = seen.first().second
            assertNotNull(next)
            assertNotEquals(token,next)
            assertTrue(seen.all { it.second == next },"$seen")
            val moved = draws[shown]
            moved.painted(moved.scene.patches.single().box,90_000_000L) { logged += it to TraceContext.current() }
            assertEquals(next,logged.single { "event=motion_paint " in it.first }.second)
        } finally { logger.removeHandler(handler) }
        assertNull(TraceContext.current())
    }
}
