package com.curtaintranslator.android.capture

import android.graphics.Bitmap
import com.curtaintranslator.shared.color.PixelStyleSampler
import com.curtaintranslator.shared.color.SampledStyle
import com.curtaintranslator.shared.model.BoundingBox

/**
 * Android Bitmap adapter delegating all color/contrast/signature math to KMP `:shared`'s [PixelStyleSampler].
 */
object BitmapColorSampler {

    fun sampleStyle(
        bitmap: Bitmap,
        box: BoundingBox,
        averageLineHeightPx: Float = 0f,
        density: Float = 2.625f,
    ): SampledStyle = PixelStyleSampler.sampleStyle(
        width = bitmap.width,
        height = bitmap.height,
        box = box,
        averageLineHeightPx = averageLineHeightPx,
        scaleFactor = density,
    ) { x, y -> bitmap.getPixel(x, y) }

    fun computeContentSignature(bitmap: Bitmap, statusBarPx: Int, bottomInsetPx: Int): IntArray {
        val topPx = statusBarPx + 14
        val bottomPx = (bitmap.height - bottomInsetPx / 2).coerceAtLeast(topPx + 80)
        return computeRegionSignature(bitmap, topPx, bottomPx)
    }

    fun computeRegionSignature(bitmap: Bitmap, topPx: Int, bottomPx: Int): IntArray =
        PixelStyleSampler.computeRegionSignature(
            width = bitmap.width,
            height = bitmap.height,
            topPx = topPx,
            bottomPx = bottomPx,
        ) { x, y -> bitmap.getPixel(x, y) }

    fun hasRegionChanged(previous: IntArray?, current: IntArray, threshold: Double = 6.0): Boolean =
        PixelStyleSampler.hasRegionChanged(previous, current, threshold)
}
