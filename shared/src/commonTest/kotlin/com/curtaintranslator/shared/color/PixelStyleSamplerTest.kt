package com.curtaintranslator.shared.color

import com.curtaintranslator.shared.model.BoundingBox
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PixelStyleSamplerTest {

    @Test
    fun recoversExactDarkBackgroundAndBrightForegroundText() {
        val bg = 0xFF1E1E24.toInt()
        val fg = 0xFFEAECEF.toInt()
        val box = BoundingBox(left = 20f, top = 20f, right = 120f, bottom = 50f)

        val style = PixelStyleSampler.sampleStyle(
            width = 200,
            height = 100,
            box = box,
            averageLineHeightPx = 14f,
            scaleFactor = 1.0f,
        ) { x, y ->
            val insideText = x in 25..115 && y in 26..44 && ((x + y) % 3 == 0)
            if (insideText) fg else bg
        }

        assertEquals(bg, style.backgroundColorArgb)
        assertEquals(fg, style.textColorArgb)
        assertFalse(style.isBold)
    }

    @Test
    fun detectsBoldHeadingFromLineHeightAndContrastFallback() {
        val bg = 0xFFFFFFFF.toInt()
        val box = BoundingBox(left = 10f, top = 10f, right = 150f, bottom = 40f)

        val style = PixelStyleSampler.sampleStyle(
            width = 200,
            height = 100,
            box = box,
            averageLineHeightPx = 24f,
            scaleFactor = 1.0f,
        ) { _, _ -> bg }

        assertEquals(bg, style.backgroundColorArgb)
        assertEquals(ContrastMath.DARK_TEXT_ARGB, style.textColorArgb)
        assertTrue(style.isBold)
    }

    @Test
    fun regionSignatureDetectsScrollChangeAndIgnoresStaticScreen() {
        val sigA = PixelStyleSampler.computeRegionSignature(200, 200, 0, 200) { _, y ->
            if (y < 100) 0xFF101010.toInt() else 0xFFE0E0E0.toInt()
        }
        val sigSame = PixelStyleSampler.computeRegionSignature(200, 200, 0, 200) { _, y ->
            if (y < 100) 0xFF121212.toInt() else 0xFFDFDFDF.toInt()
        }
        val sigScrolled = PixelStyleSampler.computeRegionSignature(200, 200, 0, 200) { _, y ->
            if (y < 40) 0xFF101010.toInt() else 0xFFE0E0E0.toInt()
        }

        assertFalse(PixelStyleSampler.hasRegionChanged(sigA, sigSame, threshold = 6.0))
        assertTrue(PixelStyleSampler.hasRegionChanged(sigA, sigScrolled, threshold = 6.0))
    }
}
