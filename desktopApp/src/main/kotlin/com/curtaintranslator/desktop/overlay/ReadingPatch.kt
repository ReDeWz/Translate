package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrTextBlock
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
    val font: Font = Font("Dialog", Font.PLAIN, 12), val minWidthScale: Double = 1.0,
    val lineInks: List<Int> = emptyList(), val runFonts: List<Font> = listOf(font))

internal object ReadingPatchBuilder {
    private val frc = FontRenderContext(null, true, true)
    private val spaces = Regex("\\s+")
    private fun outline(text: String, font: Font) = TextLayout(text, font, frc).getOutline(null)

    private fun sameColors(a: Pigment?, b: Pigment?): Boolean {
        if (a == null || b == null) return a == b
        return distance(a.paper, b.paper) <= 36 && !differentInks(a.ink, b.ink)
    }

    /** Keep paragraph context unless a link or an unsafe region needs its own translation. */
    fun separateInks(image: BufferedImage, block: OcrTextBlock, sx: Float, sy: Float): List<OcrTextBlock> {
        if (block.lines.size == 1 && block.lines[0].size <= 1) return listOf(block)
        val runs = mutableListOf<List<SourceWord>>()
        var split = false
        var previous: Pigment? = null
        for (row in block.pixelRows(image, sx, sy)) {
            var start = 0
            for ((i, word) in row.withIndex()) {
                val colors = StyleSampler.sample(WordPixels(image, word.box)).pigment
                if ((i > 0 || runs.isNotEmpty()) && !sameColors(previous, colors)) {
                    split = true
                    if (i > start) runs.add(row.subList(start, i))
                    start = i
                }
                previous = colors
            }
            runs.add(row.subList(start, row.size))
        }
        if (!split) return listOf(block)
        return runs.map { run ->
            val words = run.map { it.source }
            val b = BoundingBox(words.minOf { it.bounds.left }, words.minOf { it.bounds.top },
                words.maxOf { it.bounds.right }, words.maxOf { it.bounds.bottom })
            OcrTextBlock(b, words.joinToString(" ") { it.text }, 1, b.height, listOf(words))
        }
    }

    private data class Styled(val word: SourceWord, val colors: Pigment?, val face: Font?, val pixels: WordPixels)
    private data class Run(val row: Int, val words: List<Styled>) {
        val slot = words.map { it.word.box }.reduce(Rectangle::union)
        val colors = words.first().colors
        // Pool the family votes across the run, rather than letting one unusual letter decide.
        val font: Font? = words.first().face?.let {
            val face = words.groupingBy { it.face!! }.eachCount().maxBy { it.value }.key
            val sizes = words.map {
                val h = outline(it.word.text, face).bounds2D.height.coerceAtLeast(1.0)
                (it.word.box.height * face.size / h).toFloat()
            }.sorted()
            face.deriveFont(sizes[sizes.size/2].coerceIn(5f, 180f))
        }
    }

