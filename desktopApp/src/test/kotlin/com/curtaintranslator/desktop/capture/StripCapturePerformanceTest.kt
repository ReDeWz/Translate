package com.curtaintranslator.desktop.capture

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.awt.Rectangle
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StripCapturePerformanceTest {
    @Test fun stripBatchCompletesWhileTrackingAndRecordingFullCapturesAreBlocked() = runBlocking {
        val source = ScriptedScreen.probe().frame
        val trackingCalls = AtomicInteger()
        val entered = CountDownLatch(2)
        val release = CountDownLatch(1)
        fun blockFullCapture() {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS))
        }
        val tracking = DesktopScreenCapture(
            fullCapture = { if (trackingCalls.incrementAndGet() > 1) blockFullCapture(); source.image },
            stripCapture = { frame, columns -> columns.map { it.rows(frame.image) } },
        )
        val recorder = DesktopScreenCapture(
            fullCapture = { blockFullCapture(); source.image },
            stripCapture = { _, _ -> error("Recording does not read strips") },
        )
        val basis = tracking.captureMonitor(source.monitor)
        val columns = StripColumn.plan(basis, listOf(Rectangle(5, 200, 20, 10)))
        val full = async(Dispatchers.IO) { tracking.captureMonitor(source.monitor) }
        val recording = async(Dispatchers.IO) { recorder.captureMonitor(source.monitor) }
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS), "Both full captures should be in flight")
            val rows = withTimeout(3_000) { checkNotNull(basis.readStrips)(basis, columns) }
            assertTrue(rows.single().hashes.contentEquals(columns.single().rows(source.image).hashes))
            assertTrue(!full.isCompleted && !recording.isCompleted)
        } finally {
            release.countDown()
        }
        Unit
    }

    @Test fun changingStripWithTwoMillisecondReadReportsAchievedCadence() = runTest {
        val starts = mutableListOf<Long>()
        val basis = ScriptedScreen.probe()
        basis.frame.readStrips = { _, columns ->
            starts += currentTime
            delay(2)
            val image = ScriptedScreen.probe(scroll = if (starts.size % 2 == 0) 27 else 0).frame.image
            columns.map { it.rows(image) }
        }
        val watcher = StripWatcher(backgroundScope) { currentTime * 1_000_000L }
        watcher.watch(basis, listOf(Rectangle(5, 200, 20, 10)))
        advanceTimeBy(1_200)
        runCurrent()
        val gaps = starts.zipWithNext { a, b -> b - a }
        assertTrue(gaps.size > 100 && gaps.all { it in 8L..15L }, "Achieved cadence: ${gaps.distinct()}")
        val metrics = watcher.metrics()
        assertTrue("stripCaptureMs=2.0 " in metrics, metrics)
        assertTrue("fastProbeCadenceMs=10.0" in metrics, metrics)
    }

    @Test fun physicalStripKeepsMonitorOriginAndHashesOnlyTheRequestedPixels() {
        val source = ScriptedScreen.probe().frame
        val frame = source.copy(monitor = source.monitor.copy(logicalBounds = Rectangle(-80, -20, 64, 400),
            scaleX = 1.25, scaleY = 1.25), captureToLogicalX = 0.8f, captureToLogicalY = 0.8f)
        val column = StripColumn.plan(frame, listOf(Rectangle(49, 200, 20, 10))).single()
        val rect = column.physicalBounds(frame)
        assertEquals(Rectangle(-80 + column.x, -20, column.width, frame.image.height), rect)

        val stride = column.width + 3
        val pixels = IntArray(stride * rect.height) { index ->
            val x = index % stride
            if (x >= column.width) -1 else source.image.getRGB(column.x + x, index / stride)
        }
        assertTrue(column.rows(source.image).hashes.contentEquals(column.rows(pixels, stride, rect.height).hashes))
    }
}
