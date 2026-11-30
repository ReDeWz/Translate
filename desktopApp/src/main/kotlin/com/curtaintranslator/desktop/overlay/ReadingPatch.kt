package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.capture.OcrWord
import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Color
import java.awt.Font
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.text.BreakIterator
import java.util.Locale
import kotlin.math.*

/** Transparent sprite in capture pixels. Only source ink and replacement glyphs have alpha. */
internal data class ReadingPatch(val pixels: BufferedImage, val box: Rectangle, val lines: List<String>,
    val font: Font = Font("Dialog", Font.PLAIN, 12), val minWidthScale: Double = 1.0, val lineInks: List<Int> = emptyList())

internal object ReadingPatchBuilder {
    private data class Word(val text: String, val box: Rectangle)
    private val frc = FontRenderContext(null, true, true)
    private data class Paper(val rgb: Int, val flatRim: Boolean)
    private fun luma(rgb: Int) = ((rgb ushr 16 and 255)*54 + (rgb ushr 8 and 255)*183 + (rgb and 255)*19) / 256
    private val faces = listOf("Segoe UI", "Arial", "Georgia", "Arial Narrow", "Impact", "Times New Roman", "Comic Sans MS")
        .flatMap { family -> listOf(Font.PLAIN, Font.BOLD, Font.ITALIC, Font.BOLD or Font.ITALIC).map { Font(family, it, 32) } }
        .filterNot { it.family == Font.DIALOG }
    private val spaces = Regex("\\s+")

    /** A link and the surrounding prose must not compete for a single foreground colour.
     * Split only when confident samples on flat paper disagree. Ordinary paragraphs stay intact. */
    fun separateInks(image: BufferedImage, block: OcrTextBlock, sx: Float, sy: Float): List<OcrTextBlock> {
        val screen = Rectangle(0, 0, image.width, image.height)
        val result = mutableListOf<List<OcrWord>>()
        var split = false
        for (line in block.lines) {
            if (line.size < 2) { if (line.isNotEmpty()) result.add(line); continue }
            val words = line.map { w ->
                val l = floor(w.bounds.left / sx + 0.0001f).toInt()
                val t = floor(w.bounds.top / sy + 0.0001f).toInt()
                Word(w.text, Rectangle(l,t,ceil(w.bounds.right/sx-0.0001f).toInt()-l,
                    ceil(w.bounds.bottom/sy-0.0001f).toInt()-t).intersection(screen))
            }
            val bg = paper(image,words.filterNot { it.box.isEmpty })
            if (bg == null || !bg.flatRim) { result.add(line); continue }
            var from = 0
            var last: Int? = null
            for ((i,w) in words.withIndex()) {
                val r = w.box
                if (r.isEmpty) continue
                val samples = mutableListOf<Int>()
                for (y in r.y until r.y + r.height step max(1,r.height/20))
                    for (x in r.x until r.x + r.width step max(1,r.width/60)) {
                        val p = image.getRGB(x,y)
                        if (distance(p,bg.rgb) > 20) samples.add(p)
                    }
                if (samples.size < 4) continue
                val ink = estimateInk(samples,bg.rgb)
                // A subpixel fringe or a textured word is not evidence of a semantic colour change.
                if (samples.count { onInkRamp(it,bg.rgb,ink) } < samples.size * 0.85) continue
                if (last != null && differentInks(last,ink)) {
                    result.add(line.subList(from,i)); from = i; split = true
                }
                last = ink
            }
            result.add(line.subList(from,line.size))
        }
        if (!split) return listOf(block)
        return result.map { words ->
            val b = BoundingBox(words.minOf { it.bounds.left }, words.minOf { it.bounds.top },
                words.maxOf { it.bounds.right }, words.maxOf { it.bounds.bottom })
            OcrTextBlock(b, words.joinToString(" ") { it.text }, 1, b.bottom-b.top, listOf(words))
        }
    }

