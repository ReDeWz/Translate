package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OcrUpscaleRegionsTest {
    private fun word(l: Float, t: Float, r: Float, b: Float, text: String) = OcrWord(BoundingBox(l, t, r, b), text)
    private fun line(vararg words: OcrWord) = OcrRawLine(words.toList())

    @Test
    fun onlyLinesBelowTheComfortHeightArePaddedByALineHeightAndOverlapsMerge() {
        assertNull(OcrUpscaleRegions.comfortPx(2.0))
        assertEquals(14f, OcrUpscaleRegions.comfortPx(1.5))
        assertEquals(20f, OcrUpscaleRegions.comfortPx(1.0))
        val lines = listOf(
            line(word(10f, 10f, 300f, 26f, "reading")),             // 16 px: comfortable at 1.5x
            line(word(40f, 100f, 70f, 109f, "12:45")),              // 9 px
            line(word(80f, 100f, 130f, 109f, "Responder")),         // 9 px, 10 px to the right: merges
            line(word(400f, 300f, 430f, 310f, "Seguir")),           // 10 px, alone
            line(word(2f, 594f, 30f, 600f, "edge")),                // 6 px, clamped to the frame
        )
        val tiles = OcrUpscaleRegions.plan(lines, 14f, 640, 600)
        assertEquals(listOf(
            UpscaleTile(Rectangle(31, 91, 108, 27), Rectangle(40, 100, 90, 9)),
            UpscaleTile(Rectangle(390, 290, 50, 30), Rectangle(400, 300, 30, 10)),
            UpscaleTile(Rectangle(0, 588, 36, 12), Rectangle(2, 594, 28, 6)),
        ), tiles)
    }

    @Test
    fun mosaicCopiesTilePixelsAndMapsWordsBackExactly() {
        val frame = BufferedImage(200, 120, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 120) for (x in 0 until 200) frame.setRGB(x, y, (x * 131 + y * 7919) and 0xffffff)
        val tiles = listOf(UpscaleTile(Rectangle(12, 52, 46, 24), Rectangle(20, 60, 30, 8)),
            UpscaleTile(Rectangle(100, 90, 80, 20), Rectangle(105, 95, 70, 10)))
        val mosaic = OcrUpscaleRegions.mosaics(frame, tiles).single()
        assertEquals(80, mosaic.image.width)
        assertEquals(16 + 24 + 16 + 20 + 16, mosaic.image.height)
        for ((i, tile) in tiles.withIndex()) for (y in 0 until tile.source.height) for (x in 0 until tile.source.width) {
            assertEquals(frame.getRGB(tile.source.x + x, tile.source.y + y), mosaic.image.getRGB(x, mosaic.rows[i] + y))
        }
        val first = mosaic.rows[0].toFloat()
        val second = mosaic.rows[1].toFloat()
        val mapped = mosaic.mapBack(listOf(
            line(word(8.5f, first + 8f, 38f, first + 16f, "12:45")),
            line(word(5f, second + 5f, 75f, second + 15f, "Compartir")),
            line(word(5f, first + 30f, 20f, first + 38f, "gutter")),
        ))
        assertEquals(listOf(listOf(word(20.5f, 60f, 50f, 68f, "12:45")), listOf(word(105f, 95f, 175f, 105f, "Compartir"))),
            mapped.map { it.words })
    }

    @Test
    fun upscaledWordsReplaceOnlyTheWordsCentredInATileCore() {
        val tile = UpscaleTile(Rectangle(10, 50, 120, 40), Rectangle(20, 60, 100, 9))
        val base = listOf(
            line(word(10f, 10f, 200f, 30f, "reading line")),
            line(word(20f, 60f, 50f, 69f, "l2:4S"), word(70f, 60f, 120f, 69f, "Resp0nder")),
        )
        val upscaled = listOf(
            line(word(20f, 60f, 50f, 69f, "12:45"), word(70f, 60f, 120f, 69f, "Responder")),
            line(word(12f, 80f, 128f, 89f, "cut")), // padding area: already read by the base pass
        )
        assertEquals(listOf(listOf("reading line"), listOf("12:45", "Responder")),
            OcrUpscaleRegions.merge(base, listOf(tile), upscaled).map { l -> l.words.map { it.text } })
        // A base word the upscaled read did not overlap stays: nothing better was found there.
        val missed = listOf(line(word(20f, 60f, 50f, 69f, "12:45")))
        assertEquals(listOf(listOf("reading line"), listOf("Resp0nder"), listOf("12:45")),
            OcrUpscaleRegions.merge(base, listOf(tile), missed).map { l -> l.words.map { it.text } })
        assertTrue(OcrUpscaleRegions.merge(base, emptyList(), upscaled) == base)
    }
}
