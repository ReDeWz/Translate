package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.capture.DesktopScreenCapture
import com.curtaintranslator.desktop.capture.WindowsOcrEngine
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DesktopPipelineIntegrationTest {

    @Test
    fun windowsOcrRecognizesRenderedObsidianCardAndRecoversExactColors() = runBlocking {
        if (!Win32OverlayBridge.isWindows()) return@runBlocking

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
        if (!Win32OverlayBridge.isWindows() || GraphicsEnvironment.isHeadless()) return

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
    fun windowsOcrDownscalesOversized4KFrameCleanly() = runBlocking {
        if (!Win32OverlayBridge.isWindows()) return@runBlocking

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
