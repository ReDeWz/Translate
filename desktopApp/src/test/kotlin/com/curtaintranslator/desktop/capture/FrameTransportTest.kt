package com.curtaintranslator.desktop.capture

import kotlinx.coroutines.runBlocking
import com.curtaintranslator.desktop.util.SimpleJson
import com.sun.jna.Platform
import java.awt.Color
import java.awt.Font
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.random.Random
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.UUID
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class FrameTransportTest {
    /** Sends [input] to a fresh real helper, closes its stdin and returns its replies and exit code. */
    private fun nativeSession(input: ByteArray): Pair<List<Map<String, Any?>>, Int> {
        assumeTrue("Windows OCR helper runs on Windows only", Platform.isWindows())
        val exe = WindowsOcrEngine().use { assertNotNull(it.resolveHelperExecutable()) }
        val proc = ProcessBuilder(exe.absolutePath).start()
        try {
            proc.outputStream.use { it.write(input) }
            assertTrue(proc.waitFor(5, TimeUnit.SECONDS))
            val replies = proc.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.map(SimpleJson::parseObject).toList()
            }
            assertEquals(4, (replies[0]["protocol"] as Number).toInt())
            return replies.drop(1) to proc.exitValue()
        } finally { proc.destroyForcibly() }
    }

    @Test
    fun nativeHelperRejectsBadFrame4HeadersWithStableCodesAndKeepsRunning() {
        val name = "Local\\CurtainOcr-${UUID.randomUUID()}"
        val (replies, exit) = nativeSession(("FRAME4:48:3:4:12:1.5:$name:0\n" + // Valid, but mapping does not exist.
            "FRAME4:48:3:4:16:1.5:$name:0\n" + // Malformed even without any pixels.
            "FRAME4:48:3:4:12:3.0:$name:0\n" + // Unsupported scale.
            "LANG:\n").toByteArray(Charsets.UTF_8))
        assertEquals(1, (replies[0]["mapUnavailable"] as Number).toInt())
        assertEquals("MAP_UNAVAILABLE", replies[0]["code"])
        assertEquals(2, (replies[0]["winError"] as Number).toInt()) // ERROR_FILE_NOT_FOUND
        assertEquals("0x80070002", replies[0]["hresult"])
        for (reply in replies.subList(1, 3)) {
            assertEquals(false, reply["ok"])
            assertEquals("BAD_HEADER", reply["code"])
            assertEquals("InvalidDataException", reply["errorType"])
            assertTrue(Regex("0x[0-9A-F]{8}").matches(reply["hresult"] as String), "$reply")
        }
        assertEquals(true, replies[3]["ok"]) // Still reading commands.
        assertEquals(4, replies.size)
        assertEquals(0, exit)
    }

    @Test
    fun nativeHelperSkipsTheDeclaredPipePayloadOfABadHeaderAndKeepsRunning() {
        // The payloads are all newlines: had they been read as commands, the replies would be out of step.
        val (replies, exit) = nativeSession("FRAME:48:3:4:16:BGRA8\n".toByteArray(Charsets.UTF_8) +
            ByteArray(48) { 10 } + "FRAME:48:3:4:12:RGBA8\n".toByteArray(Charsets.UTF_8) + ByteArray(48) { 10 } +
            "LANG:\n".toByteArray(Charsets.UTF_8))
        assertEquals(listOf<Any?>("BAD_HEADER", "BAD_HEADER"), replies.take(2).map { it["code"] })
        assertEquals(true, replies[2]["ok"])
        assertEquals(3, replies.size)
        assertEquals(0, exit)
    }

    @Test
    fun nativeHelperEndsOnlyWhenAPipeHeaderCannotBeResynchronised() {
        val (replies, exit) = nativeSession("FRAME:4x8:3:4:12:BGRA8\nLANG:\n".toByteArray(Charsets.UTF_8))
        assertEquals("BAD_HEADER_FATAL", replies.single()["code"])
        assertTrue(exit != 0)
    }

    @Test
    fun mappedAndPipeTransportsReadTheSameWordsAndBoxesAcrossReusedBitmaps() = runBlocking {
        assumeTrue("Windows OCR helper runs on Windows only", Platform.isWindows())
        fun page(width: Int, height: Int, text: String) = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
            val g = createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g.color = Color(246, 247, 250)
                g.fillRect(0, 0, width, height)
                g.color = Color(24, 30, 44)
                g.font = Font("Segoe UI", Font.PLAIN, 22)
                g.drawString(text, 18, 46)
                g.font = Font("Segoe UI", Font.PLAIN, 13)
                g.drawString("Small caption under the $text line", 18, 84)
            } finally { g.dispose() }
        }
        WindowsOcrEngine().use { engine ->
            // Same size twice with other words: a reused bitmap must never show the previous frame.
            val frames = listOf(page(900, 120, "Morning reading"), page(640, 110, "Quiet harbour"),
                page(900, 120, "Evening letters"))
            val expected = listOf("Morning", "harbour", "Evening")
            for (scale in listOf(1.0, 1.5, 2.0)) for ((index, image) in frames.withIndex()) {
                val frame = ocrFixtureFrame(image)
                val (mapped, mappedTiming) = engine.recognizeFrameMeasured(frame, "en", fixedScale = scale)
                val (piped, pipedTiming) = engine.recognizeFrameMeasured(frame, "en", forcePipe = true, fixedScale = scale)
                assertEquals(4, mappedTiming.transportProtocol)
                assertEquals(3, pipedTiming.transportProtocol)
                val words = mapped.blocks.flatMap { it.lines.flatten() }
                assertEquals(words, piped.blocks.flatMap { it.lines.flatten() }, "mapped vs pipe at ${scale}x")
                val text = words.joinToString(" ") { it.text }
                assertTrue(expected[index] in text, "Missing ${expected[index]} at ${scale}x: $text")
                if (index == 2) assertTrue("Morning" !in text, "Stale pixels at ${scale}x: $text")
            }
        }
    }

    @Test
    fun bulkPackMatchesReferenceBgrForRandomImagesAndSubimages() {
        val rng = Random(1977)
        val buffer = OcrFrameBuffer()
        for (type in listOf(BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_INT_ARGB_PRE,
                BufferedImage.TYPE_3BYTE_BGR)) {
            val parent = BufferedImage(53, 29, type).apply {
                setRGB(0, 0, width, height, IntArray(width * height) { rng.nextInt() }, 0, width)
            }
            for (image in listOf(parent, parent.getSubimage(7, 3, 37, 19))) {
                val target = ByteBuffer.allocate(image.width * image.height * 4)
                buffer.pack(image, target)
                for (y in 0 until image.height) for (x in 0 until image.width) {
                    val rgb = image.getRGB(x, y)
                    for (channel in 0..2) assertEquals((rgb ushr (8 * channel)).toByte(),
                        target.get(4 * (y * image.width + x) + channel))
                }
            }
        }
    }

    @Test
    fun choosesScaleFromPreviousReadingLineLowerQuartileForSameMonitorAndLanguage() {
        val state = OcrScaleHistory()
        assertEquals(2.0, state.choose("a", "en", 1400).scale)
        assertEquals(1.5, state.choose("a", "en", 1401).scale)
        for ((heights, expected) in listOf(
            listOf(14f, 13f) to 2.0, listOf(14f) to 1.5, listOf(19.9f) to 1.5,
            listOf(18f, 22f) to 1.5, listOf(28f, 10f, 20f) to 2.0, listOf(20f, 24f, 30f) to 1.0,
            // A few small lines under large ones no longer upscale the page: they are re-read as regions.
            List(9) { 30f } + 12f to 1.0, List(8) { 30f } + listOf(16f, 15f) to 1.0,
            List(19) { 30f } + 10f to 1.0, List(6) { 13f } + List(4) { 30f } to 2.0,
        )) {
            // Equal character counts: the character-weighted rank is the plain nearest rank.
            state.record(heights.map { OcrLineSample(it, 40) })
            assertEquals(expected, state.choose("a", "en", 900).scale)
        }
        assertEquals(2.0, state.choose("b", "en", 900).scale)
        state.record(listOf(OcrLineSample(22f, 40)))
        assertEquals(2.0, state.choose("b", "es", 900).scale)
    }

    @Test
    fun readingTextWeightedByCharactersChoosesTheScaleAndShortLabelsDoNot() {
        val state = OcrScaleHistory()
        fun lines(count: Int, height: Float, chars: Int) = List(count) { OcrLineSample(height, chars) }
        for ((sample, expected) in listOf(
            // Live page: 13-16 px reading text and 9 px timestamps, counters and buttons.
            lines(30, 15f, 60) + lines(12, 9f, 6) to 1.5,
            lines(30, 22f, 70) + lines(20, 10f, 11) to 1.0,
            // Body text decides by its characters, not by how many short large lines (navigation) there are.
            lines(10, 24f, 14) + lines(4, 13f, 90) to 2.0,
            // A screen of labels only still decides from what it has.
            lines(5, 10f, 5) to 2.0,
            lines(5, 21f, 5) to 1.0,
        )) {
            state.record(sample)
            assertEquals(expected, state.choose("a", "es", 2560).scale, "$sample")
        }
    }

    @Test
    fun logsHelperExceptionTypeWithoutLeakingItsMessage() = runBlocking {
        val log = ReadingLogCapture()
        val fake = FakeOcrProcess { input, output ->
            assertEquals("LANG:en", input.command())
            output.reply("""{"ok":true,"active":"en-US"}""")
            val header = input.command()
            input.readNBytes(header.split(':')[1].toInt())
            output.reply("""{"ok":false,"errorType":"InvalidOperationException","error":"sensitive helper message"}""")
        }
        try {
            WindowsOcrEngine(null, 3000) { fake }.use { engine ->
                assertFailsWith<IOException> {
                    engine.recognizeFrame(ocrFixtureFrame(BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB)), "en")
                }
            }
        } finally {
            log.close()
        }
        assertTrue(log.events.any {
            it == "event=ocr_failure code=RECOGNITION_ERROR stage=frame type=InvalidOperationException hresult=none"
        }, "${log.events}")
        assertTrue(log.events.none { "sensitive helper message" in it })
    }

    @Test
    fun sendsExactTopDownBgraForLargeSmallAndCroppedFramesInOneWorker() = runBlocking {
        val red = 0xffa10203.toInt()
        val blue = 0xff0405b6.toInt()
        val green = 0xff07c809.toInt()
        val yellow = 0xffd2e00c.toInt()
        val parent = BufferedImage(5, 4, BufferedImage.TYPE_INT_RGB)
        parent.setRGB(0, 0, red)
        parent.setRGB(1, 1, red)
        parent.setRGB(2, 1, blue)
        parent.setRGB(1, 2, green)
        parent.setRGB(2, 2, yellow)
        val cropped = parent.getSubimage(1, 1, 2, 2)
        val tiny = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB_PRE).apply {
            setRGB(0, 0, 0x00000000) // Transport ignores source alpha, just like the BMP writer.
        }
        val seen = ConcurrentLinkedQueue<Pair<String, ByteArray>>()
        val fake = FakeOcrProcess { input, output ->
            assertEquals("LANG:en", input.command())
            output.reply("""{"ok":true,"active":"en-US"}""")
            repeat(3) {
                val header = input.command()
                val count = header.split(':')[1].toInt()
                seen.add(header to input.readNBytes(count))
                output.reply(EMPTY_OCR_RESPONSE)
            }
        }
        val log = ReadingLogCapture()
        try {
            WindowsOcrEngine(null, 3000) { fake }.use { engine ->
                for (image in listOf(parent, tiny, cropped)) {
                    assertEquals(7L, engine.recognizeFrame(ocrFixtureFrame(image), "en").ocrLatencyMs)
                }
            }
        } finally {
            log.close()
        }
        val events = log.events
        assertEquals(3, events.count { it.startsWith("event=ocr_stages ") })
        assertEquals(3, events.count {
            it == "event=ocr_scale scale=2.0 reason=2 readingPx=-1.0 regions=0 regionMs=0 regionsComplete=true"
        })
        assertTrue(events.any { "receiveMs=1.25 convertMs=2.5 scaleMs=3.75 recognizeMs=1.0" in it })
        val (largeHeader, largePayload) = seen.remove()
        val (smallHeader, smallPayload) = seen.remove()
        val (cropHeader, cropPayload) = seen.remove()
        assertEquals("FRAME:80:5:4:20:BGRA8", largeHeader)
        assertEquals(80, largePayload.size)
        assertContentEquals(byteArrayOf(3, 2, 0xa1.toByte(), -1), largePayload.copyOf(4))
        assertEquals("FRAME:4:1:1:4:BGRA8", smallHeader)
        assertContentEquals(byteArrayOf(0, 0, 0, -1), smallPayload)
        assertEquals("FRAME:16:2:2:8:BGRA8", cropHeader)
        assertContentEquals(
            byteArrayOf(3, 2, 0xa1.toByte(), -1, 0xb6.toByte(), 5, 4, -1,
                9, 0xc8.toByte(), 7, -1, 0xc, 0xe0.toByte(), 0xd2.toByte(), -1),
            cropPayload,
        )
    }
}

internal fun ocrFixtureFrame(image: BufferedImage, scaleX: Float = 1f, scaleY: Float = 1f): CapturedFrame {
    val device = object : GraphicsDevice() {
        override fun getType(): Int = TYPE_RASTER_SCREEN
        override fun getIDstring(): String = "ocr-fixture"
        override fun getConfigurations(): Array<GraphicsConfiguration> = emptyArray()
        override fun getDefaultConfiguration(): GraphicsConfiguration = error("No real screen")
    }
    val monitor = MonitorInfo(0, device.iDstring, "OCR fixture", Rectangle(image.width, image.height), 1.0, 1.0, true, device)
    return CapturedFrame(image, monitor, scaleX, scaleY)
}
