package com.curtaintranslator.desktop.capture

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.awt.image.SinglePixelPackedSampleModel

/** Only reuse a successful, nonempty native OCR result for the exact same immutable pixels,
 * geometry and requested language. Any edit requires full-page context for Windows OCR. */
internal class IncrementalOcr(private val recognize: suspend (CapturedFrame, String) -> OcrScanResult) {
    private data class Snapshot(val frame: CapturedFrame, val lang: String, val result: OcrScanResult)
    private val lock = Mutex()
    private var previous: Snapshot? = null

    suspend fun scan(frame: CapturedFrame, lang: String, force: Boolean = false): OcrScanResult = lock.withLock {
        val last = previous
        if (!force && last != null && last.lang == lang && last.frame.monitor == frame.monitor &&
            last.frame.captureToLogicalX == frame.captureToLogicalX && last.frame.captureToLogicalY == frame.captureToLogicalY &&
            samePixels(last.frame.image, frame.image)) return@withLock last.result.copy(ocrLatencyMs = 0, mode = "identical")
        val result = recognize(frame, lang)
        previous = if (result.blocks.isEmpty()) null else Snapshot(frame, lang, result)
        result
    }

    companion object {
        fun samePixels(a: BufferedImage, b: BufferedImage): Boolean {
            if (a.width != b.width || a.height != b.height) return false
            val p = packed(a) ?: return false
            val q = packed(b) ?: return false
            return p.contentEquals(q)
        }

        /** Parent-buffer offsets and strides on cropped images are not screen coordinates. */
        internal fun packed(img: BufferedImage): IntArray? {
            val r = img.raster
            val sm = r.sampleModel as? SinglePixelPackedSampleModel ?: return null
            val buf = r.dataBuffer as? DataBufferInt ?: return null
            if (img.type != BufferedImage.TYPE_INT_RGB || sm.scanlineStride != img.width ||
                r.sampleModelTranslateX != 0 || r.sampleModelTranslateY != 0 || buf.offset != 0 ||
                buf.numBanks != 1) return null
            return buf.data
        }
    }
}
