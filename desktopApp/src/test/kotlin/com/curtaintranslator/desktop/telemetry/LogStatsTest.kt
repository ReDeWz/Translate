package com.curtaintranslator.desktop.telemetry

import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LogStatsTest {
    @Test
    fun recordsMillisecondFieldsPerEventWithNearestRankPercentiles() {
        val stats = LogStats(window = 512, errorCapacity = 50)
        (1..100).shuffled(Random(7)).forEach { stats.record(LogLevel.INFO, "event=ocr_stages recognizeMs=$it.0 blocks=3", null) }

        val series = stats.snapshot().series.single()

        assertEquals(SeriesStats("ocr_stages.recognizeMs", count = 100, window = 100, p50 = 50.0, p95 = 95.0, max = 100.0), series)
    }

    @Test
    fun percentilesUseOnlyTheRollingWindow() {
        val stats = LogStats(window = 10, errorCapacity = 50)
        (1..20).forEach { stats.record(LogLevel.INFO, "event=first_paint id=$it firstPaintMs=$it", null) }

        assertEquals(
            SeriesStats("first_paint.firstPaintMs", count = 20, window = 10, p50 = 15.0, p95 = 20.0, max = 20.0),
            stats.snapshot().series.single(),
        )
    }

    @Test
    fun onlyNumericKeysEndingInMsBecomeSeriesAndEveryEventIsCounted() {
        val stats = LogStats(window = 16, errorCapacity = 50)
        stats.record(LogLevel.INFO, "event=probe fooMs=abc barMs=-2.5 ms=3 sizePx=4 waitMs= paintMsP50=9 bazMs=1e3", null)
        stats.record(LogLevel.INFO, "event=probe barMs=4", null)
        stats.record(LogLevel.INFO, "event=other", null)
        stats.record(LogLevel.INFO, "noEventMs=5", null)

        val snapshot = stats.snapshot()

        assertEquals(listOf("probe.barMs"), snapshot.series.map { it.name })
        assertEquals(SeriesStats("probe.barMs", 2, 2, -2.5, 4.0, 4.0), snapshot.series.single())
        assertEquals(mapOf("probe" to 2L, "other" to 1L), snapshot.eventCounts)
    }

    @Test
    fun keepsTheLatestErrorAndWarningLinesOldestFirst() {
        val stats = LogStats(window = 16, errorCapacity = 3)
        stats.record(LogLevel.INFO, "event=fine", "INFO line")
        (1..5).forEach { stats.record(if (it % 2 == 0) LogLevel.WARN else LogLevel.ERROR, "event=error n=$it", "line $it") }

        assertEquals(listOf("line 3", "line 4", "line 5"), stats.recentErrors(10))
        assertEquals(listOf("line 4", "line 5"), stats.recentErrors(2))
    }

    @Test
    fun theWriterThreadFeedsTheStatsNotTheCaller() {
        val sink = StallingSink(trigger = "event=stall")
        val engine = LogEngine(testSettings(), "stat", sink, "event=session_start")
        try {
            engine.log(LogLevel.INFO, "event=stall")
            assertTrue(sink.stalled.await(5, TimeUnit.SECONDS))
            engine.log(LogLevel.INFO, "event=ocr_stages recognizeMs=301.2")
            engine.log(LogLevel.ERROR, "event=error stage=probe type=X at=none cause=none")
            assertTrue(engine.snapshot().series.isEmpty(), "the caller fed the stats")

            sink.gate.countDown()
            assertTrue(engine.flush(5_000))
        } finally {
            sink.gate.countDown()
            engine.close(5_000)
        }

        val snapshot = engine.snapshot()
        assertEquals(301.2, snapshot.series.single { it.name == "ocr_stages.recognizeMs" }.p50)
        assertEquals(1L, snapshot.eventCounts["error"])
        assertEquals("stat", snapshot.session)
        assertEquals(LogLevel.INFO, snapshot.level)
        val error = engine.recentErrors(5).single()
        assertTrue(error.contains(" ERROR thread=") && error.endsWith("event=error stage=probe type=X at=none cause=none"), error)
    }
}
