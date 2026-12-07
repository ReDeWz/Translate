package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.capture.OcrWord
import com.curtaintranslator.shared.model.BoundingBox
import kotlinx.coroutines.test.runTest
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FontFamilyVoteBackgroundTest {
    private val frc = FontRenderContext(null, true, true)
    private val georgia = Font("Georgia", Font.PLAIN, 32).family
    private val consolas = Font("Consolas", Font.PLAIN, 32).family
    private val tasks = CopyOnWriteArrayList<Runnable>()
    private val voter = FontFamilyVote { tasks += it }
    private val events = CopyOnWriteArrayList<String>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) { if (record.message.startsWith("event=font_vote")) events += record.message }
        override fun flush() = Unit
        override fun close() = Unit
    }

    @BeforeTest fun listen() { Logger.getLogger("curtain.reading").addHandler(handler) }
    @AfterTest fun stopListening() { Logger.getLogger("curtain.reading").removeHandler(handler) }

    /** One single-word block per entry, drawn at 32 px on white, one row each. */
    private fun page(vararg words: Pair<String, String>): Pair<BufferedImage, List<OcrTextBlock>> {
        val image = BufferedImage(420, 80 + 70 * words.size, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, image.width, image.height)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = Color.BLACK
            val blocks = words.mapIndexed { i, (text, family) ->
                val shape = TextLayout(text, Font(family, Font.PLAIN, 32), frc)
                    .getOutline(AffineTransform.getTranslateInstance(15.0, 50.0 + 70 * i))
                g.fill(shape)
                val r = shape.bounds
                val b = BoundingBox(r.x.toFloat(), r.y.toFloat(), r.maxX.toFloat(), r.maxY.toFloat())
                OcrTextBlock(b, text, 1, b.height, listOf(listOf(OcrWord(b, text))))
            }
            return image to blocks
        } finally { g.dispose() }
    }

    private val georgiaPage = arrayOf("Reading" to "Georgia", "paragraph" to "Georgia", "details" to "Georgia")

    @Test fun aNewPageReturnsBeforeItsVoteWhichTheBackgroundTaskSettles() {
        val (image, blocks) = page(*georgiaPage)
        val typography = voter.forPage(image, blocks, 1f, 1f)

        assertFalse(typography.family.isInitialized(), "forPage waited for the vote")
        assertEquals(1, tasks.size)
        assertTrue(events.isEmpty())
        tasks.single().run()
        assertTrue(typography.family.isInitialized())
        assertEquals(georgia, typography.family.value)
        assertEquals(1, events.size)
    }

    @Test fun aConsumerAheadOfTheBackgroundTaskVotesOnceInlineAndTheLateTaskDoesNothing() {
        val (image, blocks) = page(*georgiaPage)
        val typography = voter.forPage(image, blocks, 1f, 1f)

        assertEquals(georgia, typography.contextFor(blocks.first()).family)
        tasks.single().run()
        assertEquals(georgia, typography.family.value)
        assertEquals(1, events.size, "$events")
    }

    @Test fun awaitFamilyReturnsTheVoteWithoutAnExecutorRunningIt() = runTest {
        val (image, blocks) = page(*georgiaPage)
        val typography = voter.forPage(image, blocks, 1f, 1f)

        assertEquals(georgia, typography.family.awaitFamily())
        assertEquals(georgia, typography.family.awaitFamily())
        tasks.single().run()
        assertEquals(1, events.size)
    }

    @Test fun oneFontVoteEventCarriesTheFamilyAndCountsButNoText() {
        val (image, blocks) = page(*georgiaPage)
        voter.forPage(image, blocks, 1f, 1f)
        tasks.single().run()

        val event = events.single()
        assertTrue(Regex("""event=font_vote family=${georgia.replace(' ', '_')} samples=3 voteMs=\d+ blockedMs=\d+ """ +
            """retained=false switched=true""").matches(event), event)
        assertTrue(georgiaPage.none { (text, _) -> text in event }, event)
    }

    @Test fun aRetainedStyleIsSettledBeforeForPageReturns() {
        val (first, old) = page(*georgiaPage)
        val (next, new) = page("Reading" to "Georgia", "paragraph" to "Consolas", "details" to "Consolas")
        val before = voter.forPage(first, old, 1f, 1f)
        tasks.single().run()
        assertEquals(georgia, before.family.value)

        val after = voter.forPage(next, new, 1f, 1f)
        assertTrue(after.family.isInitialized(), "the coordinator compares a retained page's family at once")
        assertEquals(consolas, after.family.value)
        assertEquals(1, tasks.size, "a retained vote runs before forPage returns, not in the background")
        assertEquals(2, events.size)
        assertTrue(events.last().endsWith("retained=true switched=true"), events.last())
    }

    @Test fun aContinuingPageKeepsItsVoteAndStartsNoOther() {
        val (image, blocks) = page(*georgiaPage)
        val first = voter.forPage(image, blocks, 1f, 1f)
        val again = voter.forPage(image, blocks.reversed(), 1f, 1f)

        assertTrue(first.family === again.family)
        assertEquals(1, tasks.size)
    }

    @Test fun aSupersededVoteIsSkippedInTheBackgroundButStillServesALateConsumer() {
        val (image, blocks) = page(*georgiaPage)
        val (other, otherBlocks) = page("paragraph" to "Consolas", "details" to "Consolas")
        val stale = voter.forPage(image, blocks, 1f, 1f)
        val current = voter.forPage(other, otherBlocks, 1f, 1f)
        assertEquals(2, tasks.size)

        tasks.first().run()
        assertFalse(stale.family.isInitialized(), "the background voted a page nobody shows any more")
        assertTrue(events.isEmpty())
        assertEquals(georgia, stale.family.value)
        tasks.last().run()
        assertEquals(consolas, current.family.value)
        assertEquals(2, events.size)
    }

    @Test fun theVoteUsesThePixelsOfItsFrameEvenIfTheImageChangesLater() {
        val (image, blocks) = page(*georgiaPage)
        val typography = voter.forPage(image, blocks, 1f, 1f)
        val g = image.createGraphics()
        try { g.color = Color.WHITE; g.fillRect(0, 0, image.width, image.height) } finally { g.dispose() }

        tasks.single().run()
        assertEquals(georgia, typography.family.value)
    }

    @Test fun aVoteThatDiesWithAnErrorStillSettlesForItsWaiters() {
        // Latin Extended letters no other test draws, so matching them renders cold masks.
        val (image, blocks) = page("ŧŋħĸŧŋ" to "Georgia")
        val typography = voter.forPage(image, blocks, 1f, 1f)
        GlyphMaskCache.renderProbe = { _, _ -> throw AssertionError("probe") }
        try {
            assertFailsWith<AssertionError> { tasks.single().run() }
        } finally {
            GlyphMaskCache.renderProbe = null
        }
        assertTrue(typography.family.isInitialized(), "a waiter would block forever")
        assertEquals(GlyphMaskCache.defaultFamily, typography.family.value)
    }

    @Test fun aPageWithoutSamplesKeepsTheDefaultFamilyWithoutAVote() {
        val blank = BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB)
        val typography = voter.forPage(blank, emptyList(), 1f, 1f)

        assertTrue(typography.family.isInitialized())
        assertEquals(GlyphMaskCache.defaultFamily, typography.family.value)
        assertTrue(tasks.isEmpty())
        assertTrue(events.isEmpty())
    }
}
