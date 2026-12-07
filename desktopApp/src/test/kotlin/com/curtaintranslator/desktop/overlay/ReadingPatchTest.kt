package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Color
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.random.Random
import kotlin.test.*
import org.junit.Assume.assumeFalse

class ReadingPatchTest {
    @Test fun inlineLinkStaysBlueBetweenTwoWhitePhrasesAndLowContrastGraySurvives() {
        val bg = Color(24,24,24)
        val blue = Color(44,103,197)
        fun render(colors: List<Color>): Pair<BufferedImage,OcrTextBlock> {
            val img = BufferedImage(230,50,BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            val words = try {
                g.color = bg; g.fillRect(0,0,230,50)
                g.font = java.awt.Font("Segoe UI",java.awt.Font.PLAIN,17)
                g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING,java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                var x = 5
                colors.mapIndexed { i,color ->
                    val source = listOf("Read","website","today")[i]
                    g.color = color; g.drawString(source,x,32)
                    val r = g.font.createGlyphVector(g.fontRenderContext,source).getPixelBounds(g.fontRenderContext,x.toFloat(),32f)
                    x += g.fontMetrics.stringWidth(source)+6
                    OcrWord(BoundingBox(r.x.toFloat(),r.y.toFloat(),r.maxX.toFloat(),r.maxY.toFloat()),source)
                }
            } finally { g.dispose() }
            return img to OcrLayoutGrouper.groupLines(listOf(OcrRawLine(words))).single()
        }
        val shades = listOf(Color.WHITE,blue,Color.WHITE)
        val (img,b) = render(shades)
        val p = assertNotNull(ReadingPatchBuilder.build(img,b,"Lire website ici",1f,1f))
        assertEquals(shades.map { it.rgb }, p.lineInks)
        for (ink in shades) assertTrue((0 until p.pixels.width).any { x ->
            (0 until p.pixels.height).any { y -> p.pixels.getRGB(x,y) == ink.rgb }
        })
        val translated = assertNotNull(ReadingPatchBuilder.build(img,b,"Lire ce site",1f,1f))
        assertEquals(listOf(Color.WHITE.rgb), translated.lineInks)
        val gray = Color(41,41,41)
        val (subtle,mono) = render(List(3) { gray })
        assertEquals(gray.rgb,assertNotNull(ReadingPatchBuilder.build(subtle,mono,"Lecture",1f,1f)).lineInks.single())
    }

    private fun word(s: String, x: Int, y: Int, w: Int) =
        OcrWord(BoundingBox(x.toFloat(), y.toFloat(), (x+w).toFloat(), (y+14).toFloat()), s)

    @Test fun irregularBalloonOnlyErasesWordsAndPreservesTheCompleteTranslation() {
        val img = BufferedImage(150, 80, BufferedImage.TYPE_INT_RGB)
        val rows = listOf(listOf(word("Buenos", 18, 18, 40), word("días", 64, 18, 25)), listOf(word("lectora", 31, 38, 44)))
        val g = img.createGraphics()
        try {
            g.color = Color.WHITE
            for (w in rows.flatten()) {
                val b = w.bounds
                g.fillRect(b.left.toInt()-1, b.top.toInt()-1, b.width.toInt()+2, b.height.toInt()+2)
                g.color = Color.BLACK
                g.drawString(w.text, b.left, b.bottom-1)
                g.color = Color.WHITE
            }
        } finally { g.dispose() }
        val block = OcrLayoutGrouper.groupLines(rows.map(::OcrRawLine)).single()
        val translation = "Good morning, reader!"
        val patch = assertNotNull(ReadingPatchBuilder.build(img, block, translation, 1f, 1f))
        assertEquals(translation, patch.lines.filter { it.isNotBlank() }.joinToString(" "))
        assertEquals(Rectangle(18,18,71,34), patch.box)
        for (x in 0 until patch.pixels.width) for (y in 14 until 20)
            assertEquals(0, patch.pixels.getRGB(x,y), "art between lines was painted")
        assertEquals(0, patch.pixels.getRGB(1, 24), "border left of shorter second line")
        assertTrue((0 until 14).any { y -> (0 until 40).any { x -> patch.pixels.getRGB(x,y) == Color.WHITE.rgb } })
    }

    @Test fun centeredMangaLinesLeaveTheBalloonAndArtworkOutsideTheSlotsUntouched() {
        val image = BufferedImage(200, 125, BufferedImage.TYPE_INT_RGB)
        val rows = listOf(listOf(word("Buenos", 55, 42, 42), word("días", 106, 42, 39)),
            listOf(word("lectora", 77, 62, 46)))
        val g = image.createGraphics()
        try {
            g.color = Color.WHITE; g.fillOval(22, 12, 156, 100)
            g.color = Color.BLACK; g.drawOval(26, 16, 148, 92)
            for (w in rows.flatten()) g.drawString(w.text, w.bounds.left, w.bounds.bottom - 1)
        } finally { g.dispose() }
        val slots = listOf(Rectangle(55, 42, 90, 14), Rectangle(77, 62, 46, 14))
        val block = OcrLayoutGrouper.groupLines(rows.map(::OcrRawLine)).single()
        val p = assertNotNull(ReadingPatchBuilder.build(image, block, "Hi", 1f, 1f))
        val composed = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val out = composed.createGraphics()
        try { out.drawImage(image, 0, 0, null); out.drawImage(p.pixels, p.box.x, p.box.y, null) }
        finally { out.dispose() }
        for (y in 0 until image.height) for (x in 0 until image.width) if (slots.none { it.contains(x, y) })
            assertEquals(image.getRGB(x, y), composed.getRGB(x, y))
        val slot = slots.first()
        assertEquals(1.0, p.minWidthScale, "the short replacement should not need condensation")
        // A narrow antialiased stem need not contain a pure black pixel. Measure the
        // visible ink's outer edges in the same continuous coordinates as the slot.
        val ink = (slot.x until slot.x + slot.width).filter { x ->
            (slot.y until slot.y + slot.height).any { y -> (composed.getRGB(x, y) and 255) < 240 }
        }
        assertTrue(ink.isNotEmpty())
        assertEquals(slot.centerX, (ink.first() + ink.last() + 1) / 2.0, 1.5,
            "ink columns ${ink.first()}..${ink.last()}, font=${p.font}")
        assertTrue((77 until 123).all { x -> (62 until 76).all { y -> composed.getRGB(x, y) == Color.WHITE.rgb } })
    }

    @Test fun partialScanKeepsOnlyIdenticalPatchesOfTheSameLanguage() {
        assumeFalse("needs a desktop session", java.awt.GraphicsEnvironment.isHeadless())
        val monitor = MonitorEnumerator.listMonitors().first()
        fun probe(img: BufferedImage) = Probe(CapturedFrame(img, monitor, 1f, 1f), System.nanoTime())
        val image = BufferedImage(150, 100, BufferedImage.TYPE_INT_RGB)
        val next = BufferedImage(150, 100, BufferedImage.TYPE_INT_RGB)
        val p = ReadingPatch(BufferedImage(30, 14, BufferedImage.TYPE_INT_RGB), Rectangle(5, 9, 30, 14), listOf("Hi"))
        val prev = ReadingScene(probe(image), listOf(p), "es:en")
        val partial = ReadingScene(probe(next), emptyList(), "es:en")
        assertEquals(listOf(p), partial.keepingVerified(prev).patches)
        assertTrue(ReadingScene(probe(next), emptyList(), "es:fr").keepingVerified(prev).patches.isEmpty())
        assertEquals(listOf(0), prev.verifyOffsets(probe(next), listOf(0)))
        next.setRGB(8,12,Color.RED.rgb)
        assertTrue(partial.keepingVerified(prev).patches.isEmpty())
        val g = next.createGraphics()
        try { g.color = Color.WHITE; g.fillRect(5,9,30,14) } finally { g.dispose() }
        assertEquals(listOf(null), prev.verifyOffsets(probe(next), listOf(0)))
    }

    @Test fun lcdButtonOnBlueIsNotRejectedAsArtworkAndPreservesCapitalization() {
        val image = BufferedImage(140,60,BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        val bounds = try {
            g.color = Color(12,124,246); g.fillRect(0,0,140,60)
            g.font = java.awt.Font("Segoe UI",java.awt.Font.PLAIN,16)
            g.setRenderingHint(java.awt.RenderingHints.KEY_TEXT_ANTIALIASING,java.awt.RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB)
            g.color = Color.WHITE; g.drawString("FILTRAR",22,32)
            g.font.createGlyphVector(g.fontRenderContext, "FILTRAR").getPixelBounds(g.fontRenderContext,22f,32f)
        } finally { g.dispose() }
        val b = BoundingBox(bounds.x.toFloat(),bounds.y.toFloat(),bounds.maxX.toFloat(),bounds.maxY.toFloat())
        val block = OcrLayoutGrouper.groupLines(listOf(OcrRawLine(listOf(OcrWord(b,"FILTRAR"))))).single()
        assertEquals(listOf("FILTER"),assertNotNull(ReadingPatchBuilder.build(image,block,"Filter",1f,1f)).lines)
    }

    @Test fun expandedControlTypeNeverPaintsOverTheNextIcon() {
        val img = BufferedImage(120,60,BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color.WHITE; g.fillRect(0,0,120,60)
            g.color = Color.BLACK; g.drawString("Go",15,32)
            g.color = Color.RED; g.fillRect(62,18,5,24)
        } finally { g.dispose() }
        val block = OcrLayoutGrouper.groupLines(listOf(OcrRawLine(listOf(word("Go",15,19,18))))).single()
        val patch = assertNotNull(ReadingPatchBuilder.build(img,block,"Continuer",1f,1f,controlLabel=true))
        assertTrue(patch.box.maxX > block.bounds.right)
        assertTrue(patch.box.maxX <= 62.0)
    }

    @Test fun largeBodyTextIsNotBoldJustBecauseItIsTall() {
        for (weight in listOf(java.awt.Font.PLAIN, java.awt.Font.BOLD)) {
            val img = BufferedImage(190, 65, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            val bounds = try {
                g.color = Color.WHITE
                g.fillRect(0, 0, img.width, img.height)
                g.color = Color.BLACK
                g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
                val layout = java.awt.font.TextLayout("Reading", java.awt.Font("Georgia", weight, 34),
                    java.awt.font.FontRenderContext(null, true, true))
                val shape = layout.getOutline(java.awt.geom.AffineTransform.getTranslateInstance(8.0, 44.0))
                g.fill(shape)
                shape.bounds
            } finally { g.dispose() }
            val b = BoundingBox(bounds.x.toFloat(), bounds.y.toFloat(), bounds.maxX.toFloat(), bounds.maxY.toFloat())
            val block = OcrLayoutGrouper.groupLines(listOf(OcrRawLine(listOf(OcrWord(b, "Reading"))))).single()
            val patch = assertNotNull(ReadingPatchBuilder.build(img, block, "Lecture", 1f, 1f))
            assertEquals(weight == java.awt.Font.BOLD, patch.font.isBold)
        }
    }

    @Test fun reusesSpritesAfterScrollButNotAcrossChangesOfPaperOrTranslation() {
        val cache = PatchReuse()
        fun render(y: Int, paper: Color, target: String): ReadingPatch {
            val img = BufferedImage(100, 80, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            try {
                g.color = paper; g.fillRect(0,0,100,80)
                g.color = Color.BLACK; g.drawString("Hello", 15, y+12)
            } finally { g.dispose() }
            val block = OcrLayoutGrouper.groupLines(listOf(OcrRawLine(listOf(word("Hello", 15,y,40))))).single()
            return assertNotNull(ReadingPatchBuilder.build(img, block, target, 1f, 1f, cache))
        }
        val first = render(10, Color.WHITE, "Bonjour")
        val moved = render(42, Color.WHITE, "Bonjour")
        assertSame(first.pixels, moved.pixels)
        assertEquals(42, moved.box.y)
        assertNotSame(moved.pixels, render(42, Color.LIGHT_GRAY, "Bonjour").pixels)
        assertNotSame(moved.pixels, render(42, Color.WHITE, "Hola").pixels)
        assertEquals(1L, cache.hits.get())
    }

    @Test fun movingPatchIsClippedAtTheCurtainAndStalePixelsAreCleared() {
        assumeFalse("needs a desktop session", java.awt.GraphicsEnvironment.isHeadless())
        javax.swing.SwingUtilities.invokeAndWait {
            val monitor = MonitorEnumerator.listMonitors().first()
            val win = DesktopCurtainCanvasWindow(monitor)
            val canvas = BufferedImage(100, 100, BufferedImage.TYPE_INT_ARGB)
            val g = canvas.createGraphics()
            try {
                val sprite = BufferedImage(25, 30, BufferedImage.TYPE_INT_RGB)
                val patch = ReadingPatch(sprite, Rectangle(20,55,25,30), emptyList())
                val scene = ReadingScene(Probe(CapturedFrame(canvas, monitor, 1f, 1f), System.nanoTime()), listOf(patch))
                win.contentPane.setSize(100,100)
                win.updateCurtain(50f, com.curtaintranslator.shared.model.CurtainDirection.ABOVE_TRANSLATED,
                    20f, true, 0, com.curtaintranslator.shared.model.LineThickness.THIN)
                win.showScene(scene, listOf(-20))
                win.contentPane.paint(g)
                assertEquals(Color.BLACK.rgb, canvas.getRGB(30,40))
                assertEquals(0, canvas.getRGB(30,54), "original side must be transparent")
                win.track(scene, listOf(null))
                win.contentPane.paint(g)
                assertEquals(0, canvas.getRGB(30,40), "stale paint must not survive")
            } finally { g.dispose(); win.dispose() }
        }
    }

    @Test fun nonUniformArtworkIsLeftUnpainted() {
        val img = BufferedImage(100, 60, BufferedImage.TYPE_INT_RGB)
        val random = Random(41)
        for (y in 0 until img.height) for (x in 0 until img.width) img.setRGB(x,y,random.nextInt())
        val block = OcrLayoutGrouper.groupLines(listOf(OcrRawLine(listOf(word("Logo",10,15,60))))).single()
        assertNull(ReadingPatchBuilder.build(img, block, "Titre", 1f, 1f))
    }

    @Test fun darkPaperStaysDarkAndDpiIsAppliedOnce() {
        val img = BufferedImage(160, 80, BufferedImage.TYPE_INT_RGB)
        val g = img.createGraphics()
        try {
            g.color = Color.WHITE
            g.drawString("Hello", 20,40)
        } finally { g.dispose() }
        val block = OcrLayoutGrouper.groupLines(listOf(OcrRawLine(listOf(word("Hello",20,28,40)))), 0.8f, 0.8f).single()
        val patch = assertNotNull(ReadingPatchBuilder.build(img, block, "Bonjour", 0.8f, 0.8f))
        assertEquals(Rectangle(20,28,40,14),patch.box)
        assertEquals(listOf("Bonjour"), patch.lines)
        assertNull(ReadingPatchBuilder.build(img, block, "Bonjour tout le monde", 0.8f, 0.8f))
        assertTrue((0 until patch.pixels.width).any { x -> (0 until patch.pixels.height).any { y -> patch.pixels.getRGB(x,y) == Color.BLACK.rgb } })
    }

    @Test fun trackingChecksEachPatchInsteadOfMovingFixedControlsWithThePage() {
        val a = BufferedImage(80, 500, BufferedImage.TYPE_INT_RGB)
        val b = BufferedImage(80, 500, BufferedImage.TYPE_INT_RGB)
        val seed = Random(12)
        val lines = FloatArray(500) { seed.nextInt(256).toFloat() }
        for (y in lines.indices) for (x in 0 until a.width) {
            a.setRGB(x,y,lines[y].toInt() * 0x010101)
            b.setRGB(x,y,lines[if(y < 25) y else (y+72)%500].toInt() * 0x010101)
        }
        val current = FloatArray(500) { lines[if(it < 25) it else (it+72)%500] }
        assertEquals(72, ScrollEstimator.estimateShift(lines,current))
        assertEquals(-72, ScrollEstimator.estimateShift(current,lines))
        fun patchAt(y: Int) = ReadingPatch(BufferedImage(15,10,BufferedImage.TYPE_INT_RGB), Rectangle(5,y,15,10), emptyList())
        assertTrue(ReadingScene.samePatch(a,b,patchAt(8),0))
        assertFalse(ReadingScene.samePatch(a,b,patchAt(180),0))
        assertTrue(ReadingScene.samePatch(a,b,patchAt(180),-72))
        assertFalse(ReadingScene.samePatch(a,b,patchAt(180),-56))
    }
}
