package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.color.PixelStyleSampler
import java.awt.Graphics2D
import java.awt.Image
import java.awt.Robot
import java.awt.image.BufferedImage
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

data class CapturedFrame(
    val image: BufferedImage,
    val monitor: MonitorInfo,
    val captureToLogicalX: Float,
    val captureToLogicalY: Float,
)

/**
 * Captures a specific monitor via Java AWT Robot.
 * Because all overlay windows set Windows 11 `WDA_EXCLUDEFROMCAPTURE`, the captured frame
 * ALWAYS shows the clean underlying applications with ZERO flicker and ZERO feedback loop.
 */
class DesktopScreenCapture {

    private var cachedDeviceId: String? = null
    private var cachedRobot: Robot? = null

    fun captureMonitor(monitor: MonitorInfo): CapturedFrame {
        val robot = robotFor(monitor)
        val bounds = monitor.logicalBounds
        val multiRes = robot.createMultiResolutionScreenCapture(bounds)
        val bestVariant = multiRes.resolutionVariants.maxByOrNull { it.getWidth(null) * it.getHeight(null) }
        val buffered = toBufferedImage(bestVariant ?: robot.createScreenCapture(bounds))
        val sx = monitor.logicalWidth.toFloat() / buffered.width.coerceAtLeast(1).toFloat()
        val sy = monitor.logicalHeight.toFloat() / buffered.height.coerceAtLeast(1).toFloat()
        return CapturedFrame(
            image = buffered,
            monitor = monitor,
            captureToLogicalX = sx,
            captureToLogicalY = sy,
        )
    }

    fun computeScreenSignature(frame: CapturedFrame): IntArray {
        val img = frame.image
        // Exclude top 32px title/tab clock area and bottom 48px Windows taskbar clock so clock ticks don't trigger rescans
        val topPx = (32f / frame.captureToLogicalY).toInt().coerceIn(0, (img.height / 4).coerceAtLeast(1))
        val bottomPx = (img.height - (52f / frame.captureToLogicalY).toInt()).coerceAtLeast(topPx + 64)
        return PixelStyleSampler.computeRegionSignature(
            width = img.width,
            height = img.height,
            topPx = topPx,
            bottomPx = bottomPx,
            pixels = { x, y -> img.getRGB(x, y) },
            cols = 80,
            rows = 52,
        )
    }

    /** Occasional exact check for tiny edits that fall between signature samples. Capture normalizes both buffers to INT_RGB. */
    internal fun hasPixelChanges(a: CapturedFrame, b: CapturedFrame): Boolean {
        return !IncrementalOcr.samePixels(a.image, b.image)
    }

    fun hasScreenChanged(previous: IntArray?, current: IntArray, threshold: Double = 0.9): Boolean =
        PixelStyleSampler.hasRegionChanged(previous, current, threshold)

    @Synchronized
    private fun robotFor(monitor: MonitorInfo): Robot {
        val existing = cachedRobot
        if (existing != null && cachedDeviceId == monitor.id) return existing
        val created = Robot(monitor.device)
        cachedDeviceId = monitor.id
        cachedRobot = created
        return created
    }

    private fun toBufferedImage(img: Image): BufferedImage {
        if (img is BufferedImage && img.type == BufferedImage.TYPE_INT_RGB) return img
        val w = img.getWidth(null).coerceAtLeast(1)
        val h = img.getHeight(null).coerceAtLeast(1)
        val out = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        val g: Graphics2D = out.createGraphics()
        try {
            g.drawImage(img, 0, 0, null)
        } finally {
            g.dispose()
        }
        return out
    }

