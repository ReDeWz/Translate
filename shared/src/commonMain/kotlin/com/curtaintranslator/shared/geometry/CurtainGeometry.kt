package com.curtaintranslator.shared.geometry

import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.ClipRegion
import com.curtaintranslator.shared.model.CurtainDirection

object CurtainGeometry {

    fun clampCurtainY(
        rawY: Float,
        screenHeightPx: Float,
        minTopInsetPx: Float = 0f,
        minBottomInsetPx: Float = 0f,
    ): Float {
        if (screenHeightPx <= 0f) return 0f
        val low = minTopInsetPx.coerceIn(0f, screenHeightPx)
        val high = (screenHeightPx - minBottomInsetPx).coerceIn(low, screenHeightPx)
        return rawY.coerceIn(low, high)
    }

    fun fractionToY(fraction: Float, screenHeightPx: Float): Float =
        (fraction.coerceIn(0f, 1f) * screenHeightPx).coerceIn(0f, screenHeightPx.coerceAtLeast(0f))

    fun yToFraction(yPx: Float, screenHeightPx: Float): Float {
        if (screenHeightPx <= 0f) return 0f
        return (yPx / screenHeightPx).coerceIn(0f, 1f)
    }

    fun computeTranslatedClip(
        curtainY: Float,
        screenHeightPx: Float,
        direction: CurtainDirection,
        bandHeightPx: Float = screenHeightPx * 0.22f,
    ): ClipRegion {
        if (screenHeightPx <= 0f) return ClipRegion(0f, 0f)
        val y = curtainY.coerceIn(0f, screenHeightPx)
        return when (direction) {
            CurtainDirection.ABOVE_TRANSLATED -> ClipRegion(0f, y)
            CurtainDirection.BELOW_TRANSLATED -> ClipRegion(y, screenHeightPx)
            CurtainDirection.BAND_ONLY -> {
                val half = (bandHeightPx.coerceAtLeast(0f)) * 0.5f
                val top = (y - half).coerceIn(0f, screenHeightPx)
                val bottom = (y + half).coerceIn(top, screenHeightPx)
                ClipRegion(top, bottom)
            }
        }
    }

    /**
     * Returns the largest vertical region guaranteed NOT to be covered by the translation overlay.
     * Used on Android to detect scroll/content changes without hiding the overlay on static screens.
     */
    fun computeUntranslatedRegion(
        curtainY: Float,
        screenHeightPx: Float,
        direction: CurtainDirection,
        bandHeightPx: Float = screenHeightPx * 0.22f,
    ): ClipRegion {
        if (screenHeightPx <= 0f) return ClipRegion(0f, 0f)
        val clip = computeTranslatedClip(curtainY, screenHeightPx, direction, bandHeightPx)
        return when (direction) {
            CurtainDirection.ABOVE_TRANSLATED -> ClipRegion(clip.bottomPx, screenHeightPx)
            CurtainDirection.BELOW_TRANSLATED -> ClipRegion(0f, clip.topPx)
            CurtainDirection.BAND_ONLY -> {
                val aboveHeight = clip.topPx
                val belowHeight = screenHeightPx - clip.bottomPx
                if (belowHeight >= aboveHeight) {
                    ClipRegion(clip.bottomPx, screenHeightPx)
                } else {
                    ClipRegion(0f, clip.topPx)
                }
            }
        }
    }

    fun intersectsClip(bounds: BoundingBox, clip: ClipRegion): Boolean {
        if (clip.isEmpty || !bounds.isValid) return false
        return bounds.bottom > clip.topPx && bounds.top < clip.bottomPx
    }
}
