package com.curtaintranslator.desktop.recording

import com.curtaintranslator.desktop.capture.ReadingScene
import com.curtaintranslator.desktop.capture.ScriptedScreen
import com.curtaintranslator.desktop.overlay.CurtainCanvasComponent
import com.curtaintranslator.desktop.overlay.ReadingPatch
import com.curtaintranslator.desktop.service.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import java.awt.Color
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.test.*

class RecordingRegressionTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun newerProbeSkipsRecordingBeforeLiveUpdateWithoutChangingCanvasOrPaintMetrics() = runTest {
        withOutput { root ->
            val anchor = ScriptedScreen.probe()
            val monitor = anchor.frame.monitor
            val newer = ScriptedScreen.probe(scroll = 25)
            val state = DesktopCurtainState(isActive = true, excludeFromCaptureVerified = true, monitors = listOf(monitor))
            val route = state.route()
            val patch = ReadingPatch(solidImage(20, 10, Color.GREEN), Rectangle(5, 90, 20, 10), emptyList())
            val scan = ScanPaint(1, anchor.timeNs)
            val motion = MotionPaint(anchor.timeNs)
            val installed = DisplayUpdate(ReadingScene(anchor, listOf(patch), route.context),
                mapOf(patch to PaintTrace(scan, motion)))
            var liveUpdates = 0
            val reader = ScanCoordinator(backgroundScope, route, TranslationQueue(backgroundScope),
                provider { error("No provider required") },
                recognize = { Recognition(emptyList(), 0, 0) },
                prepare = { _, _, _ -> emptyList() },
                view = { state.readingView() }, show = { liveUpdates++ })
            lateinit var canvas: CurtainCanvasComponent
            val damage = mutableListOf<Rectangle>()
            SwingUtilities.invokeAndWait {
                canvas = object : CurtainCanvasComponent(500f) {
                    override fun repaint(r: Rectangle) { damage.add(Rectangle(r)) }
                }.apply {
                    setSize(80, 500)
                    setPatches(installed.scene.patches, listOf(0), 1f, 1f)
                }
                damage.clear()
            }
            val compositor = OverlayCompositor(monitor.logicalBounds, 80, 500)
            val encoded = mutableListOf<Int>()
            var renders = 0
            var flushes = 0
            val firstRowFlushed = CountDownLatch(1)
            val recording = start(root, capture = { solidImage(80, 500, Color.BLUE) },
                compose = { image ->
                    compositor.composeOnEdt(image, eligible = { true },
                        fresh = { isReadingPaintFresh(installed, state, true, reader::matchesLatest) }) {
                        renders++
                        listOfNotNull(renderLayer(monitor.logicalBounds, canvas::renderTo))
                    }
                },
                encoder = { image, file ->
                    encoded += image.getRGB(8, 94)
                    encodeRecordingJpeg(image, file)
                },
                flushCsv = { channel ->
                    channel.force(false)
                    if (++flushes == 2) firstRowFlushed.countDown()
                })
            recording.use {
                reader.offer(anchor)
                it.sample()
                assertTrue(firstRowFlushed.await(5, TimeUnit.SECONDS))
                // offer() publishes immediately; the scan actor has not installed a replacement.
                reader.offer(newer)
                it.sample()
            }
            assertEquals(0, liveUpdates)
            assertEquals(1, renders)
            assertEquals(listOf(Color.GREEN.rgb), encoded)
            assertFalse(scan.painted)
            assertFalse(motion.painted)
            SwingUtilities.invokeAndWait {
                assertTrue(damage.isEmpty())
                val layer = assertNotNull(compositor.renderLayer(monitor.logicalBounds, canvas::renderTo))
                assertEquals(Color.GREEN.rgb, layer.image.getRGB(8, 94))
            }
            val result = assertNotNull(recording.result)
            assertEquals(1, result.skippedStale)
            assertEquals(",,,,0,1", Files.readAllLines(result.folder.resolve("frames.csv")).last())
            assertTrue(Files.readString(result.folder.resolve("session.json")).contains("\"skippedStale\": 1"))
        }
    }

    @Test
    fun blockedDiskProbeDoesNotBlockEdtAndDeactivationRejectsLateStartup() = withOutput { root ->
        val diskEntered = CountDownLatch(1)
        val releaseDisk = CountDownLatch(1)
        val edtCallback = CountDownLatch(1)
        val captures = AtomicInteger()
        val logs = AtomicInteger()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val monitor = ScriptedScreen.probe().frame.monitor
        var state = DesktopCurtainState(isActive = true, excludeFromCaptureVerified = true, monitors = listOf(monitor))
        var job: Job? = null
        var published: RecordingSession? = null
        try {
            SwingUtilities.invokeLater {
                job = prepareRecordingAsync(worker, prepare = {
                    start(root, freeBytes = {
                        diskEntered.countDown()
                        check(releaseDisk.await(10, TimeUnit.SECONDS))
                        Long.MAX_VALUE
                    }, capture = {
                        captures.incrementAndGet()
                        solidImage(8, 8, Color.BLUE)
                    }, logEvent = { logs.incrementAndGet() })
                }) { prepared ->
                    state.activatePreparedRecording(monitor, prepared) { published = it.getOrThrow() }
                }
            }
            assertTrue(diskEntered.await(5, TimeUnit.SECONDS))
            SwingUtilities.invokeLater {
                state = state.copy(isActive = false)
                edtCallback.countDown()
            }
            assertTrue(edtCallback.await(5, TimeUnit.SECONDS))
        } finally {
            releaseDisk.countDown()
            try {
                SwingUtilities.invokeAndWait { }
                job?.let { runBlocking { withTimeout(5_000) { it.join() } } }
            } finally {
                worker.cancel()
                published?.close()
            }
        }
        assertNull(published)
        assertEquals(0, captures.get())
        assertEquals(0, logs.get())
        assertTrue(root.toFile().list()!!.isEmpty())
    }

    @Test
    fun csvFlushFailureRollsBackJpegAndDoesNotCountFrame() = withOutput { root ->
        var flushes = 0
        var jpegExisted = false
        val folder = root.resolve("20261130-123456")
        val recording = start(root, flushCsv = {
            if (++flushes == 2) {
                jpegExisted = Files.exists(folder.resolve("frame-000001.jpg"))
                throw IOException("Injected CSV flush failure")
            }
            it.force(false)
        })
        recording.use { it.sample() }
        val result = assertNotNull(recording.result)
        assertTrue(jpegExisted)
        assertEquals(0, result.framesWritten)
        assertEquals(2, flushes)
        assertFalse(Files.exists(folder.resolve("frame-000001.jpg")))
        assertEquals(1, Files.readAllLines(folder.resolve("frames.csv")).size)
        assertTrue(Files.readString(folder.resolve("session.json")).contains("\"status\": \"write_failed\""))
    }

    @Test
    fun partialJsonWriteIsNeverPublishedAndRetryRecordsWriteFailure() = withOutput { root ->
        val folder = root.resolve("20261130-123456")
        val finalJson = folder.resolve("session.json")
        var exposedPartial = false
        var attempts = 0
        val recording = start(root, writeSummary = { path, json ->
            if (++attempts == 1) {
                Files.writeString(path, json.take(12))
                exposedPartial = Files.exists(finalJson)
                throw IOException("Injected partial JSON write")
            }
            Files.writeString(path, json)
        })
        recording.use { it.sample() }
        val result = assertNotNull(recording.result)
        assertFalse(exposedPartial)
        assertTrue(result.failed)
        assertEquals(2, attempts)
        val json = Files.readString(finalJson)
        assertTrue(json.contains("\"status\": \"write_failed\""))
        assertTrue(json.trimEnd().endsWith("}"))
        assertEquals(setOf("frame-000001.jpg", "frames.csv", "session.json"), folder.toFile().list()!!.toSet())
    }

    @Test
    fun captureFailurePreservesAcceptedFramesAndReportsCause() = withOutput { root ->
        val encoding = CountDownLatch(1)
        val releaseEncoder = CountDownLatch(1)
        var captures = 0
        val recording = start(root, capture = {
            if (++captures == 3) throw IOException("Injected capture failure")
            solidImage(8, 8, Color.BLUE)
        }, encoder = { image, file ->
            encoding.countDown()
            check(releaseEncoder.await(10, TimeUnit.SECONDS))
            encodeRecordingJpeg(image, file)
        })
        try {
            recording.sample()
            assertTrue(encoding.await(5, TimeUnit.SECONDS))
            recording.sample()
            recording.sample()
            assertFalse(recording.isRecording)
        } finally {
            releaseEncoder.countDown()
            recording.close()
        }
        val result = assertNotNull(recording.result)
        assertTrue(result.failed)
        assertEquals(2, result.framesWritten)
        assertEquals(3, Files.readAllLines(result.folder.resolve("frames.csv")).size)
        assertTrue(Files.readString(result.folder.resolve("session.json")).contains("\"status\": \"capture_failed\""))
    }

    private fun start(
        root: Path,
        freeBytes: (Path) -> Long = { Long.MAX_VALUE },
        capture: () -> BufferedImage = { solidImage(8, 8, Color.BLUE) },
        compose: (BufferedImage) -> RecordingComposition = { RecordingComposition.Ready(it) },
        encoder: (BufferedImage, Path) -> Unit = ::encodeRecordingJpeg,
        flushCsv: (FileChannel) -> Unit = { it.force(false) },
        writeSummary: (Path, String) -> Unit = { path, json -> Files.writeString(path, json) },
        logEvent: (String) -> Unit = {},
    ) = RecordingSession(
        root = root,
        metadata = RecordingMetadata("display", Rectangle(0, 0, 80, 500), 1.0, 1.0, "es", "en", "FAST_WEB", "ABOVE_TRANSLATED"),
        capture = capture,
        compose = compose,
        startTime = Instant.parse("2026-11-30T12:34:56Z"),
        zone = ZoneOffset.UTC,
        freeBytes = freeBytes,
        encode = encoder,
        logEvent = logEvent,
        flushCsv = flushCsv,
        writeSummary = writeSummary,
    )

    private fun withOutput(test: (Path) -> Unit) {
        val root = Files.createTempDirectory("curtain-recording-regression")
        try {
            test(root)
        } finally {
            check(root.toFile().deleteRecursively())
        }
    }

    private fun solidImage(width: Int, height: Int, color: Color) =
        BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
            val g = createGraphics()
            try {
                g.color = color
                g.fillRect(0, 0, width, height)
            } finally {
                g.dispose()
            }
        }
}
