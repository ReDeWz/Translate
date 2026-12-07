package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrWord
import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GlyphMaskCacheConcurrencyTest {
    private val frc = FontRenderContext(null, true, true)

    @AfterTest fun clearProbe() { GlyphMaskCache.renderProbe = null }

    /** A synthetic source word drawn in [font] on white paper, as the vote and the patch matcher see it. */
    private fun sampled(text: String, font: Font): Triple<WordPixels, SourceWord, Pigment> {
        val image = BufferedImage(420, 90, BufferedImage.TYPE_INT_RGB)
        val shape = TextLayout(text, font, frc).getOutline(AffineTransform.getTranslateInstance(12.0, 60.0))
        val g = image.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, image.width, image.height)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = Color.BLACK
            g.fill(shape)
        } finally { g.dispose() }
        val r = shape.bounds
        val word = OcrWord(BoundingBox(r.x.toFloat(), r.y.toFloat(), r.maxX.toFloat(), r.maxY.toFloat()), text)
        val source = SourceWord(word, r)
        val pixels = WordPixels(image, r)
        return Triple(pixels, source, checkNotNull(StyleSampler.sample(pixels).pigment))
    }

    @Test fun aCachedLookupDoesNotWaitForAnotherThreadsColdRender() {
        val font = GlyphMaskCache.faces.first()
        val hot = font.createGlyphVector(frc, "a").getGlyphCode(0)
        val cold = font.numGlyphs - 1 // the last glyph of the face: no text in the suite renders it
        assertNotEquals(hot, cold)
        GlyphMaskCache.mask(font, hot)
        val rendering = CountDownLatch(1)
        val release = CountDownLatch(1)
        GlyphMaskCache.renderProbe = { _, code ->
            if (code == cold) { rendering.countDown(); release.await(10, TimeUnit.SECONDS) }
        }
        val renderer = thread(name = "cold-render") { GlyphMaskCache.mask(font, cold) }
        try {
            assertTrue(rendering.await(10, TimeUnit.SECONDS), "the cold render never started")
            val looked = CountDownLatch(1)
            thread(name = "hot-lookup") { GlyphMaskCache.mask(font, hot); looked.countDown() }
            assertTrue(looked.await(5, TimeUnit.SECONDS), "a cached lookup waited for a cold render")
        } finally {
            release.countDown()
            renderer.join(10_000)
        }
        assertTrue(GlyphMaskCache.contains(font, cold))
    }

    @Test fun concurrentColdRendersProduceTheSameMasksAsASequentialRender() {
        // Rarely used glyph codes, so most of them are cold misses rendered at the same time.
        val work = GlyphMaskCache.faces.take(6).flatMap { font -> (1..24).map { font to font.numGlyphs - 1 - it } }
        val threads = 8
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val results = (0 until threads).map { i ->
                pool.submit<List<ByteArray>> {
                    barrier.await(10, TimeUnit.SECONDS)
                    val byKey = work.shuffled(java.util.Random(i.toLong()))
                        .associateWith { (font, code) -> GlyphMaskCache.mask(font, code).bytes }
                    work.map { byKey.getValue(it) }
                }
            }.map { it.get(30, TimeUnit.SECONDS) }
            for ((index, item) in work.withIndex()) {
                val (font, code) = item
                val reference = GlyphMaskCache.render(font, code).bytes
                for (result in results) assertContentEquals(reference, result[index], "font=${font.family} code=$code")
            }
        } finally { pool.shutdownNow() }
    }

    @Test fun concurrentMatchesAgreeWithASequentialMatch() {
        val words = listOf("Reading" to Font("Georgia", Font.PLAIN, 32), "Settings" to Font("Arial", Font.BOLD, 30),
            "console" to Font("Consolas", Font.PLAIN, 28), "Typeface" to Font("Times New Roman", Font.ITALIC, 34))
            .map { (text, font) -> sampled(text, font) }
        val expected = words.map { (pixels, word, pigment) -> GlyphMaskCache.match(pixels, word, pigment) }
        val threads = 8
        val barrier = CyclicBarrier(threads)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val results = (0 until threads).map {
                pool.submit<List<Font>> {
                    barrier.await(10, TimeUnit.SECONDS)
                    List(5) { words.map { (pixels, word, pigment) -> GlyphMaskCache.match(pixels, word, pigment) } }.last()
                }
            }.map { it.get(60, TimeUnit.SECONDS) }
            for (result in results) assertEquals(expected, result)
        } finally { pool.shutdownNow() }
    }

    @Test fun warmedGlyphsNeedNoRenderOnTheMatchPathForAnyCandidateFace() {
        val text = "Jinx"
        val warmedBefore = GlyphMaskCache.warmedMasks
        GlyphMaskCache.warm("${text}qz")
        assertTrue(GlyphMaskCache.faces.all { font ->
            text.all { ch -> GlyphMaskCache.contains(font, font.createGlyphVector(frc, ch.toString()).getGlyphCode(0)) }
        })
        assertTrue(GlyphMaskCache.warmedMasks >= warmedBefore)
        val before = GlyphMaskCache.rasterAllocations
        val (pixels, word, pigment) = sampled(text, Font("Impact", Font.PLAIN, 30))
        GlyphMaskCache.match(pixels, word, pigment)
        GlyphMaskCache.match(pixels, word, pigment, family = "Georgia")
        assertEquals(before, GlyphMaskCache.rasterAllocations, "the match path rendered a warmed glyph")
    }

    @Test fun aFixedGeorgiaWordStillMatchesGeorgia() {
        val (pixels, word, pigment) = sampled("Reading", Font("Georgia", Font.PLAIN, 32))
        assertEquals(Font("Georgia", Font.PLAIN, 32).family, GlyphMaskCache.match(pixels, word, pigment).family)
    }
}
