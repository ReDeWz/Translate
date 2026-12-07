package com.curtaintranslator.desktop.recording

import com.curtaintranslator.desktop.overlay.CurtainCanvasComponent
import com.curtaintranslator.desktop.overlay.ReadingPatch
import com.curtaintranslator.desktop.service.desktopHotkeyHandler
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.LineThickness
import java.awt.AlphaComposite
import java.awt.Color
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RecordingTest {
    @Test
    fun compositesTheLiveCanvasWithClippingAndTranslatedPositionAtBothScales() {
        SwingUtilities.invokeAndWait {
            for (scale in listOf(1.0, 1.25)) {
                val monitor = Rectangle(-200, 80, 80, 80)
                val size = (80 * scale).toInt()
                val base = solidImage(size, size, Color.BLUE)
                val canvas = CurtainCanvasComponent(80f).apply {
                    setSize(80, 80)
                    updateCurtain(40f, CurtainDirection.ABOVE_TRANSLATED, 20f, false, Color.RED.rgb, LineThickness.MEDIUM)
                    val pixels = solidImage((16 * scale).toInt(), (32 * scale).toInt(), Color.GREEN)
                    val box = Rectangle((8 * scale).toInt(), (8 * scale).toInt(), pixels.width, pixels.height)
                    val offset = (8 * scale).toInt()
                    setPatches(listOf(ReadingPatch(pixels, box, emptyList())), listOf(offset),
                        (1 / scale).toFloat(), (1 / scale).toFloat())
                }
                val geometry = OverlayCompositor(monitor, size, size)
                val canvasLayer = assertNotNull(geometry.renderLayer(monitor, canvas::renderTo))
                val handleLayer = assertNotNull(geometry.renderLayer(Rectangle(-159, 117, 10, 8)) {
                    // This window clears its own surface, not the canvas below it.
                    it.composite = AlphaComposite.Clear
                    it.fillRect(0, 0, 10, 8)
                    it.composite = AlphaComposite.SrcOver
                    it.color = Color.YELLOW
                    it.fillRect(1, 1, 5, 5)
                })
                val composed = geometry.compose(base, listOf(canvasLayer, handleLayer))
                fun pixel(x: Int, y: Int) = composed.getRGB((x * scale).toInt(), (y * scale).toInt())
                assertEquals(Color.BLUE.rgb, pixel(12, 12))
                assertEquals(Color.GREEN.rgb, pixel(12, 25))
                assertEquals(Color.BLUE.rgb, pixel(12, 47)) // Patch crosses the divider but is clipped.
                assertEquals(Color.RED.rgb, pixel(12, 40))
                assertEquals(Color.YELLOW.rgb, pixel(43, 39))
                assertEquals(Color.RED.rgb, pixel(48, 40)) // Transparent part of the second layer.
            }
        }
    }

    @Test
    fun slowEncoderDropsNewestWithoutBlockingCaptureAndFlushesOnDeactivation() = withOutput { root ->
        val encoderEntered = CountDownLatch(1)
        val releaseEncoder = CountDownLatch(1)
        val producer = Executors.newSingleThreadExecutor()
        val now = AtomicLong()
        val recording = start(root, capacity = 1, clock = now::get, encoder = { image, file ->
            encoderEntered.countDown()
            check(releaseEncoder.await(10, TimeUnit.SECONDS))
            check(ImageIO.write(image, "jpeg", file.toFile()))
        })
        try {
            recording.sample()
            assertTrue(encoderEntered.await(5, TimeUnit.SECONDS))
            producer.submit(Runnable {
                now.set(200_000_000L)
                recording.sample() // One slot available.
                now.set(400_000_000L)
                recording.sample() // Encoder is still blocked; this frame must be dropped.
                recording.stop() // The nonblocking signal used when the curtain is deactivated.
            }).get(5, TimeUnit.SECONDS)
            assertFalse(recording.isRecording)
            assertEquals(null, recording.result)
        } finally {
            releaseEncoder.countDown()
            producer.shutdownNow()
            recording.close()
        }
        val result = assertNotNull(recording.result)
        assertFalse(result.failed)
        assertEquals(2, result.framesWritten)
        assertEquals(1, result.framesDropped)
        val csv = Files.readAllLines(result.folder.resolve("frames.csv"))
        assertEquals("index,epochMs,captureMs,composeMs,dropped,skippedStale", csv.first())
        assertEquals(listOf("1", "2"), csv.drop(1).map { it.substringBefore(',') })
        assertEquals("2,200,0,0,1,0", csv.last())
        val json = Files.readString(result.folder.resolve("session.json"))
        assertTrue(json.contains("\"framesDropped\": 1"))
        assertTrue(json.contains("\"framesWritten\": 2"))
        assertTrue(json.contains("\"status\": \"stopped_by_user\""))
        // The metadata and files are ready for consumers after close() returns.
        Files.move(result.folder.resolve("frames.csv"), result.folder.resolve("closed.csv"))
    }

    @Test
    fun autoStopUsesElapsedTimeAndDoesNotCaptureAtTheDeadline() = withOutput { root ->
        var now = 0L
        var captured = 0
        start(root, clock = { now }, maxSeconds = 2, capture = { captured++; solidImage(8, 8, Color.BLUE) }).use {
            now = 1_999_000_000L
            it.sample()
            assertTrue(it.isRecording)
            now = 2_000_000_000L
            it.sample()
            assertFalse(it.isRecording)
            assertEquals(1, captured)
        }
        val folder = root.resolve("20261130-123456")
        assertEquals("1,1999,0,0,0,0", Files.readAllLines(folder.resolve("frames.csv")).last())
        assertTrue(Files.readString(folder.resolve("session.json")).contains("\"status\": \"auto_stopped\""))
    }

    @Test
    fun writesTimestampedFolderWithNumberedJpegsAndSessionMetadata() = withOutput { root ->
        val recording = start(root)
        recording.use { it.sample(); it.sample() }
        val folder = root.resolve("20261130-123456")
        assertEquals(folder, assertNotNull(recording.result).folder)
        assertEquals(
            setOf("frame-000001.jpg", "frame-000002.jpg", "frames.csv", "session.json"),
            folder.toFile().list()!!.toSet(),
        )
        assertEquals(8, ImageIO.read(folder.resolve("frame-000001.jpg").toFile()).width)
        val json = Files.readString(folder.resolve("session.json"))
        listOf(
            "\"startTime\": \"2026-11-30T12:34:56Z\"", "\"id\": \"display\\\"1\"",
            "\"x\": -40", "\"width\": 80", "\"scaleX\": 1.25", "\"sourceLanguage\": \"es\"",
            "\"targetLanguage\": \"en\"", "\"engine\": \"FAST_WEB\"", "\"direction\": \"ABOVE_TRANSLATED\"",
            "\"fps\": 5", "\"maxSeconds\": 90", "\"status\": \"completed\"",
        ).forEach { assertTrue(json.contains(it), it) }
    }

    @Test
    fun refusesLowDiskBeforeMakingTheRecordingFolder() = withOutput { root ->
        val target = root.resolve("missing").resolve("recordings")
        assertFailsWith<RecordingSpaceException> {
            start(target, freeBytes = {
                assertEquals(root, it)
                999_999_999L
            })
        }
        assertFalse(Files.exists(target))
    }

    @Test
    fun dispatchesRecordingShortcutWithoutChangingExistingHotkeys() {
        val expected = mapOf(
            "TOGGLE_CURTAIN" to (1 to 0x54),
            "INVERT_DIRECTION" to (2 to 0x49),
            "TOGGLE_MINIMAL_LINE" to (3 to 0x4C),
            "FORCE_RESCAN" to (4 to 0x52),
            "CENTER_CURTAIN" to (5 to 0x43),
            "CAPTURE_MODE" to (6 to 0x50),
            "RECORD_VIEW" to (7 to 0x47),
            "DEBUG_PANEL" to (8 to 0x44),
        )
        assertEquals(expected, GlobalHotkeyAction.entries.associate { it.name to (it.id to it.vkCode) })
        assertEquals("Alt+Shift+G", GlobalHotkeyAction.RECORD_VIEW.shortcutLabel)
        assertEquals("Alt+Shift+D", GlobalHotkeyAction.DEBUG_PANEL.shortcutLabel)
        assertEquals(null, GlobalHotkeyAction.fromId(9))
        val actions = mutableListOf<String>()
        val dispatch = desktopHotkeyHandler(
            toggleRecording = { actions.add("record") },
            toggleSnip = { actions.add("snip") },
            toggleCurtain = { actions.add("curtain") },
            isActive = { true },
            invert = { actions.add("invert") },
            toggleMinimal = { actions.add("minimal") },
            rescan = { actions.add("rescan") },
            center = { actions.add("center") },
            toggleDebugPanel = { actions.add("debug") },
        )
        for (id in 1..8) dispatch(assertNotNull(GlobalHotkeyAction.fromId(id)))
        assertEquals(listOf("curtain", "invert", "minimal", "rescan", "center", "snip", "record", "debug"), actions)
    }

    private fun start(
        root: Path,
        capacity: Int = 8,
        clock: () -> Long = { 0L },
        maxSeconds: Int = 90,
        freeBytes: (Path) -> Long = { Long.MAX_VALUE },
        capture: () -> BufferedImage = { solidImage(8, 8, Color.BLUE) },
        encoder: (BufferedImage, Path) -> Unit = ::encodeRecordingJpeg,
    ) = RecordingSession(
        root = root,
        metadata = RecordingMetadata("display\"1", Rectangle(-40, 0, 80, 60), 1.25, 1.25, "es", "en", "FAST_WEB", "ABOVE_TRANSLATED"),
        capture = capture,
        compose = { RecordingComposition.Ready(it) },
        queueCapacity = capacity,
        maxSeconds = maxSeconds,
        monotonicNanos = clock,
        startTime = Instant.parse("2026-11-30T12:34:56Z"),
        zone = ZoneOffset.UTC,
        freeBytes = freeBytes,
        encode = encoder,
        logEvent = {},
    )

    private fun withOutput(test: (Path) -> Unit) {
        val root = Files.createTempDirectory("curtain-recording-test")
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
