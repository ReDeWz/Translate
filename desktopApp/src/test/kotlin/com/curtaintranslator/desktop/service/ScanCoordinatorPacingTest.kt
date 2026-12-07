package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.random.Random
import kotlin.test.*

/** Replays exposure traces through the real coordinator with a virtual clock and a fixed OCR duration. */
@OptIn(ExperimentalCoroutinesApi::class)
class ScanCoordinatorPacingTest {
    private sealed interface Step { val atMs: Long }
    private data class Change(override val atMs: Long) : Step
    private data class Quiet(override val atMs: Long) : Step

    private data class Run(val atMs: Long, val frameMs: Long, val endMs: Long)
    private class Metrics(val runs: List<Run>) {
        // Time a change waited although it arrived while the OCR worker was already idle.
        val idleWaits = runs.zipWithNext { previous, run -> run.atMs - maxOf(run.frameMs, previous.endMs) }.filter { it > 0 }
        val gaps = runs.zipWithNext { previous, run -> run.atMs - previous.endMs }
        val busyShare = runs.sumOf { it.endMs - it.atMs }.toDouble() / (runs.last().endMs - runs.first().atMs).coerceAtLeast(1)
        override fun toString() = "ocrRuns=${runs.size} idleWaits=${idleWaits.size} idleWaitMs=${idleWaits.sum()} " +
            "maxIdleWaitMs=${idleWaits.maxOrNull() ?: 0} busy=${"%.2f".format(busyShare)}"
    }

    private fun TestScope.replay(ocrMs: Long, steps: List<Step>): Metrics {
        val runs = mutableListOf<Run>()
        val reader = ScanCoordinator(backgroundScope, TranslationRoute("es","en",TranslationEngineType.FAST_WEB),
            TranslationQueue(backgroundScope), provider { error("local only") },
            recognize = {
                val start = currentTime
                delay(ocrMs)
                runs += Run(start, it.timeNs / 1_000_000, currentTime)
                Recognition(emptyList(), 1, ocrMs)
            },
            prepare = { _, _, _ -> emptyList() },
            view = { ReadingView(490f,500f,CurtainDirection.ABOVE_TRANSLATED,80f) }, show = {},
            nowNs = { testScheduler.currentTime * 1_000_000 })
        val base = currentTime
        var frame = ScriptedScreen.probe().frame
        reader.offer(Probe(frame, base * 1_000_000)); runCurrent()
        for ((i, step) in steps.withIndex()) {
            advanceTimeBy(base + step.atMs - currentTime); runCurrent()
            if (step is Change) frame = ScriptedScreen.probe().frame.also { it.image.setRGB(35, 300 + i % 150, 0x10203 * (i + 1)) }
            reader.offer(Probe(frame, currentTime * 1_000_000)); runCurrent()
        }
        advanceTimeBy(5_000); runCurrent()
        return Metrics(runs.map { it.copy(atMs = it.atMs - base, frameMs = it.frameMs - base, endMs = it.endMs - base) })
    }

    /** One step per 45 ms exposure (the cadence without sampled strips); [changing] picks the changed ones. */
    private fun trace(untilMs: Long, changing: (Long) -> Boolean) =
        (45L..untilMs step 45).map { if (changing(it)) Change(it) else Quiet(it) }

    private val transitions = trace(10_000) { t -> t % 1_000 in 1..225 } // a 5-frame UI transition each second
    private val typing = trace(3_000) { t -> t % 180 < 45 }
    private val video = trace(5_000) { true }
    private val edits = run {
        val random = Random(20261207)
        var t = 0L
        val at = List(20) { t += random.nextLong(200, 1_500); t / 45 * 45 }.toSet()
        trace(t + 450) { it in at }
    }

    @Test fun changeAfterASettledPageStartsAsSoonAsOcrIsIdle() = runTest {
        // First read 0-100 ms; the edit at 45 ms reads 100-200 ms. Quiet probes follow, so the edit at
        // 315 ms starts at once instead of waiting until 100 + 350 ms.
        val m = replay(100, trace(1_000) { it == 45L || it == 315L })
        assertEquals(listOf(0L to 0L, 100L to 45L, 315L to 315L), m.runs.map { it.atMs to it.frameMs })
    }

    @Test fun pacedChangeStartsOnceThePageSettles() = runTest {
        // First read 0-100 ms; the edit at 135 ms reads 135-235 ms; the edit at 180 ms continues the stream.
        // Probes from 225 ms find no further change; at 315 ms the page has been still for 135 ms: read it
        // then, not at 135 + 350 ms.
        val m = replay(100, trace(1_000) { it == 135L || it == 180L })
        assertEquals(listOf(0L to 0L, 135L to 135L, 315L to 180L), m.runs.map { it.atMs to it.frameMs })
    }

    @Test fun pageThatKeepsChangingIsPacedAndNeverReadBackToBack() = runTest {
        for (ocrMs in listOf(0L, 150L, 425L)) {
            val runs = replay(ocrMs, video).runs.drop(2) // After the first (immediate) and first paced reads.
            assertTrue(runs.zipWithNext { a, b -> b.atMs - a.atMs }.all { it >= 350 }, "ocrMs=$ocrMs starts=${runs.map { it.atMs }}")
            assertTrue(runs.zipWithNext { a, b -> b.atMs - a.endMs }.all { it >= ocrMs / 4 }, "ocrMs=$ocrMs runs=$runs")
        }
    }

    @Test fun recognitionReportsTheTimeATicketWaitedForPacing() = runTest {
        val events = mutableListOf<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { if ("event=recognition " in record.message) events += record.message }
            override fun flush() {}
            override fun close() {}
        }
        val logger = Logger.getLogger("curtain.reading")
        logger.addHandler(handler)
        try { replay(100, trace(800) { it == 45L || it == 180L }) } finally { logger.removeHandler(handler) }
        // 0-100 ms first read; the edit at 45 ms reads 100-200 ms; the edit at 180 ms keeps the page
        // changing (no settled probe in between), so it waits from 200 ms until the page settles at 315 ms.
        assertEquals(listOf("0", "0", "115"), events.map { it.substringAfter(" paceWaitMs=").substringBefore(' ') })
    }

    @Test fun reportPacingOfTraces() = runTest {
        for (ocrMs in listOf(40L, 150L, 300L, 425L)) {
            for ((name, steps) in listOf("transitions" to transitions, "typing" to typing, "video" to video, "edits" to edits)) {
                val m = replay(ocrMs, steps)
                println("pacing ocrMs=$ocrMs trace=$name $m")
                // Keystrokes and edits follow a settled page: they never wait while the worker is idle.
                if (name == "typing" || name == "edits") assertEquals(emptyList(), m.idleWaits, "$name $m")
                if (name == "video") assertTrue(m.gaps.drop(1).all { it >= ocrMs / 4 }, "back to back: $m")
            }
        }
    }
}