    companion object {
        /**
         * Fast uncompressed 24-bit BMP writer (~8ms for 2560x1440 vs ~150ms for PNG deflate),
         * readable directly by Windows.Graphics.Imaging.BitmapDecoder in ~3ms.
         */
        fun writeFastBmp(image: BufferedImage, targetFile: File) {
            BufferedOutputStream(FileOutputStream(targetFile), 65536).use { writeFastBmp(image, it) }
        }

        internal fun bmpSize(image: BufferedImage): Int {
            val size = 54L + ((image.width * 3L + 3) and -4L) * image.height
            require(size in 54..134217728L) { "Fotograma demasiado grande para Windows OCR" }
            return size.toInt()
        }

        /** Legacy file replay and geometry reference; the live bridge uses a raw frame. */
        internal fun writeFastBmp(image: BufferedImage, out: OutputStream) {
            val width = image.width
            val height = image.height
            val rowStride = (width * 3 + 3) and 3.inv()
            val pixelDataSize = rowStride * height
            val fileSize = bmpSize(image)

            val packed = IncrementalOcr.packed(image)
            val rgbRow = packed ?: IntArray(width)
            val byteRow = ByteArray(rowStride)

            val header = ByteArray(54)
            // BMP file header
            header[0] = 'B'.code.toByte()
            header[1] = 'M'.code.toByte()
            putIntLE(header, 2, fileSize)
            putIntLE(header, 10, 54)
            // DIB BITMAPINFOHEADER
            putIntLE(header, 14, 40)
            putIntLE(header, 18, width)
            putIntLE(header, 22, -height) // top-down DIB so rows stream sequentially!
            header[26] = 1
            header[28] = 24 // 24-bit BGR
            putIntLE(header, 34, pixelDataSize)
            out.write(header)

            for (y in 0 until height) {
                val offset = if (packed != null) y * width else 0
                if (packed == null) image.getRGB(0, y, width, 1, rgbRow, 0, width)
                var bi = 0
                for (x in 0 until width) {
                    val p = rgbRow[offset + x]
                    byteRow[bi++] = (p and 0xFF).toByte()          // B
                    byteRow[bi++] = ((p ushr 8) and 0xFF).toByte() // G
                    byteRow[bi++] = ((p ushr 16) and 0xFF).toByte()// R
                }
                while (bi < rowStride) {
                    byteRow[bi++] = 0
                }
                out.write(byteRow)
            }
        }

        private fun putIntLE(buf: ByteArray, offset: Int, value: Int) {
            buf[offset] = (value and 0xFF).toByte()
            buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
            buf[offset + 2] = ((value ushr 16) and 0xFF).toByte()
            buf[offset + 3] = ((value ushr 24) and 0xFF).toByte()
        }
    }
}

/** Owned by one serial OCR worker; only the current frame's bytes are sent. */
internal class OcrFrameBuffer {
    private var pixels = ByteArray(0)
    private var row = IntArray(0)
    private var count = 0

    fun pack(image: BufferedImage): String {
        val width = image.width
        val height = image.height
        val stride = width * 4L
        val size = stride * height
        require(stride <= MAX_BYTES && size in 4..MAX_BYTES) { "Frame is too large for Windows OCR" }
        count = size.toInt()
        if (pixels.size < count) pixels = ByteArray(count)
        val packed = IncrementalOcr.packed(image)
        if (packed == null && row.size < width) row = IntArray(width)
        var offset = 0
        for (y in 0 until height) {
            val rgb = packed ?: image.getRGB(0, y, width, 1, row, 0, width)
            val start = if (packed == null) 0 else y * width
            for (x in start until start + width) {
                val pixel = rgb[x]
                pixels[offset++] = pixel.toByte()
                pixels[offset++] = (pixel ushr 8).toByte()
                pixels[offset++] = (pixel ushr 16).toByte()
                pixels[offset++] = -1 // The BMP path also discarded source alpha.
            }
        }
        return "FRAME:$count:$width:$height:$stride:BGRA8"
    }

    fun writeTo(output: OutputStream) = output.write(pixels, 0, count)

    private companion object {
        const val MAX_BYTES = 134217728L
    }
}
