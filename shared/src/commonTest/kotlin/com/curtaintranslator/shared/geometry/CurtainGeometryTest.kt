package com.curtaintranslator.shared.geometry

import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.CurtainDirection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CurtainGeometryTest {

    @Test
    fun aboveTranslatedClipsFromTopToCurtainY() {
        val clip = CurtainGeometry.computeTranslatedClip(
            curtainY = 900f,
            screenHeightPx = 2400f,
            direction = CurtainDirection.ABOVE_TRANSLATED,
        )
        assertEquals(0f, clip.topPx)
        assertEquals(900f, clip.bottomPx)
        assertFalse(clip.isEmpty)
    }

    @Test
    fun belowTranslatedClipsFromCurtainYToBottom() {
        val clip = CurtainGeometry.computeTranslatedClip(
            curtainY = 900f,
            screenHeightPx = 2400f,
            direction = CurtainDirection.BELOW_TRANSLATED,
        )
        assertEquals(900f, clip.topPx)
        assertEquals(2400f, clip.bottomPx)
    }

    @Test
    fun bandModeCentersBandAroundCurtainYAndClampsToScreen() {
        val mid = CurtainGeometry.computeTranslatedClip(
            curtainY = 1200f,
            screenHeightPx = 2400f,
            direction = CurtainDirection.BAND_ONLY,
            bandHeightPx = 400f,
        )
        assertEquals(1000f, mid.topPx)
        assertEquals(1400f, mid.bottomPx)

        val nearTop = CurtainGeometry.computeTranslatedClip(
            curtainY = 50f,
            screenHeightPx = 2400f,
            direction = CurtainDirection.BAND_ONLY,
            bandHeightPx = 400f,
        )
        assertEquals(0f, nearTop.topPx)
        assertEquals(250f, nearTop.bottomPx)

        val nearBottom = CurtainGeometry.computeTranslatedClip(
            curtainY = 2350f,
            screenHeightPx = 2400f,
            direction = CurtainDirection.BAND_ONLY,
            bandHeightPx = 400f,
        )
        assertEquals(2150f, nearBottom.topPx)
        assertEquals(2400f, nearBottom.bottomPx)
    }

    @Test
    fun clampRespectsTopAndBottomInsets() {
        assertEquals(120f, CurtainGeometry.clampCurtainY(10f, 2400f, minTopInsetPx = 120f, minBottomInsetPx = 160f))
        assertEquals(2240f, CurtainGeometry.clampCurtainY(2500f, 2400f, minTopInsetPx = 120f, minBottomInsetPx = 160f))
        assertEquals(1000f, CurtainGeometry.clampCurtainY(1000f, 2400f, minTopInsetPx = 120f, minBottomInsetPx = 160f))
    }

    @Test
    fun untranslatedRegionReturnsCleanMonitorZoneOppositeTheCurtain() {
        val aboveMode = CurtainGeometry.computeUntranslatedRegion(
            curtainY = 900f,
            screenHeightPx = 2400f,
            direction = CurtainDirection.ABOVE_TRANSLATED,
        )
        assertEquals(900f, aboveMode.topPx)
        assertEquals(2400f, aboveMode.bottomPx)

        val belowMode = CurtainGeometry.computeUntranslatedRegion(
            curtainY = 900f,
            screenHeightPx = 2400f,
            direction = CurtainDirection.BELOW_TRANSLATED,
        )
        assertEquals(0f, belowMode.topPx)
        assertEquals(900f, belowMode.bottomPx)
    }

    @Test
    fun directionInvertAndCycleWorkPredictably() {
        assertEquals(CurtainDirection.BELOW_TRANSLATED, CurtainDirection.ABOVE_TRANSLATED.invert())
        assertEquals(CurtainDirection.ABOVE_TRANSLATED, CurtainDirection.BELOW_TRANSLATED.invert())
        assertEquals(CurtainDirection.BAND_ONLY, CurtainDirection.BAND_ONLY.invert())

        assertEquals(CurtainDirection.BELOW_TRANSLATED, CurtainDirection.ABOVE_TRANSLATED.next())
        assertEquals(CurtainDirection.BAND_ONLY, CurtainDirection.BELOW_TRANSLATED.next())
        assertEquals(CurtainDirection.ABOVE_TRANSLATED, CurtainDirection.BAND_ONLY.next())
    }

    @Test
    fun intersectsClipDetectsOverlappingBoxes() {
        val clip = CurtainGeometry.computeTranslatedClip(500f, 2000f, CurtainDirection.ABOVE_TRANSLATED)
        assertTrue(CurtainGeometry.intersectsClip(BoundingBox(0f, 100f, 300f, 180f), clip))
        assertTrue(CurtainGeometry.intersectsClip(BoundingBox(0f, 450f, 300f, 550f), clip))
        assertFalse(CurtainGeometry.intersectsClip(BoundingBox(0f, 500f, 300f, 600f), clip))
    }
}
