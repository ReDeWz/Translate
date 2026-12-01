package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrLayoutGrouper
import com.curtaintranslator.desktop.capture.OcrRawLine
import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.capture.OcrWord
import com.curtaintranslator.desktop.service.TranslationQueue
import com.curtaintranslator.desktop.service.TranslationRoute
import com.curtaintranslator.desktop.service.provider
import com.curtaintranslator.desktop.service.readingCandidates
import com.curtaintranslator.desktop.translation.TranslationEngineType.FAST_WEB
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.LineThickness
import java.awt.Color
import java.awt.Font
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import kotlin.test.*

class StyleAndDamageTest {
    private val image = BufferedImage(800, 160, BufferedImage.TYPE_INT_RGB)
    private val frc = FontRenderContext(null, true, true)
    private val blue = Color(0x2C67C5)

    private fun fill(color: Color, rect: Rectangle = Rectangle(0, 0, image.width, image.height)) {
        val g = image.createGraphics()
        try { g.color = color; g.fill(rect) } finally { g.dispose() }
    }

    private fun word(text: String, x: Int, baseline: Int, bold: Boolean = false, color: Color = Color.BLACK): OcrWord {
        val font = Font("Georgia", if (bold) Font.BOLD else Font.PLAIN, 32)
        val shape = TextLayout(text, font, frc).getOutline(AffineTransform.getTranslateInstance(x.toDouble(), baseline.toDouble()))
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = color
            g.fill(shape)
        } finally { g.dispose() }
        val r = shape.bounds
        return OcrWord(BoundingBox(r.x.toFloat(), r.y.toFloat(), r.maxX.toFloat(), r.maxY.toFloat()), text)
    }

    private fun block(vararg rows: List<OcrWord>): OcrTextBlock {
        val words = rows.flatMap { it }
        val bounds = BoundingBox(words.minOf { it.bounds.left }, words.minOf { it.bounds.top },
            words.maxOf { it.bounds.right }, words.maxOf { it.bounds.bottom })
        return OcrTextBlock(bounds, words.joinToString(" ") { it.text }, rows.size, bounds.height/rows.size, rows.toList())
    }
    private fun pixel(p: ReadingPatch, x: Int, y: Int) = p.pixels.getRGB(x - p.box.x, y - p.box.y)

    @Test fun verbatimNumberFollowsTheNumberNotItsSourceSlot() {
        val numberMass = mutableListOf<Int>()
        for (base in listOf(false, true)) {
            fill(Color.WHITE)
            val b = block(listOf(word("Reading", 8, 50, base), word("153", 148, 50, !base),
                word("pages", 235, 50, base)))
            val p = assertNotNull(ReadingPatchBuilder.build(image, b, "153 fiches lues", 1f, 1f))
            assertEquals(listOf(!base, base), p.runFonts.map { it.isBold }.distinct())
            assertEquals(p.font.size2D, p.runFonts.map { it.size2D }.distinct().single())
            val noMatch = assertNotNull(ReadingPatchBuilder.build(image, b, "Total 1530", 1f, 1f))
            assertTrue(noMatch.runFonts.all { it.isBold == base })
            val number = assertNotNull(ReadingPatchBuilder.build(image, b, "153", 1f, 1f)).pixels
            numberMass += (0 until number.height).sumOf { y ->
                (0 until number.width).count { x -> number.getRGB(x, y) == Color.BLACK.rgb }
            }
        }
        assertTrue(numberMass.first() > numberMass.last(), "the bold number must draw more ink")
    }

    @Test fun noPositionalStyleGuessWhenTranslatedWordsChange() {
        fill(Color.WHITE)
        val words = listOf(word("Read", 12, 55), word("this", 110, 55, true), word("today", 214, 55))
        val p = assertNotNull(ReadingPatchBuilder.build(image, block(words), "Extraordinarily a b", 1f, 1f))
        assertTrue(p.runFonts.all { it == p.font && !it.isBold })
        assertEquals("Extraordinarily a b", p.lines.single())
    }

    @Test fun providerReceivesTheWholeStyledSentenceOnce() = kotlinx.coroutines.test.runTest {
        fill(Color.WHITE)
        val raw = OcrRawLine(listOf(word("Abre", 10, 52), word("el", 108, 52, bold = true),
            word("archivo", 156, 52, color = blue)))
        val b = OcrLayoutGrouper.groupLines(listOf(raw)).single()
        val candidates = readingCandidates(listOf(b), "es", "en")
        val calls = mutableListOf<List<String>>()
        TranslationQueue(this).resolve(TranslationRoute("es", "en", FAST_WEB), provider { keys ->
            calls += keys
            keys.associateWith { "Open the file" }
        }, candidates.filter { it.local == null }.map { it.block.text }) {}
        assertEquals(listOf(listOf("Abre el archivo")), calls)
    }

    @Test fun neighbouringFormLabelsResolveLocallyAsWholeBlocks() {
        fill(Color.WHITE)
        val blocks = listOf(block(listOf(word("Ordenar", 10, 35), word("por", 170, 35))),
            block(listOf(word("Filtrar", 10, 75))), block(listOf(word("Orden", 260, 75))),
            block(listOf(word("Estado", 260, 115))))
        assertEquals(listOf("Sort by", "Filter", "Order", "Status"),
            readingCandidates(blocks, "es", "en").map { it.local })
    }

    @Test fun reflowAcrossUnequalSlotsUsesOneSizeAndABoundedWidthScale() {
        fill(Color.WHITE)
        val b = block(listOf(word("Reading", 10, 51), word("now", 152, 51)),
            listOf(word("Reading", 30, 94)))
        val cache = PatchReuse()
        fun render(n: Int) = ReadingPatchBuilder.build(image, b, List(n) { "tall" }.joinToString(" "), 1f, 1f, cache)
        val base = assertNotNull(render(1))
        fun cases() = (5..24).asSequence().mapNotNull { n -> render(n)?.let { n to it } }
        val natural = cases().first { (_, p) -> p.lines.all { it.isNotEmpty() } && p.font == base.font }
        assertTrue(natural.second.lines.joinToString(" ").length > b.text.length)
        val shrunk = cases().first { (_, p) -> p.font.size2D < base.font.size2D - 1f }
        assertEquals(0.85, shrunk.second.minWidthScale, 0.001)
        for ((n, p) in listOf(natural, shrunk)) {
            assertTrue(p.runFonts.all { it.size2D == p.font.size2D })
            assertEquals(List(n) { "tall" }.joinToString(" "), p.lines.joinToString(" "))
            val heights = b.lines.map { row ->
                (row.minOf { it.bounds.top }.toInt() until row.maxOf { it.bounds.bottom }.toInt()).count { y ->
                    (0 until p.pixels.width).any { x -> p.pixels.getRGB(x, y - p.box.y) == Color.BLACK.rgb }
                }
            }
            assertTrue(heights.min() > 0 && heights.max() - heights.min() <= 2, "unequal 'tall' ink heights: $heights")
        }
        assertNull(render(100))
    }

    @Test fun darkPaperCoversTheChipButDoesNotRecolourTranslatedWords() {
        val bg = Color(25, 26, 29)
        fill(bg)
        val chip = image.createGraphics()
        try {
            chip.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            chip.color = Color(65, 66, 72)
            chip.fillRoundRect(165, 19, 77, 38, 18, 18)
        } finally { chip.dispose() }
        val words = listOf(word("Reading", 10, 50, color = Color.WHITE),
            word("153", 173, 50, bold = true, color = blue), word("pages", 270, 50, color = Color.WHITE))
        val cache = PatchReuse()
        val b = block(words)
        fun render(target: String) = assertNotNull(ReadingPatchBuilder.build(image, b, target, 1f, 1f, cache))
        val p = render("Few")
        val warmed = GlyphMaskCache.rasterAllocations
        assertSame(p.pixels, render("Few").pixels)
        render("Other pages")
        assertEquals(warmed, GlyphMaskCache.rasterAllocations)
        assertEquals(listOf(Color.WHITE.rgb), p.lineInks)
        assertTrue((165..241).all { x -> (p.box.y until p.box.y + p.box.height).all { y ->
            pixel(p, x, y) == bg.rgb
        } }, "the source chip must not show through the reflowed line")
        assertTrue((0 until p.pixels.width).any { x ->
            (0 until p.pixels.height).any { y -> p.pixels.getRGB(x, y) == Color.WHITE.rgb }
        })
    }

    private fun listItem(dark: Boolean): OcrTextBlock {
        val paper = if (dark) Color(28, 29, 32) else Color.WHITE
        val ink = if (dark) Color.WHITE else Color.BLACK
        fill(paper)
        val bullet = word("•", 4, 55, color = ink)
        val label = word("Note:", 30, 55, bold = true, color = ink)
        val body = word("paragraph", 150, 55, color = ink)
        // One OCR word straddles the boundary between two foreground colours.
        val half = body.bounds
        val g = image.createGraphics()
        try {
            g.clip = Rectangle(half.left.toInt(), half.top.toInt(), half.width.toInt() / 2, half.height.toInt())
            g.color = paper; g.fill(g.clip)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.color = blue
            g.fill(TextLayout("paragraph", Font("Georgia", Font.PLAIN, 32), frc)
                .getOutline(AffineTransform.getTranslateInstance(150.0, 55.0)))
        } finally { g.dispose() }
        val regular = word("continues", 340, 55, color = ink)
        fill(if (dark) Color.DARK_GRAY else Color.LIGHT_GRAY, Rectangle(510, 22, 79, 43))
        val code = word("153", 517, 55, color = ink)
        return block(listOf(bullet, label, body, regular, code))
    }

    @Test fun mixedListItemTranslatesAsOneBlockInBothThemes() {
        for (dark in listOf(true, false)) {
            val b = listItem(dark)
            for (separator in listOf(":", "—")) {
                val target = "First try$separator it works"
                val p = assertNotNull(ReadingPatchBuilder.build(image, b, target, 1f, 1f))
                assertEquals(target, p.lines.joinToString(" "))
                assertFalse(p.font.isBold)
                assertEquals(listOf(true, false), p.runFonts.map { it.isBold }.distinct())
                // Translating the paragraph must also erase the original blue letter strokes.
                for (y in p.box.y until p.box.y+p.box.height) for (x in p.box.x until p.box.x+p.box.width)
                    if (image.getRGB(x,y) == blue.rgb) assertEquals(255,pixel(p,x,y) ushr 24)
            }
            val unlabelled = assertNotNull(ReadingPatchBuilder.build(image, b, "Note the result", 1f, 1f))
            assertTrue(unlabelled.runFonts.none { it.isBold })
        }
    }

    @Test fun oneContaminatedSideOnEveryWordStillHasIndependentPaperEvidence() {
        fill(Color.DARK_GRAY)
        val row = listOf(word("Note:", 10, 52, bold = true, color = Color.WHITE),
            word("paragraph", 150, 52, color = Color.WHITE))
        for (w in row) {
            val r = w.bounds
            fill(blue, Rectangle(r.left.toInt(), r.top.toInt() - 1, r.width.toInt(), 1))
        }
        assertNotNull(ReadingPatchBuilder.build(image, block(row), "Try: this", 1f, 1f))
    }

    @Test fun colouredLabelKeepsItsInkOnlyUpToTheTranslatedDelimiter() {
        fill(Color.WHITE)
        val b = block(listOf(word("Nota—", 12, 52, color = blue), word("paragraph", 160, 52)))
        val p = assertNotNull(ReadingPatchBuilder.build(image, b, "First try:ok", 1f, 1f))
        assertEquals(listOf(blue.rgb, Color.BLACK.rgb), p.lineInks)
        val plain = assertNotNull(ReadingPatchBuilder.build(image, b, "No label", 1f, 1f))
        assertEquals(listOf(Color.BLACK.rgb), plain.lineInks)
    }

    @Test fun bodyWeightCountsCharactersAcrossInkColours() {
        fill(Color.WHITE)
        val b = block(listOf(word("Heading:", 10, 52, bold = true), word("ink", 210, 52),
            word("pages", 290, 52, color = blue), word("more", 420, 52, color = Color.RED)))
        val p = assertNotNull(ReadingPatchBuilder.build(image, b, "Title: body", 1f, 1f))
        assertFalse(p.font.isBold)
        assertEquals(listOf(true, false), p.runFonts.map { it.isBold }.distinct())
        assertEquals(listOf(Color.BLACK.rgb), p.lineInks)
    }

    @Test fun ditheringAndGradientInsideACleanRimAreStillUnsafe() {
        for (gradient in listOf(false, true)) {
            fill(Color.WHITE)
            val w = word("Panel", 24, 55)
            val r = w.bounds
            for (x in r.left.toInt() until r.right.toInt()) for (y in r.top.toInt() until r.bottom.toInt()) {
                val color = if (gradient) Color((x - r.left.toInt()) * 255 / r.width.toInt(), 30, 80)
                    else if ((x + y) % 2 == 0) blue else Color.WHITE
                image.setRGB(x, y, color.rgb)
            }
            assertNull(ReadingPatchBuilder.build(image, block(listOf(w)), "Text", 1f, 1f))
        }
    }

    @Test fun selectionUnderOneWordIsNotFlattenedIntoThePage() {
        fill(Color.WHITE)
        val first = word("Reading", 8, 52)
        fill(blue, Rectangle(162, 20, 82, 40))
        val selected = word("this", 168, 52, color = Color.WHITE)
        val last = word("paragraph", 265, 52)
        assertNull(ReadingPatchBuilder.build(image, block(listOf(first, selected, last)), "Read", 1f, 1f))
    }

    @Test fun aContinuousNeutralSelectionIsNotTwoIndependentCodeChips() {
        fill(Color.WHITE)
        val first = word("Reading", 8, 52)
        fill(Color.LIGHT_GRAY, Rectangle(162, 20, 183, 40))
        val selected = listOf(word("this", 168, 52), word("word", 250, 52))
        val last = word("paragraph", 460, 52)
        assertNull(ReadingPatchBuilder.build(image, block(listOf(first) + selected + last), "Read", 1f, 1f))
    }

    @Test fun anExtraLineRequiresBothClearPixelsAndClearOcrGeometry() {
        fill(Color.WHITE)
        val b = block(listOf(word("Reading", 8, 52)))
        val free = PatchContext(bottomLimit = image.height)
        val cache = PatchReuse()
        fun render(n: Int, context: PatchContext) = ReadingPatchBuilder.build(image, b,
            List(n) { "tall" }.joinToString(" "), 1f, 1f, context, cache)
        val base = assertNotNull(render(1, free))
        val close = PatchContext(bottomLimit = base.box.maxY.toInt() + 2)
        val (n, expanded) = (2..12).firstNotNullOf { n ->
            render(n, free)?.takeIf { it.lines.size == 2 && render(n, close) != null }?.let { n to it }
        }
        assertEquals(base.font.size2D, expanded.font.size2D)
        assertTrue(expanded.runFonts.all { it.size2D == base.font.size2D })
        val heights = (0 until expanded.pixels.height).filter { y ->
            (0 until expanded.pixels.width).any { x -> expanded.pixels.getRGB(x, y) == Color.BLACK.rgb }
        }.partition { it < base.box.height }
        assertTrue(heights.second.isNotEmpty())
        assertTrue(kotlin.math.abs(heights.first.size - heights.second.size) <= 2)
        val small = assertNotNull(render(n, close))
        assertTrue(small.font.size2D < base.font.size2D && small.minWidthScale >= 0.85)
        assertEquals(base.box, small.box)
        fill(blue, Rectangle(base.box.x, base.box.maxY.toInt() + 2, 1, 1))
        assertEquals(small.box, assertNotNull(render(n, free)).box, "cached overflow covered a new mark")
    }

    @Test fun allBlocksUseThePageVoteIncludingVerbatimRuns() {
        fill(Color.WHITE)
        val body = block(listOf(word("Reading", 10, 55)))
        val second = block(listOf(word("pages", 12, 100)))
        val g = image.createGraphics()
        val shape = TextLayout("123", Font("Consolas", Font.PLAIN, 32), frc)
            .getOutline(AffineTransform.getTranslateInstance(400.0, 100.0))
        try { g.color = Color.BLACK; g.fill(shape) } finally { g.dispose() }
        val r = shape.bounds
        val code = block(listOf(OcrWord(BoundingBox(r.x.toFloat(), r.y.toFloat(), r.maxX.toFloat(), r.maxY.toFloat()), "123")))
        val blocks = listOf(code, body, second)
        val voter = FontFamilyVote()
        val page = voter.forPage(image, blocks, 1f, 1f)
        val rendered = blocks.map { b -> assertNotNull(ReadingPatchBuilder.build(image, b, b.text, 1f, 1f, page.contextFor(b))) }
        assertEquals(1, rendered.flatMap { it.runFonts }.map { it.family }.distinct().size)
        assertEquals(Font("Georgia", Font.PLAIN, 32).family, rendered.last().font.family)
        assertEquals(second.bounds.top.toInt(), page.contextFor(body).bottomLimit)
        assertSame(page.family, voter.forPage(image, blocks.reversed(), 1f, 1f).family)
        assertNotSame(page.family, voter.forPage(image, listOf(code), 1f, 1f).family)
    }

    @Test fun rejectionEventContainsOnlyTheReasonCodeAndAggregateMeasurements() {
        fill(Color.WHITE)
        val b = block(listOf(word("Secret", 10, 52)))
        val r = b.bounds
        for (y in r.top.toInt()-1..r.bottom.toInt()) for (x in r.left.toInt()-1..r.right.toInt())
            image.setRGB(x, y, if ((x + y) % 2 == 0) blue.rgb else Color.WHITE.rgb)
        var event = ""
        assertNull(ReadingPatchBuilder.build(image, b, "Private", 1f, 1f, PatchContext(),
            onDiagnostic = { event = it.logEvent() }))
        assertTrue(Regex("""event=patch_rejected reason=paper lines=1 chars=6 inks=\d+ paperShare=[0-9.]+ rimFlat=(true|false)""")
            .matches(event), event)
    }

    @Test fun moderateExpansionCondensesWidthBeforeSacrificingCapHeight() {
        fill(Color.WHITE)
        val b = block(listOf(word("TEST", 20, 55)))
        fun inkHeight(text: String): Int {
            val p = assertNotNull(ReadingPatchBuilder.build(image, b, text, 1f, 1f))
            assertEquals(listOf(text), p.lines)
            return (0 until p.pixels.height).count { y ->
                (0 until p.pixels.width).any { x -> p.pixels.getRGB(x, y) == Color.BLACK.rgb }
            }
        }
        assertTrue(inkHeight("TESTS") >= inkHeight("TEST") - 1)
    }

    @Test fun inversePaperAndInlineLinkKeepTheirObservedEndpointsEvenForDirectParagraphBuild() {
        val paper = Color(24, 24, 24)
        fill(paper)
        val words = listOf(word("Read", 10, 50, color = Color.WHITE), word("site", 110, 50, color = blue),
            word("now", 185, 50, color = Color.WHITE))
        val p = assertNotNull(ReadingPatchBuilder.build(image, block(words), "Lire site ici", 1f, 1f))
        assertEquals(listOf(Color.WHITE.rgb, blue.rgb, Color.WHITE.rgb), p.lineInks)
        for (color in listOf(paper, blue, Color.WHITE)) assertTrue((0 until p.pixels.width).any { x ->
            (0 until p.pixels.height).any { y -> p.pixels.getRGB(x, y) == color.rgb }
        })
    }

    @Test fun ambiguousTwoTonePaperLeavesTheEntireBlockOriginal() {
        fill(Color.BLACK)
        fill(Color.WHITE, Rectangle(5, 4, 290, 51))
        val good = word("Reading", 16, 40)
        val bad = good.copy(bounds = good.bounds.copy(top = good.bounds.top + 40, bottom = good.bounds.bottom + 40))
        for (y in bad.bounds.top.toInt()-1..bad.bounds.bottom.toInt())
            for (x in bad.bounds.left.toInt()-1..bad.bounds.right.toInt())
                image.setRGB(x, y, if ((x+y) % 2 == 0) Color.WHITE.rgb else Color.BLACK.rgb)
        fun assertPaperRejected(b: OcrTextBlock, text: String) {
            var reason: String? = null
            assertNull(ReadingPatchBuilder.build(image, b, text, 1f, 1f) { reason = it })
            assertEquals("paper", reason)
        }
        assertPaperRejected(block(listOf(bad)), "Livre")
        val combined = block(listOf(good), listOf(bad))
        assertPaperRejected(combined, "Livre livre")
        // Even a numerical white majority (~62.5%) and a flat neighbouring line
        // don't make this mottled field a glyph. It still lacks corroborating sides.
        val r = bad.bounds
        for (x in r.left.toInt() until r.right.toInt() step 4) {
            for (y in r.top.toInt() - 1..r.bottom.toInt()) image.setRGB(x, y, Color.WHITE.rgb)
        }
        assertPaperRejected(combined, "Livre livre")
    }

    @Test fun broadTextureBetweenSafeWordsIsNotASafeLineMask() {
        fill(Color.WHITE)
        val good = listOf(word("Reading", 10, 48))
        val bad = listOf(word("Read", 10, 98), word("this", 200, 98))
        for (x in 100..180) for (y in 72..98)
            image.setRGB(x, y, if ((x + y) % 2 == 0) blue.rgb else Color.BLACK.rgb)
        assertNull(ReadingPatchBuilder.build(image, block(good, bad), "Lire ce texte", 1f, 1f))
    }

    @Test fun balloonBorderInWordGapIsNotPaintedAndChangingItInvalidatesTheSprite() {
        fill(Color.BLACK)
        fill(Color.WHITE, Rectangle(12, 12, 222, 44))
        val b = block(listOf(word("Read", 18, 47), word("more", 130, 47)))
        val cache = PatchReuse()
        fun render() = assertNotNull(ReadingPatchBuilder.build(image, b, "BBBBBBBBBBBB", 1f, 1f, cache))
        val clean = render()
        fill(Color.BLACK, Rectangle(106, 12, 7, 44))
        val changed = render()
        assertNotSame(clean.pixels, changed.pixels)
        for (x in 106..112) for (y in changed.box.y until changed.box.y + changed.box.height)
            assertEquals(0, pixel(changed, x, y), "artwork in the gap at ($x,$y)")
    }

    @Test fun aContinuousPanelStrokeThroughAWordIsNotErasedAsInk() {
        fill(Color.WHITE)
        val w = word("Reading", 30, 55)
        val x = ((w.bounds.left + w.bounds.right) / 2f).toInt()
        fill(Color.BLACK, Rectangle(x, 0, 2, image.height))
        assertNull(ReadingPatchBuilder.build(image, block(listOf(w)), "Lecture", 1f, 1f))
    }

    @Test fun isolatedStatusDotInsideWordSurvivesActualCompositing() {
        fill(Color.WHITE)
        val ink = word("Reading", 30, 55)
        val right = ink.bounds.right.toInt()
        val w = ink.copy(bounds = ink.bounds.copy(right = right + 12f))
        val dot = Rectangle(right + 4, w.bounds.top.toInt() + 4, 4, 4)
        val block = block(listOf(w))
        assertNotNull(ReadingPatchBuilder.build(image, block, "Read", 1f, 1f))
        val fringe = Color(255,249,249)
        fill(fringe,Rectangle(dot).apply { grow(1,1) })
        fill(Color.RED, dot)
        val patch = assertNotNull(ReadingPatchBuilder.build(image, block, "Reading list", 1f, 1f))
        assertEquals(listOf("Reading list"),patch.lines)
        val g = image.createGraphics()
        try { g.drawImage(patch.pixels, patch.box.x, patch.box.y, null) } finally { g.dispose() }
        for (y in dot.y-1..dot.y+dot.height) for (x in dot.x-1..dot.x+dot.width)
            assertEquals(if (dot.contains(x,y)) Color.RED.rgb else fringe.rgb, image.getRGB(x,y), "Status dot at ($x,$y)")
        for (y in patch.box.y until patch.box.y+patch.box.height) if (y !in dot.y-1..dot.y+dot.height)
            assertEquals(Color.WHITE.rgb,image.getRGB(dot.x,y),"Translated lettering crossed the icon column")
    }

    @Test fun thinLetterKeepsItsInkWhenAnAdjacentStatusDotWinsTheColourVote() {
        val w = OcrWord(BoundingBox(30f,32f,80f,48f),"I")
        for (dotX in listOf(44,63)) {
            fill(Color.WHITE)
            fill(Color.BLACK,Rectangle(55,32,1,16))
            val dot = Rectangle(dotX,37,5,5)
            fill(Color.RED,dot) // 25 red pixels vs only 16 black glyph pixels.
            val patch = assertNotNull(ReadingPatchBuilder.build(image,block(listOf(w)),"It",1f,1f))
            assertEquals(listOf("It"),patch.lines)
            assertEquals(listOf(Color.BLACK.rgb),patch.lineInks,"Only the letter owns the translated ink")
            val g = image.createGraphics()
            try { g.drawImage(patch.pixels,patch.box.x,patch.box.y,null) } finally { g.dispose() }
            for (y in dot.y until dot.y+dot.height) for (x in dot.x until dot.x+dot.width)
                assertEquals(Color.RED.rgb,image.getRGB(x,y),"Status dot at ($x,$y)")
        }
    }

    @Test fun aSingleClippedGlyphCornerIsNotAStrokeAcrossTheWord() {
        fill(Color.WHITE)
        val w = word("Reading", 30, 55)
        val r = w.bounds
        fill(Color.BLACK, Rectangle(r.left.toInt() - 1, r.top.toInt() - 1, 2, 2))
        assertNotNull(ReadingPatchBuilder.build(image, block(listOf(w)), "Read", 1f, 1f))
    }

    @Test fun aBlackRimOutsideAWhiteWordIsNotEvidenceForBlackPaper() {
        fill(Color.WHITE)
        val w = word("Reading", 30, 55)
        val b = w.bounds
        val g = image.createGraphics()
        try {
            g.color = Color.BLACK
            g.drawRect(b.left.toInt()-1, b.top.toInt()-1, b.width.toInt()+1, b.height.toInt()+1)
        } finally { g.dispose() }
        assertNull(ReadingPatchBuilder.build(image, block(listOf(w)), "Lecture", 1f, 1f))
    }

    @Test fun strongInteriorAgreementRecoversPaperAndInkWithoutAFlatRim() {
        val bg = Color(24, 24, 24)
        fill(bg)
        val words = listOf(word("Read", 16, 52, color = Color.WHITE), word("more", 130, 52, color = blue)).map {
            it.copy(bounds = it.bounds.copy(top = it.bounds.top-6, bottom = it.bounds.bottom+6,
                left = it.bounds.left-5, right = it.bounds.right+5))
        }
        for (w in words) for (x in w.bounds.left.toInt() until w.bounds.right.toInt() step 2)
            image.setRGB(x, w.bounds.top.toInt()-1, Color.RED.rgb)
        val patch = assertNotNull(ReadingPatchBuilder.build(image, block(words), "Read more", 1f, 1f))
        assertEquals(listOf(Color.WHITE.rgb, blue.rgb), patch.lineInks)
    }

    @Test fun dominantBlockPaperRescuesATightWordWithAnInconclusiveLocalRim() {
        fill(Color.WHITE)
        val words = listOf(word("Reading", 10, 52), word("153", 170, 36, bold = true))
        val r = words.last().bounds
        // Disagree along one horizontal rim only. This is not a stroke through the word.
        for (x in r.left.toInt() until r.right.toInt())
            image.setRGB(x, r.top.toInt() - 1, Color.RED.rgb)
        val patch = assertNotNull(ReadingPatchBuilder.build(image, block(words), "Read 153", 1f, 1f))
        assertEquals(listOf("Read 153"), patch.lines)
        assertEquals(255, pixel(patch, 160, r.top.toInt()) ushr 24)
    }

    @Test fun anUnsafeMiddleWordRejectsItsWholeLine() {
        fill(Color.WHITE)
        val words = listOf(word("Read", 16, 55), word("this", 120, 55), word("now", 204, 55))
        val unsafe = words[1].bounds
        for (y in unsafe.top.toInt()-1..unsafe.bottom.toInt()) for (x in unsafe.left.toInt()-1..unsafe.right.toInt())
            image.setRGB(x, y, if ((x+y)%2 == 0) Color.BLACK.rgb else Color.WHITE.rgb)
        assertNull(ReadingPatchBuilder.build(image, block(words), "Lire ce texte", 1f, 1f))
    }

    @Test fun cacheIgnoresOnlyTheTransparentInterlineGutter() {
        fill(Color.WHITE)
        val first = word("Reading", 10, 51)
        val next = word("Reading", 12, 94)
        val b = block(listOf(first), listOf(next))
        val cache = PatchReuse()
        fun render() = assertNotNull(ReadingPatchBuilder.build(image, b, "Lecture lecture", 1f, 1f, cache))
        val a = render()
        image.setRGB(20, first.bounds.bottom.toInt()+3, Color.RED.rgb)
        assertSame(a.pixels, render().pixels)
        image.setRGB(20, first.bounds.bottom.toInt(), Color.BLUE.rgb)
        assertNotSame(a.pixels, render().pixels)
    }

    @Test fun warmedGlyphsNeedNoCandidateRastersEvenForANewWordOrderAndTranslation() {
        fill(Color.WHITE)
        fun build(text: String, target: String) {
            fill(Color.WHITE)
            val b = block(listOf(word(text, 15, 55)))
            assertNotNull(ReadingPatchBuilder.build(image, b, target, 1f, 1f))
        }
        build("read", "lire")
        val before = GlyphMaskCache.rasterAllocations
        assertTrue(before > 0)
        build("dear", "cher")
        assertEquals(before, GlyphMaskCache.rasterAllocations)
    }

    @Test fun dividerGlowAndOverlappingPatchesMatchAFullPaintAfterBandAndDirectionChanges() {
        val dirty = mutableListOf<Rectangle>()
        val canvas = object : CurtainCanvasComponent(120f) {
            override fun repaint(r: Rectangle) { dirty.add(Rectangle(r)) }
        }
        canvas.setSize(160, 120)
        val target = BufferedImage(160, 120, BufferedImage.TYPE_INT_ARGB)
        val sprite = BufferedImage(23, 40, BufferedImage.TYPE_INT_RGB)
        val top = BufferedImage(23, 40, BufferedImage.TYPE_INT_RGB)
        val g = top.createGraphics()
        try { g.color = blue; g.fillRect(0, 0, 23, 40) } finally { g.dispose() }
        val patches = listOf(ReadingPatch(sprite, Rectangle(11, 40, 23, 40), emptyList()),
            ReadingPatch(top, Rectangle(15, 48, 23, 40), emptyList()))
        fun compareToFullPaint() {
            val actual = target.createGraphics()
            try { for (r in dirty) { actual.clip = r; canvas.paint(actual) } } finally { actual.dispose(); dirty.clear() }
            val reference = BufferedImage(160, 120, BufferedImage.TYPE_INT_ARGB)
            val full = reference.createGraphics()
            try { canvas.paint(full) } finally { full.dispose() }
            assertContentEquals(reference.getRGB(0, 0, 160, 120, null, 0, 160),
                target.getRGB(0, 0, 160, 120, null, 0, 160))
        }
        canvas.setPatches(patches, listOf(0, 0), 1f, 1f)
        canvas.updateCurtain(60.5f, CurtainDirection.BAND_ONLY, 35f, false, blue.rgb, LineThickness.MEDIUM)
        compareToFullPaint()
        canvas.setPatches(patches, listOf(0, null), 1f, 1f)
        compareToFullPaint()
        canvas.updateCurtain(68.25f, CurtainDirection.BELOW_TRANSLATED, 24f, false, Color.RED.rgb, LineThickness.THIN)
        compareToFullPaint()
        canvas.updateCurtain(68.25f, CurtainDirection.BELOW_TRANSLATED, 24f, true, 0, LineThickness.THIN)
        compareToFullPaint()
    }

    @Test fun partialRepaintClearsMovedHiddenAndCurtainClippedPixelsWithoutRepaintingUnchangedUpdates() {
        val dirty = mutableListOf<Rectangle>()
        val canvas = object : CurtainCanvasComponent(100f) {
            override fun repaint(r: Rectangle) { dirty.add(Rectangle(r)) }
        }
        canvas.setSize(100, 100)
        canvas.updateCurtain(60f, CurtainDirection.ABOVE_TRANSLATED, 20f, true, 0, LineThickness.THIN)
        val pixels = BufferedImage(12, 12, BufferedImage.TYPE_INT_RGB)
        val patches = listOf(ReadingPatch(pixels, Rectangle(8, 8, 12, 12), emptyList()))
        val target = BufferedImage(100, 100, BufferedImage.TYPE_INT_ARGB)
        fun paintDamage() {
            val g = target.createGraphics()
            try { for (r in dirty) { g.clip = r; canvas.paint(g) } } finally { g.dispose(); dirty.clear() }
        }
        canvas.setPatches(patches, listOf(0), 1.25f, 1.25f)
        paintDamage()
        assertEquals(Color.BLACK.rgb, target.getRGB(11, 11))
        canvas.setPatches(patches, listOf(20), 1.25f, 1.25f)
        assertEquals(Rectangle(10, 10, 15, 40), dirty.single())
        paintDamage()
        assertEquals(0, target.getRGB(11, 11))
        assertEquals(Color.BLACK.rgb, target.getRGB(11, 49))
        canvas.setPatches(patches, listOf(20), 1.25f, 1.25f)
        canvas.updateCurtain(60f, CurtainDirection.ABOVE_TRANSLATED, 20f, true, 0, LineThickness.THIN)
        assertTrue(dirty.isEmpty())
        canvas.updateCurtain(40f, CurtainDirection.ABOVE_TRANSLATED, 20f, true, 0, LineThickness.THIN)
        paintDamage()
        assertEquals(0, target.getRGB(11, 40))
        assertEquals(Color.BLACK.rgb, target.getRGB(11, 39))
        canvas.setPatches(patches, listOf(null), 1.25f, 1.25f)
        paintDamage()
        assertEquals(0, target.getRGB(11, 39))
    }
}