    fun build(image: BufferedImage, block: OcrTextBlock, translation: String, sx: Float, sy: Float,
              cache: PatchReuse? = null, controlLabel: Boolean = false, onReject: ((String) -> Unit)? = null): ReadingPatch? {
        fun reject(reason: String): ReadingPatch? { onReject?.invoke(reason); return null }
        val screen = Rectangle(0, 0, image.width, image.height)
        val rows = block.lines.map { row -> row.mapNotNull { w ->
            val x = floor(w.bounds.left / sx + 0.0001f).toInt()
            val y = floor(w.bounds.top / sy + 0.0001f).toInt()
            val rect = Rectangle(x, y, ceil(w.bounds.right / sx - 0.0001f).toInt() - x, ceil(w.bounds.bottom / sy - 0.0001f).toInt() - y)
                .intersection(screen)
            if (rect.isEmpty) null else Word(w.text, rect)
        } }.filter { it.isNotEmpty() }
        if (rows.isEmpty() || translation.isBlank()) return reject("noGeometry")
        val slots = rows.map { row -> row.map { it.box }.reduce(Rectangle::union) }
        val sourceBox = slots.reduce(Rectangle::union)
        val controlPaper = if (controlLabel && rows.size == 1) paper(image, rows.single()) else null
        // For form controls only, reserve VERIFIED flat whitespace for descenders/longer words.
        // This is drawable space, never an erase rectangle. Icons and borders stop the expansion.
        val box = if (controlPaper?.flatRim == true) controlSpace(image, sourceBox, controlPaper.rgb) else sourceBox
        val key = cache?.let {
            var hash = if (controlLabel) 2L else 1L
            for (row in rows) {
                hash = hash * 31 + row.size
                for ((text, r) in row) {
                    hash = 31 * hash + text.hashCode()
                    hash = 31 * (31 * hash + r.x - box.x) + r.y - box.y
                    hash = 31 * (31 * hash + r.width) + r.height
                }
            }
            it.key(image, box, hash, translation)
        }
        if (key != null) cache.get(key, box)?.let { return it }
        val papers = rows.map { controlPaper ?: paper(image, it) ?: return reject("paper") }
        val reference = rows.flatten().filter { it.text.length in 3..16 }
            .maxByOrNull { it.box.width.coerceAtMost(120) } ?: rows.first().first()
        val refRow = rows.indexOfFirst { reference in it }
        val face = matchFace(image, reference, papers[refRow].rgb)
        val srcBounds = outline(reference.text, face).bounds2D
        val em = if (srcBounds.height > 0) (reference.box.height * 32 / srcBounds.height).toFloat() else 16f
        val font = face.deriveFont(em.coerceIn(5f, 180f))
        val sourceLetters = block.text.filter(Char::isLetter)
        val displayText = if (sourceLetters.count(Char::isUpperCase) >= 4 && sourceLetters.none(Char::isLowerCase))
            translation.uppercase(Locale.ROOT) else translation
        val strings = distribute(displayText.trim().replace(spaces, " "), slots, font)
        val sprite = BufferedImage(box.width, box.height, BufferedImage.TYPE_INT_ARGB)
        val lineInks = mutableListOf<Int>()
        var minWidthScale = 1.0
        val g = sprite.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.translate(-box.x, -box.y)
            for ((i, row) in rows.withIndex()) {
                val bg = papers[i].rgb
                val inkSamples = mutableListOf<Int>()
                for (word in row) {
                    val r = word.box
                    for (y in r.y until r.y + r.height) for (x in r.x until r.x + r.width) {
                        val pixel = image.getRGB(x, y)
                        val d = distance(pixel, bg)
                        if (d > 16) sprite.setRGB(x - box.x, y - box.y, bg)
                        if (d > 20) {
                            inkSamples.add(pixel)
                        }
                    }
                }
                // Preserve ink colour, including light text on genuine dark backgrounds.
                if (inkSamples.isEmpty()) return reject("ink")
                val ink = estimateInk(inkSamples, bg)
                // LCD subpixels can be red/blue even on black type. Only a uniform word rim
                // permits a horizontal three-subpixel average; broad colored artwork still fails.
                val limit = inkSamples.size * 0.18
                if (inkSamples.count { !onInkRamp(it,bg,ink) } > limit) {
                    if (!papers[i].flatRim) return reject("mixedInk")
                    // Extra neighbour reads only when raw pixels fail the colour test (LCD fringe).
                    var outliers = 0
                    for ((_,r) in row) for (y in r.y until r.y+r.height) for (x in r.x until r.x+r.width) {
                        val p = image.getRGB(x,y)
                        if (distance(p,bg) > 20 && !onInkRamp(p,bg,ink) &&
                            !onInkRamp(horizontalMean(image,x,y),bg,ink) && ++outliers > limit) return reject("mixedInk")
                    }
                }
                lineInks.add(ink)
                val txt = strings[i]
                if (txt.isBlank()) continue
                val slot = slots[i]
                g.color = Color(ink)
                val shape = outline(txt, font)
                val b = shape.bounds2D
                if (b.isEmpty) continue
                val space = if (controlPaper != null) box else slot
                val fitY = minOf(1.0, space.height / b.height, sqrt(space.width / b.width))
                val fitX = min(fitY, space.width / b.width)
                minWidthScale = minOf(minWidthScale, fitX)
                val centered = slots.size > 1 && slots.maxOf { it.x } - slots.minOf { it.x } > slot.height / 2 &&
                    slots.maxOf { it.centerX } - slots.minOf { it.centerX } < slot.height
                val x = slot.x + if (centered) (slot.width - fitX * b.width) / 2 else 0.0
                val y = if (controlPaper == null) slot.y + (slot.height - fitY * b.height)/2 else {
                    val original = outline(row.joinToString(" ") { it.text }, font).bounds2D
                    val baseline = slot.centerY - original.centerY
                    (baseline + b.y * fitY).coerceIn(space.y.toDouble(), max(space.y.toDouble(),space.maxY-b.height*fitY))
                }
                val t = AffineTransform.getTranslateInstance(x, y)
                t.scale(fitX, fitY)
                t.translate(-b.x, -b.y)
                g.fill(t.createTransformedShape(shape))
            }
        } finally { g.dispose() }
        return ReadingPatch(sprite, box, strings, font, minWidthScale, lineInks).also { if (key != null) cache.put(key, it) }
    }

    private fun outline(text: String, font: Font) = TextLayout(text, font, frc).getOutline(null)

    /** Vote in a narrow ring AND inside each word; don't sample the panel or the page margin.
     * Reject textured rows instead of painting a guessed solid strip across artwork. */
    private fun paper(img: BufferedImage, row: List<Word>): Paper? {
        val counts = HashMap<Int, Int>()
        val samples = mutableListOf<Int>()
        val rim = mutableListOf<Int>()
        fun vote(x: Int, y: Int, edge: Boolean = false) {
            if (x !in 0 until img.width || y !in 0 until img.height) return
            val rgb = img.getRGB(x, y)
            val bin = rgb and 0x00f0f0f0
            counts[bin] = (counts[bin] ?: 0) + 1
            samples.add(rgb)
            if (edge) rim.add(rgb)
        }
        for (w in row) {
            val r = w.box
            for (x in r.x until r.x + r.width step max(1, r.width / 20)) {
                vote(x, r.y - 1, true); vote(x, r.y + r.height, true)
                for (n in 1..3) vote(x, r.y + (r.height - 1) * n / 4)
            }
        }
        val bin = counts.maxByOrNull { it.value }?.key ?: return null
        val center = samples.first { (it and 0x00f0f0f0) == bin }
        val similar = samples.filter { distance(center, it) <= 45 }
        if (similar.size < samples.size * 0.48) return null
        val bg = similar.sortedBy { (it ushr 16 and 255) + (it ushr 8 and 255) + (it and 255) }[similar.size / 2] or (255 shl 24)
        return Paper(bg, rim.isNotEmpty() && rim.count { distance(it, bg) <= 45 } >= rim.size * 0.9)
    }

    private fun differentInks(a: Int, b: Int): Boolean {
        val dr = (a ushr 16 and 255) - (b ushr 16 and 255)
        val dg = (a ushr 8 and 255) - (b ushr 8 and 255)
        val db = (a and 255) - (b and 255)
        return maxOf(dr,dg,db)-minOf(dr,dg,db) > 30 || abs(dr)+abs(dg)+abs(db) > 90
    }

    /** Pick an actual, repeatedly observed high-coverage pixel, not a synthetic RGB assembled
     * from unrelated antialiased channels. Ignore isolated extrema on larger glyphs. */
    private fun estimateInk(samples: List<Int>, bg: Int): Int {
        val hist = IntArray(766)
        for (p in samples) hist[distance(p,bg)]++
        var count = 0
        var endpoint = 765
        val required = max(1, (samples.size + 99)/100)
        while (endpoint > 0) {
            count += hist[endpoint]
            if (count >= required) break
            endpoint--
        }
        val mode = HashMap<Int,Int>()
        val low = (endpoint - max(5,endpoint/30)).coerceAtLeast(0)
        for (p in samples) if (distance(p,bg) in low..endpoint+3) mode[p] = (mode[p] ?: 0)+1
        val support = max(1,(mode.values.max() + 3)/4)
        return mode.entries.filter { it.value >= support }
            .maxWith(compareBy<Map.Entry<Int,Int>> { distance(it.key,bg) }.thenBy { it.value }).key
    }
    private fun horizontalMean(img: BufferedImage, x: Int, y: Int): Int {
        val a = img.getRGB((x-1).coerceAtLeast(0), y)
        val b = img.getRGB(x, y)
        val c = img.getRGB((x+1).coerceAtMost(img.width-1), y)
        fun mean(s: Int) = (((a ushr s) and 255) + ((b ushr s) and 255) + ((c ushr s) and 255)) / 3
        return (mean(16) shl 16) or (mean(8) shl 8) or mean(0)
    }

    private fun controlSpace(img: BufferedImage, src: Rectangle, paper: Int): Rectangle {
        var top = src.y; var bottom = src.y + src.height; var right = src.x + src.width
        fun flatRow(y: Int) = (src.x until right).all { distance(img.getRGB(it,y),paper) <= 32 }
        val pad = (src.height / 3).coerceIn(1,8)
        while (top > max(0,src.y-pad) && flatRow(top-1)) top--
        while (bottom < min(img.height,src.y+src.height+pad) && flatRow(bottom)) bottom++
        val limit = min(img.width,right + (3*src.height).coerceAtMost(64))
        while (right < limit && (top until bottom).all { distance(img.getRGB(right,it),paper) <= 32 }) right++
        return Rectangle(src.x, top, right-src.x, bottom-top)
    }

    private fun onInkRamp(pixel: Int, bg: Int, ink: Int): Boolean {
        fun channel(p: Int, shift: Int) = (p ushr shift) and 255
        val dr = channel(ink,16) - channel(bg,16)
        val dg = channel(ink,8) - channel(bg,8)
        val db = channel(ink,0) - channel(bg,0)
        val r = channel(pixel,16) - channel(bg,16)
        val g = channel(pixel,8) - channel(bg,8)
        val b = channel(pixel,0) - channel(bg,0)
        val fraction = ((r*dr + g*dg + b*db).toDouble() / (dr*dr + dg*dg + db*db).coerceAtLeast(1)).coerceIn(0.0, 1.0)
        return abs(r - fraction*dr) + abs(g - fraction*dg) + abs(b - fraction*db) < 90
    }

    private fun distance(a: Int, b: Int) = abs((a ushr 16 and 255) - (b ushr 16 and 255)) +
        abs((a ushr 8 and 255) - (b ushr 8 and 255)) + abs((a and 255) - (b and 255))

    /** Compare the shape of one OCR word, not its point size, to common installed reading faces. */
    private fun matchFace(img: BufferedImage, word: Word, paper: Int): Font {
        val r = word.box
        val paperY = luma(paper)
        // Compare coverage (including antialiasing), not thresholded bits against a solid glyph.
        val rw = min(160,r.width); val rh = min(64,r.height)
        val delta = IntArray(rw * rh) { k ->
            abs(luma(img.getRGB(r.x + (k % rw)*r.width/rw, r.y + (k / rw)*r.height/rh)) - paperY)
        }
        val contrast = delta.sortedArray()[(delta.lastIndex * 0.96).toInt()].coerceAtLeast(24)
        var x0 = rw; var y0 = rh; var x1 = -1; var y1 = -1
        for (k in delta.indices) if (delta[k] > contrast * 0.25) {
            val x = k % rw; val y = k / rw
            x0 = min(x0,x); y0 = min(y0,y); x1 = max(x1,x); y1 = max(y1,y)
        }
        var best = Font("Segoe UI", Font.PLAIN, 32)
        if (x1 < x0 || y1 < y0) return best
        val iw = x1-x0+1; val ih = y1-y0+1
        val w = min(iw,80); val h = min(ih,32)
        val actual = DoubleArray(w*h) { k ->
            (delta[(y0 + (k/w)*ih/h)*rw + x0 + (k%w)*iw/w].toDouble() / contrast).coerceAtMost(1.0)
        }
        var score = Double.MAX_VALUE
        for (font in faces) {
            val shape = outline(word.text, font)
            val b = shape.bounds2D
            if (b.isEmpty) continue
            val sample = BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY)
            val g = sample.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.color = Color.WHITE
                g.scale(w / b.width, h / b.height)
                g.translate(-b.x, -b.y)
                g.fill(shape)
            } finally { g.dispose() }
            var err = 0.0; var mass = 0.0
            for (k in actual.indices) {
                val diff = sample.raster.getSample(k%w,k/w,0)/255.0 - actual[k]
                err += abs(diff); mass += diff
            }
            val small = ih < 16 || word.text.length < 4
            val prior = (if (font.family == "Segoe UI" || font.family == "Arial") 0.0 else if (small) 0.065 else 0.022) +
                (if (!font.isItalic) 0.0 else if (small) 0.065 else 0.025)
            val cost = (err + 0.55*abs(mass)) / actual.size + prior +
                0.12 * abs(ln((b.width / b.height) / (iw.toDouble()*r.width/rw / (ih.toDouble()*r.height/rh))))
            if (cost < score) { best = font; score = cost }
        }
        return best
    }

    /** Partition at language-aware line breaks using the row capacities. No ellipsis or dropped suffix. */
    private fun distribute(text: String, slots: List<Rectangle>, font: Font): List<String> {
        if (slots.size == 1) return listOf(text)
        val iterator = BreakIterator.getLineInstance(Locale.ROOT).apply { setText(text) }
        val ends = generateSequence(iterator.next()) { iterator.next() }.takeWhile { it != BreakIterator.DONE }.toList()
        val advance = DoubleArray(ends.size + 1)
        for (i in ends.indices) advance[i + 1] = advance[i] +
            font.getStringBounds(text.substring(ends.getOrElse(i - 1) { 0 }, ends[i]), frc).width
        val width = slots.sumOf { it.width }.toDouble()
        var start = 0
        var consumed = 0
        return slots.mapIndexed { i, slot ->
            consumed += slot.width
            val goal = advance.last() * consumed / width
            var end = start
            while (end < ends.size && (i == slots.lastIndex || abs(advance[end + 1] - goal) <= abs(advance[end] - goal))) end++
            text.substring(ends.getOrElse(start - 1) { 0 }, ends.getOrElse(end - 1) { 0 }).trim().also { start = end }
        }
    }
}
