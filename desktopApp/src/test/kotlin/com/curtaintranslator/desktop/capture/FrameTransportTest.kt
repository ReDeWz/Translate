package com.curtaintranslator.desktop.capture

import kotlinx.coroutines.runBlocking
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FrameTransportTest {
    @Test
    fun logsHelperExceptionTypeWithoutLeakingItsMessage() = runBlocking {
        val events = ConcurrentLinkedQueue<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { events.add(record.message) }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger("curtain.reading")
        logger.addHandler(handler)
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
            logger.removeHandler(handler)
        }
        assertTrue(events.any { it == "event=ocr_helper_error type=InvalidOperationException" })
        assertTrue(events.none { "sensitive helper message" in it })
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
        val events = ConcurrentLinkedQueue<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { events.add(record.message) }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger("curtain.reading")
        logger.addHandler(handler)
        try {
            WindowsOcrEngine(null, 3000) { fake }.use { engine ->
                for (image in listOf(parent, tiny, cropped)) {
                    assertEquals(7L, engine.recognizeFrame(ocrFixtureFrame(image), "en").ocrLatencyMs)
                }
            }
        } finally {
            logger.removeHandler(handler)
        }
        assertEquals(3, events.count { it.startsWith("event=ocr_stages ") })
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
