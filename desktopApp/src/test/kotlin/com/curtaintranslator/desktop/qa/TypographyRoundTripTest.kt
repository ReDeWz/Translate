package com.curtaintranslator.desktop.qa

import java.awt.Font
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TypographyRoundTripTest {
    @Test
    fun cleanRenderScoresAbovePointNineForTheTrueFontAndLowerForWrongFamily() {
        val text = "Ágilmente"
        val face = Font(Font.SERIF, Font.BOLD, 32)
        val wrongFace = Font(Font.MONOSPACED, Font.BOLD, 32)
        val (image, paper, box) = renderGlyphFixture(text, face, 0x182548, 0xf3ecd1)
        val actual = sourceGlyphMask(image, paper, box, 0x182548)
        val trueIou = glyphIou(actual, renderedGlyphMask(text, face))
        val wrongIou = glyphIou(actual, renderedGlyphMask(text, wrongFace))

        assertTrue(trueIou > 0.9, "true font IoU=$trueIou")
        assertTrue(wrongIou < trueIou, "wrong family IoU=$wrongIou, true font IoU=$trueIou")
    }

    @Test
    fun glyphIouCountsInkOutsideTheSourceMask() {
        assertEquals(0.5, glyphIou(GlyphMask(1, 1, booleanArrayOf(true)),
            GlyphMask(2, 1, booleanArrayOf(true, true))))
    }
}
