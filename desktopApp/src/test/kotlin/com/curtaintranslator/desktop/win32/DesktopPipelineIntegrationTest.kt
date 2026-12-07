package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.capture.DesktopScreenCapture
import com.curtaintranslator.desktop.capture.WindowsOcrEngine
import com.curtaintranslator.desktop.capture.ocrFixtureFrame
import com.curtaintranslator.shared.color.PixelStyleSampler
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.swing.JWindow
import javax.swing.SwingUtilities
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopPipelineIntegrationTest {
    // A test that cannot run here is reported as skipped, never as passed.
    private fun assumeWindows() = assumeTrue("Needs Windows", Win32OverlayBridge.isWindows())

    private fun assumeWindowsDesktop() {
        assumeWindows()
        assumeTrue("Needs a desktop session", !GraphicsEnvironment.isHeadless())
    }

    @Test
    fun sequentialLiveFramesDoNotLockOrReuseThePreviousImage() = runBlocking {
        assumeWindowsDesktop()
        val monitor = com.curtaintranslator.desktop.capture.MonitorEnumerator.listMonitors().first()
        WindowsOcrEngine().use { engine ->
            repeat(8) { i ->
                val word = if (i % 2 == 0) "Morning" else "Evening"
                val image = if (i % 2 == 0) BufferedImage(520, 130, BufferedImage.TYPE_INT_RGB)
                    else BufferedImage(401, 111, BufferedImage.TYPE_INT_RGB)
                val g = image.createGraphics()
                try {
                    g.color = Color.WHITE; g.fillRect(0, 0, image.width, image.height)
                    g.color = Color.BLACK; g.font = Font("Segoe UI", Font.PLAIN, 36)
                    g.drawString("$word reading", 20, 70)
                } finally { g.dispose() }
                val frame = com.curtaintranslator.desktop.capture.CapturedFrame(image, monitor, 1f, 1f)
                val text = engine.recognizeFrame(frame, "en").blocks.joinToString(" ") { it.text }
                assertTrue(word in text)
                assertTrue((if (i % 2 == 0) "Evening" else "Morning") !in text)
            }
        }
    }

    @Test
    fun rawFramesMatchBmpWordMultiplicityAndAllCoordinates() = runBlocking {
        assumeWindows()
        val bmp = File.createTempFile("curtain-ocr-reference-", ".bmp")
        try {
            WindowsOcrEngine().use { engine ->
                for ((width, height) in listOf(2560 to 1440, 519 to 171, 1400 to 270, 1401 to 271, 3200 to 1800, 4088 to 400, 9992 to 120)) {
                    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
                    val g = image.createGraphics()
                    try {
                        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                        g.color = Color(240, 244, 252)
                        g.fillRect(0, 0, width, height)
                        g.font = Font("Segoe UI", Font.PLAIN, 34)
                        g.color = Color(23, 32, 53)
                        g.drawString("Reader Reader", 21, 66)
                        g.color = Color(20, 73, 160)
                        g.drawString("Another line", width / 2 - 84, height - 22)
                    } finally { g.dispose() }
                    val frame = ocrFixtureFrame(image, scaleX = 0.8f, scaleY = 0.75f)
                    DesktopScreenCapture.writeFastBmp(image, bmp)
                    val reference = engine.recognizeFile(bmp, frame.captureToLogicalX, frame.captureToLogicalY, "en")
                        .blocks.flatMap { it.lines.flatten() }.groupingBy { it }.eachCount()
                    val actual = engine.recognizeFrame(frame, "en")
                        .blocks.flatMap { it.lines.flatten() }.groupingBy { it }.eachCount()
                    assertTrue(reference.keys.count { it.text.equals("Reader", ignoreCase = true) } >= 2, "Empty or weak fixture at ${width}x$height")
                    assertEquals(reference, actual, "BMP vs raw geometry at ${width}x$height")
                }
            }
        } finally {
            bmp.delete()
        }
    }

    @Test
    fun windowsOcrRecognizesRenderedObsidianCardAndRecoversExactColors() = runBlocking {
        assumeWindows()

        val bg = Color(27, 29, 36)
        val fg = Color(242, 244, 248)
        val img = BufferedImage(760, 260, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.color = bg
            g.fillRect(0, 0, img.width, img.height)

            g.color = fg
            g.font = Font("Segoe UI", Font.BOLD, 24)
            g.drawString("Smart Connections", 40, 72)

            g.color = Color(195, 200, 214)
            g.font = Font("Segoe UI", Font.PLAIN, 18)
            g.drawString("Find related notes and excerpts while writing.", 40, 124)
            g.drawString("Your AI link building assistant works locally.", 40, 154)
        } finally {
            g.dispose()
        }

        val tmpFile = File.createTempFile("curtain-ocr-test-", ".bmp")
        try {
            DesktopScreenCapture.writeFastBmp(img, tmpFile)
            WindowsOcrEngine().use { engine ->
                val result = engine.recognizeFile(tmpFile)
                assertTrue(result.blocks.isNotEmpty(), "Expected Windows OCR to recognize rendered card")

                val fullText = result.blocks.joinToString(" | ") { it.text }
                assertTrue(fullText.contains("Smart", ignoreCase = true), "Missing title in OCR output: $fullText")
                assertTrue(fullText.contains("related notes", ignoreCase = true), "Missing body line 1 in OCR output: $fullText")
                assertTrue(fullText.contains("assistant", ignoreCase = true), "Missing body line 2 in OCR output: $fullText")

                // Verify PixelStyleSampler recovers exact dark Obsidian card background
                val titleBlock = result.blocks.first { it.text.contains("Smart", ignoreCase = true) }
                val sampled = PixelStyleSampler.sampleStyle(
                    width = img.width,
                    height = img.height,
                    box = titleBlock.bounds,
                    averageLineHeightPx = titleBlock.averageLineHeightPx,
                    scaleFactor = 1f,
                ) { x, y -> img.getRGB(x, y) }

                val sampledR = (sampled.backgroundColorArgb ushr 16) and 0xFF
                val sampledG = (sampled.backgroundColorArgb ushr 8) and 0xFF
                val sampledB = sampled.backgroundColorArgb and 0xFF
                assertEquals(27, sampledR)
                assertEquals(29, sampledG)
                assertEquals(36, sampledB)
            }
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun win32ExcludeFromCaptureAndClickThroughSucceedsOnWindows11() {
        assumeWindowsDesktop()

        var appliedOk = false
        SwingUtilities.invokeAndWait {
            val win = JWindow()
            try {
                win.background = Color(0, 0, 0, 0)
                win.setBounds(40, 40, 200, 120)
                win.isVisible = true
                appliedOk = Win32OverlayBridge.applyClickThroughOverlay(win)
            } finally {
                win.isVisible = false
                win.dispose()
            }
        }
        assertTrue(appliedOk, "SetWindowDisplayAffinity(WDA_EXCLUDEFROMCAPTURE) must succeed on Windows 11")
    }

    @Test
    fun windowsCaptureSeesOverlayOnlyDuringSnipEvenAfterRestyling() {
        assumeWindowsDesktop()
        val ink = Color(44,103,197)
        val line = Color(225,65,18)
        val paper = Color(18,116,51)
        val device = com.curtaintranslator.desktop.capture.MonitorEnumerator.listMonitors().first()
        val area = java.awt.Rectangle(device.logicalBounds.x+32,device.logicalBounds.y+32,110,90)
        val monitor = device.copy(logicalBounds=area)
        lateinit var base: JWindow
        lateinit var layer: com.curtaintranslator.desktop.overlay.DesktopCurtainCanvasWindow
        val robot = java.awt.Robot(device.device)
        fun visible(expected: Boolean): Boolean {
            repeat(40) {
                val shot = robot.createScreenCapture(area)
                var glyph = 0; var divider = 0; var background = 0
                for (y in 3 until shot.height-3) for (x in 3 until shot.width-3) when (shot.getRGB(x,y)) {
                    ink.rgb -> glyph++
                    line.rgb -> divider++
                    paper.rgb -> background++
                }
                if (background > 100 && (if (expected) glyph > 4 && divider > 10 else glyph == 0 && divider == 0)) return true
                Thread.sleep(30)
            }
            return false
        }
        SwingUtilities.invokeAndWait {
            base = JWindow().apply {
                bounds = area; contentPane.background = paper; isAlwaysOnTop = true; isVisible = true
            }
            layer = com.curtaintranslator.desktop.overlay.DesktopCurtainCanvasWindow(monitor)
        }
        try {
            SwingUtilities.invokeAndWait {
                val sprite = BufferedImage(100,36,BufferedImage.TYPE_INT_ARGB)
                sprite.createGraphics().apply {
                    try { color = ink; font = Font("Segoe UI",Font.BOLD,22); drawString("Reader",4,27) } finally { dispose() }
                }
                val source = com.curtaintranslator.desktop.capture.CapturedFrame(sprite,monitor,1f,1f)
                val scene = com.curtaintranslator.desktop.capture.ReadingScene(
                    com.curtaintranslator.desktop.capture.Probe(source,System.nanoTime()),
                    listOf(com.curtaintranslator.desktop.overlay.ReadingPatch(sprite,java.awt.Rectangle(4,6,100,36),listOf("Reader"))))
                layer.showScene(scene,listOf(0))
                layer.updateCurtain(60f,com.curtaintranslator.shared.model.CurtainDirection.ABOVE_TRANSLATED,20f,false,line.rgb,
                    com.curtaintranslator.shared.model.LineThickness.THICK)
                layer.showOverlay()
            }
            assertTrue(visible(false),"clean OCR screenshot")
            SwingUtilities.invokeAndWait {
                check(Win32OverlayBridge.setSnipVisible(layer,true))
                check(Win32OverlayBridge.applyClickThroughOverlay(layer))
            }
            assertTrue(visible(true),"native screenshot contains translated glyphs AND curtain divider")
            SwingUtilities.invokeAndWait { check(Win32OverlayBridge.setSnipVisible(layer,false)) }
            assertTrue(visible(false),"OCR screenshot clean again")
        } finally { SwingUtilities.invokeAndWait { layer.dispose(); base.dispose() } }
    }

    @Test
    fun windowsOcrDownscalesOversized4KFrameCleanly() = runBlocking {
        assumeWindows()

        val img = BufferedImage(3200, 1800, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.color = Color(245, 246, 250)
            g.fillRect(0, 0, img.width, img.height)
            g.color = Color(20, 24, 34)
            g.font = Font("Segoe UI", Font.BOLD, 56)
            g.drawString("Oversized Display Verification", 180, 260)
        } finally {
            g.dispose()
        }

        val tmpFile = File.createTempFile("curtain-ocr-4k-", ".bmp")
        try {
            DesktopScreenCapture.writeFastBmp(img, tmpFile)
            WindowsOcrEngine().use { engine ->
                val result = engine.recognizeFile(tmpFile)
                val fullText = result.blocks.joinToString(" ") { it.text }
                assertTrue(
                    fullText.contains("Oversized", ignoreCase = true) && fullText.contains("Verification", ignoreCase = true),
                    "Expected downscaled 3200x1800 OCR to recognize text, got: $fullText",
                )
            }
        } finally {
            tmpFile.delete()
        }
    }
}
