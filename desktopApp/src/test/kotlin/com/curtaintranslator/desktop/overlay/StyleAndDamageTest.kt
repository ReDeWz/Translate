package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.capture.OcrWord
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

    @Test fun sameInkRunsGroupAdjacentWordsAndKeepMinorityWeightInEitherDirection() {
        for (base in listOf(false, true)) {
            fill(Color.WHITE)
            val words = (0..3).map { word("Reading", 8 + it * 138, 50, if (it == 2) !base else base) }
            val p = assertNotNull(ReadingPatchBuilder.build(image, block(words), "Lecture Lecture Lecture Lecture", 1f, 1f))
            assertEquals(listOf(base, !base, base), p.runFonts.map { it.isBold })
            assertEquals("Lecture Lecture Lecture Lecture", p.lines.joinToString(" "))
        }
    }

    @Test fun threeTranslatedWordsKeepTheirStyleSlotsEvenIfTheFirstWordExpands() {
        fill(Color.WHITE)
        val words = listOf(word("Read", 12, 55), word("Read", 110, 55, true), word("Read", 214, 55))
        val p = assertNotNull(ReadingPatchBuilder.build(image, block(words), "Extraordinarily a b", 1f, 1f))
        for (w in words) {
            val b = w.bounds
            assertTrue((b.top.toInt() until b.bottom.toInt()).any { y ->
                (b.left.toInt() until b.right.toInt()).any { x -> pixel(p, x, y) == Color.BLACK.rgb }
            }, "a style slot was erased without drawing its translated word")
        }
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

    @Test fun ambiguousTwoTonePaperLeavesOnlyThatLineOriginal() {
        fill(Color.BLACK)
        fill(Color.WHITE, Rectangle(5, 4, 290, 51))
        val good = word("Reading", 16, 40)
        val bad = good.copy(bounds = good.bounds.copy(top = good.bounds.top + 40, bottom = good.bounds.bottom + 40))
        for (y in bad.bounds.top.toInt()-1..bad.bounds.bottom.toInt())
            for (x in bad.bounds.left.toInt()-1..bad.bounds.right.toInt())
                image.setRGB(x, y, if ((x+y) % 2 == 0) Color.WHITE.rgb else Color.BLACK.rgb)
        assertNull(ReadingPatchBuilder.build(image, block(listOf(bad)), "Livre", 1f, 1f))
        val combined = block(listOf(good), listOf(bad))
        val p = assertNotNull(ReadingPatchBuilder.build(image, combined, "Livre livre", 1f, 1f))
        assertTrue((good.bounds.left.toInt() until good.bounds.right.toInt()).any { x ->
            (good.bounds.top.toInt() until good.bounds.bottom.toInt()).any { y -> pixel(p, x, y) == Color.WHITE.rgb }
        })
        for (y in bad.bounds.top.toInt() until bad.bounds.bottom.toInt())
            for (x in bad.bounds.left.toInt() until bad.bounds.right.toInt())
                assertTrue(!p.box.contains(x, y) || pixel(p, x, y) == 0)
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
        val parts = ReadingPatchBuilder.separateInks(image, block(words), 1f, 1f)
        assertEquals(listOf("Read", "more"), parts.map { it.text })
        assertEquals(listOf(Color.WHITE.rgb, blue.rgb), parts.map {
            assertNotNull(ReadingPatchBuilder.build(image, it, "Lire", 1f, 1f)).lineInks.single()
        })
    }

    @Test fun anUnsafeMiddleWordDoesNotSuppressItsSafeNeighbours() {
        fill(Color.WHITE)
        val words = listOf(word("Read", 16, 55), word("this", 120, 55), word("now", 204, 55))
        val unsafe = words[1].bounds
        for (y in unsafe.top.toInt()-1..unsafe.bottom.toInt()) for (x in unsafe.left.toInt()-1..unsafe.right.toInt())
            image.setRGB(x, y, if ((x+y)%2 == 0) Color.BLACK.rgb else Color.WHITE.rgb)
        val parts = ReadingPatchBuilder.separateInks(image, block(words), 1f, 1f)
        assertEquals(listOf("Read", "this", "now"), parts.map { it.text })
        assertEquals(listOf(true, false, true), parts.map { ReadingPatchBuilder.build(image, it, "Lire", 1f, 1f) != null })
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

