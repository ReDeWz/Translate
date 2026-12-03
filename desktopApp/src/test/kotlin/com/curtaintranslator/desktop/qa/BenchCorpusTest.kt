package com.curtaintranslator.desktop.qa

import com.curtaintranslator.desktop.capture.OcrWord
import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Font
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class BenchCorpusTest {
    private val page = BenchPage(width = 480, height = 360, dpi = 1.25f, language = "es",
        background = BenchBackground.NOISE)
    // Logical fonts make the normal suite independent of the installed Windows faces.
    private val fonts = listOf(Font.SERIF, Font.SANS_SERIF)

    @Test
    fun sameSeedProducesIdenticalPixelsAndGroundTruth() {
        val first = BenchCorpus.render(page, seed = 42, families = fonts).viewport()
        val second = BenchCorpus.render(page, seed = 42, families = fonts).viewport()
        val different = BenchCorpus.render(page, seed = 43, families = fonts).viewport()
        assertTrue(first.words.isNotEmpty())
        assertEquals(first.words, second.words)
        assertEquals(benchImageHash(first.image), benchImageHash(second.image))
        assertNotEquals(benchImageHash(first.image), benchImageHash(different.image))
        assertTrue(first.words.all { it.pixelSize == it.logicalSize * page.dpi && it.ink != it.paper })
    }

    @Test
    fun readingUiPagesMixReadingTextWithTinyLabelsDeterministically() {
        val ui = BenchPage(900, 360, 1f, "es", BenchBackground.DARK, BenchLayout.READING_UI)
        val first = BenchCorpus.render(ui, seed = 7, families = fonts).viewport()
        val again = BenchCorpus.render(ui, seed = 7, families = fonts).viewport()
        assertEquals(first.words, again.words)
        assertEquals(benchImageHash(first.image), benchImageHash(again.image))
        val sizes = first.words.map { it.pixelSize }.toSet()
        assertTrue(sizes.any { it in 9f..10f } && sizes.any { it in 13f..16f } && sizes.all { it in 9f..16f }, "$sizes")
        assertTrue(first.words.all { it.ink != it.paper })
        // The earlier pages keep their indices (and seeds); the family is appended for both languages.
        assertEquals(BenchLayout.PAGE, BenchCorpus.pages.take(30).map { it.layout }.distinct().single())
        assertEquals(setOf("es", "en"), BenchCorpus.pages.drop(30).map { it.language }.toSet())
    }

    @Test
    fun scrollRevealsExactlyTheRequestedDocumentRows() {
        val document = BenchCorpus.render(page, seed = 42, families = fonts)
        var old = document.viewport()
        for (dy in listOf(40, 120, 300)) {
            val next = document.viewport(old.offset + dy, dy)
            assertEquals(page.height - dy, next.revealedTop)
            assertEquals(page.height, next.image.height)
            assertEquals(page.width, next.image.width)
            for (y in 0 until page.height - dy) {
                assertTrue(old.image.row(y + dy).contentEquals(next.image.row(y)), "overlap row $y, dy=$dy")
            }
            for (y in next.revealedTop until page.height) {
                assertTrue(document.image.row(next.offset + y).contentEquals(next.image.row(y)),
                    "revealed row $y, dy=$dy")
            }
            val oldById = old.words.associateBy { it.id }
            val shared = next.words.filter { it.id in oldById }
            assertTrue(shared.isNotEmpty(), "expected shared words after dy=$dy")
            for (word in shared) {
                val before = oldById.getValue(word.id)
                assertEquals(before.copy(box = before.box.copy(y = before.box.y - dy)), word)
            }
            old = next
        }
    }

    @Test
    fun ocrMatchingPreservesMultiplicityGeometryAndExcludesClippedWords() {
        val view = BenchCorpus.render(page, seed = 42, families = fonts).viewport()
        val first = BenchWord(0, "¡Río!", BenchBox(10, 10, 20, 10), Font.SERIF, Font.PLAIN, 16, 20f, 0, 0xffffff)
        val second = first.copy(id = 1, box = first.box.copy(x = 80))
        val input = view.copy(words = listOf(first, second), clipped = listOf(BenchBox(8, 0, 20, 4)))
        val scale = 0.8f
        val words = listOf(
            OcrWord(BoundingBox(11 * scale, 10 * scale, 31 * scale, 20 * scale), "RI\u0301O."),
            OcrWord(BoundingBox(11 * scale, 10 * scale, 31 * scale, 20 * scale), "río"),
            OcrWord(BoundingBox(8 * scale, 0f, 28 * scale, 4 * scale), "nonmatching"),
        )
        val result = scoreOcr(input, words, scale)
        assertEquals(setOf(first.id), result.matches.keys)
        assertEquals(2, result.recognized)
        assertEquals(0.5, result.matches.getValue(first.id).meanPx, absoluteTolerance = 0.001)
    }

    private fun java.awt.image.BufferedImage.row(y: Int) = getRGB(0, y, width, 1, null, 0, width)
}
