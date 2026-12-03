package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.win32.StripGrabber
import com.sun.jna.Platform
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StripCapturePerformanceTest {
    @Test fun liveDesktopComparesLegacyRgbAndHashesAndMeasuresBothBitBltModes() {
        // Run only on a static, unlocked Windows desktop; layered windows may differ in SRCCOPY.
        if (System.getenv("CURTAIN_BENCH_STRIPS") != "1" || !Platform.isWindows()) return
        val monitor = MonitorEnumerator.listMonitors().first { it.isPrimary }
        val frame = DesktopScreenCapture().captureMonitor(monitor)
        val columns = StripColumn.plan(frame, listOf(1, 2, 3).map {
            Rectangle(frame.image.width * it / 4, frame.image.height / 2, 1, 1)
        })
        assertEquals(3, columns.size)
        fun snapshot(capture: ((IntArray) -> Unit) -> List<StripRows>): Pair<List<StripRows>, List<IntArray>> {
            val pixels = mutableListOf<IntArray>()
            return capture { pixels.add(it) } to pixels
        }
        val legacy = snapshot { StripGrabber.readLegacy(frame, columns, it) }
        val on = snapshot { StripGrabber.read(frame, columns, captureBlt = true, copyRgb = it) }
        val off = snapshot { StripGrabber.read(frame, columns, captureBlt = false, copyRgb = it) }
        val after = snapshot { StripGrabber.readLegacy(frame, columns, it) }

        fun samples(iterations: Int) = List(iterations) {
            val captures = LongArray(3)
            for (j in captures.indices) {
                val mode = (j + it) % captures.size
                val before = System.nanoTime()
                if (mode == 0) StripGrabber.readLegacy(frame, columns)
                else StripGrabber.read(frame, columns, captureBlt = mode == 1)
                captures[mode] = System.nanoTime() - before
            }
            captures
        }
        samples(30)
        val durations = samples(100)
        val modes = listOf("legacy", "captureBlt=true", "captureBlt=false")
        for ((i, mode) in modes.withIndex()) {
            val sorted = durations.map { it[i] }.sorted()
            println("Strip batch ${frame.image.width}x${frame.image.height} $mode " +
                "p50Ms=${sorted[49] / 1e6} p90Ms=${sorted[89] / 1e6}")
        }
        for (i in columns.indices) {
            assertContentEquals(legacy.second[i], after.second[i], "Desktop changed; rerun on a static screen")
            for ((captureBlt, now) in listOf(true to on, false to off)) {
                assertContentEquals(legacy.second[i], now.second[i], "RGB at strip $i, CAPTUREBLT=$captureBlt")
                assertContentEquals(legacy.first[i].hashes, now.first[i].hashes, "Row hashes at strip $i, CAPTUREBLT=$captureBlt")
            }
        }
    }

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
        // Simulate a later lane in a top-down DIB, including unrelated neighbour pixels.
        val dib = java.nio.IntBuffer.allocate((stride + 4) * rect.height)
        for (y in 0 until rect.height) for (x in 0 until column.width) {
            dib.put(y * (stride + 4) + 4 + x, pixels[y * stride + x] xor (0x7f shl 24))
        }
        assertContentEquals(
            column.rows(pixels, stride, rect.height).hashes,
            column.rows(dib, stride + 4, rect.height, left = 4, start = 1, end = 2).hashes,
        )
    }
}