    fun build(image: BufferedImage, block: OcrTextBlock, translation: String, sx: Float, sy: Float,
              cache: PatchReuse? = null, controlLabel: Boolean = false, onReject: ((String) -> Unit)? = null): ReadingPatch? {
        fun reject(reason: String): ReadingPatch? { onReject?.invoke(reason); return null }
        val rows = block.pixelRows(image, sx, sy)
        if (rows.isEmpty() || translation.isBlank()) return reject("noGeometry")
        val slots = rows.map { row -> row.map { it.box }.reduce(Rectangle::union) }
        val source = slots.reduce(Rectangle::union)
        // Control expansion is derived anew before reuse: a new icon can shorten the available space.
        val controlPixels = if (controlLabel && rows.size == 1) WordPixels(image, rows.first().first().box) else null
        val controlEvidence = controlPixels?.let(StyleSampler::sample)
        val control = controlEvidence?.pigment
        val box = if (control?.flatRim == true) controlSpace(image, source, control.paper) else source
        val key = cache?.let {
            var hash = if (controlLabel) 2L else 1L
            for (row in rows) {
                hash = hash * 31 + row.size
                for ((word, r) in row) {
                    hash = 31 * hash + word.text.hashCode()
                    hash = 31 * (31 * hash + r.x - box.x) + r.y - box.y
                    hash = 31 * (31 * hash + r.width) + r.height
                }
            }
            it.key(image, box, hash, translation, if (controlLabel) listOf(box) else slots)
        }
        if (key != null) cache.get(key, box)?.let { return it }
        var reason = "ink"
        val runs = mutableListOf<Run>()
        for ((i, row) in rows.withIndex()) {
            var current = mutableListOf<Styled>()
            for (word in row) {
                val pixels = controlPixels?.takeIf { it.box == word.box } ?: WordPixels(image, word.box)
                val evidence = if (pixels === controlPixels && controlEvidence != null) controlEvidence else StyleSampler.sample(pixels)
                val colors = evidence.pigment
                if (colors == null) reason = evidence.rejection
                val face = colors?.let { GlyphMaskCache.match(pixels, word, it) }
                val prev = current.lastOrNull()
                if (prev != null && (!sameColors(prev.colors, colors) || prev.face?.style != face?.style)) {
                    runs.add(Run(i, current))
                    current = mutableListOf()
                }
                current.add(Styled(word, colors, face, pixels))
            }
            runs.add(Run(i, current))
        }
        val fonts = runs.mapNotNull { it.font }
        if (fonts.isEmpty()) return reject(reason)
        val letters = block.text.filter(Char::isLetter)
        val target = if (letters.count(Char::isUpperCase) >= 4 && letters.none(Char::isLowerCase))
            translation.uppercase(Locale.ROOT) else translation
        val strings = distribute(target.trim().replace(spaces, " "), runs.map { it.slot }, fonts.first(), runs.map { it.words.size })
        val partial = runs.any { it.colors == null }
        if (partial && runs.indices.none { runs[it].colors != null && strings[it].isNotBlank() }) return reject(reason)
        val sprite = BufferedImage(box.width, box.height, BufferedImage.TYPE_INT_ARGB)
        val lineInks = mutableListOf<Int>()
        val lines = Array(rows.size) { mutableListOf<String>() }
        var minWidthScale = 1.0
        val centered = slots.size > 1 && slots.maxOf { it.x } - slots.minOf { it.x } > slots.first().height / 2 &&
            slots.maxOf { it.centerX } - slots.minOf { it.centerX } < slots.first().height
        val g = sprite.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.translate(-box.x, -box.y)
            for ((i, run) in runs.withIndex()) {
                val colors = run.colors ?: continue
                val font = run.font ?: continue
                val slot = run.slot
                val space = if (runs.size == 1 && control?.flatRim == true) box else slot
                // In a partially unsafe block an unaligned target must not erase another safe word.
                if (partial && strings[i].isBlank()) continue
                for ((word, local, _, pixels) in run.words) {
                    val r = word.box
                    val bg = local!!.paper
                    for (y in r.y until r.y+r.height) for (x in r.x until r.x+r.width) {
                        if (distance(pixels[x, y], bg) > 16) sprite.setRGB(x-box.x, y-box.y, bg)
                    }
                }
                if (i == 0 || runs[i-1].row != run.row || lineInks.lastOrNull() != colors.ink) lineInks.add(colors.ink)
                val text = strings[i]
                if (text.isBlank()) continue
                lines[run.row].add(text)
                val shape = outline(text, font)
                val b = shape.bounds2D
                if (b.isEmpty) continue
                // Keep cap height until horizontal compression would exceed 30%.
                val widthScale = space.width / b.width
                val fitY = minOf(1.0, space.height / b.height, widthScale / 0.70)
                val fitX = min(fitY, widthScale)
                minWidthScale = min(minWidthScale, fitX)
                val x = slot.x + if (centered && slot == slots[run.row]) (slot.width-fitX*b.width)/2 else 0.0
                val y = if (space === box && control != null) {
                    val original = outline(run.words.joinToString(" ") { it.word.text }, font).bounds2D
                    (slot.centerY-original.centerY+b.y*fitY).coerceIn(space.y.toDouble(), max(space.y.toDouble(),space.maxY-b.height*fitY))
                } else slot.y + (slot.height-fitY*b.height)/2
                g.color = Color(colors.ink)
                val tx = AffineTransform.getTranslateInstance(x, y)
                tx.scale(fitX, fitY); tx.translate(-b.x, -b.y)
                g.fill(tx.createTransformedShape(shape))
                // Translated letters may bridge verified blank paper, never panel art between words.
                if (run.words.size > 1) protectGaps(image, sprite, box, run)
            }
        } finally { g.dispose() }
        return ReadingPatch(sprite, box, lines.map { it.joinToString(" ") }, fonts.first(), minWidthScale, lineInks, fonts)
            .also { if (key != null) cache.put(key, it) }
    }

    private fun protectGaps(image: BufferedImage, sprite: BufferedImage, box: Rectangle, run: Run) {
        val slot = run.slot
        val paper = run.colors!!.paper
        val boxes = run.words.map { it.word.box }.sortedBy { it.x }
        for (y in slot.y until slot.y + slot.height) {
            fun protect(from: Int, to: Int) {
                for (x in from until to) if (distance(image.getRGB(x, y), paper) > 36)
                    sprite.setRGB(x - box.x, y - box.y, 0)
            }
            var x = slot.x
            for (r in boxes) if (y >= r.y && y < r.y+r.height) {
                protect(x, r.x)
                x = max(x, r.x+r.width)
            }
            protect(x, slot.x+slot.width)
        }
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

    /** Partition at language-aware line breaks using the row capacities. No ellipsis or dropped suffix. */
    private fun distribute(text: String, slots: List<Rectangle>, font: Font, sourceCounts: List<Int>): List<String> {
        if (slots.size == 1) return listOf(text)
        // Equal word counts give a better positional alignment than widths when one word expands.
        val tokens = text.split(' ')
        if (tokens.size == sourceCounts.sum()) {
            var start = 0
            return sourceCounts.map { count -> tokens.subList(start, start+count).joinToString(" ").also { start += count } }
        }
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
            if (ends.size >= slots.size) end = end.coerceIn(start + 1, ends.size - (slots.lastIndex - i))
            text.substring(ends.getOrElse(start - 1) { 0 }, ends.getOrElse(end - 1) { 0 }).trim().also { start = end }
        }
    }
}
