package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrTextBlock
import java.awt.Color
import java.awt.Font
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.font.TextLayout
import java.awt.image.BufferedImage
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** One atomic sprite in capture pixels. Inter-line gutters are always transparent. */
internal data class ReadingPatch(val pixels: BufferedImage, val box: Rectangle, val lines: List<String>,
    val font: Font = Font("Dialog", Font.PLAIN, 12), val minWidthScale: Double = 1.0,
    val lineInks: List<Int> = emptyList(), val runFonts: List<Font> = listOf(font))

internal object ReadingPatchBuilder {
    private val spaces = Regex("\\s+")

    /** Compatibility for the developer ink probe. A translation unit is never split by colour. */
    @Deprecated("Use the whole OCR block")
    @Suppress("UNUSED_PARAMETER")
    fun separateInks(image: BufferedImage, block: OcrTextBlock, sx: Float, sy: Float): List<OcrTextBlock> = listOf(block)

    fun build(image: BufferedImage, block: OcrTextBlock, translation: String, sx: Float, sy: Float,
              cache: PatchReuse? = null, controlLabel: Boolean = false, onReject: ((String) -> Unit)? = null): ReadingPatch? {
        fun reject(reason: String): ReadingPatch? { onReject?.invoke(reason); return null }
        val rows = block.pixelRows(image, sx, sy)
        if (rows.isEmpty() || translation.isBlank() || rows.size != block.lines.size ||
            rows.indices.any { rows[it].size != block.lines[it].size }) return reject("noGeometry")
        val slots = rows.map { row -> row.map { it.box }.reduce(Rectangle::union) }
        val source = slots.reduce(Rectangle::union)
        fun sample(word: SourceWord): SampledWord {
            val pixels = WordPixels(image, word.box)
            return SampledWord(word, pixels, StyleSampler.sample(pixels))
        }
        // Recompute control expansion even on a cache hit: a new icon may narrow the slot.
        val control = if (controlLabel && rows.size == 1) sample(rows.first().first()) else null
        val controlPaper = control?.evidence?.pigment?.takeIf { it.flatRim }
        val box = if (controlPaper != null) controlSpace(image, source, controlPaper.paper) else source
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

        val vote = PaperVote()
        val surfaces = rows.mapIndexed { i, row ->
            PaperLine(image, slots[i], row.map { if (control != null && control.word == it) control else sample(it) })
                .also { it.vote(vote) }
        }
        val words = surfaces.flatMap { it.words }
        // A surviving vote is only a hypothesis. Anchor it to a word whose rim
        // independently identified the same background, before retrying any word.
        val paper = vote.candidate?.takeIf { color -> words.any { w ->
            w.evidence.pigment?.let { it.flatRim && distance(it.paper, color) <= 12 } == true
        } }
        for (word in words) {
            if (paper != null && word.evidence.pigment == null && word.evidence.rejection == "paper")
                word.evidence = StyleSampler.sample(word.pixels, paper)
            if (word.evidence.pigment == null) return reject(word.evidence.rejection)
        }

        val flatPaper = paper?.takeIf { color ->
            val support = surfaces.mapNotNull { it.flatSupport(color) }
            support.size == surfaces.size && support.sumOf { it.matching.toLong() } * 3 >=
                support.sumOf { it.samples.toLong() } * 2
        }
        val gapMasks = if (flatPaper != null) emptyList() else surfaces.map { it.verifiedGapMask() ?: return reject("paper") }
        val styles = words.map { w ->
            val pigment = w.evidence.pigment!!
            InkStyle(GlyphMaskCache.match(w.pixels, w.word, pigment), pigment.ink)
        }
        val letters = block.text.filter(Char::isLetter)
        val target = if (letters.count(Char::isUpperCase) >= 4 && letters.none(Char::isLowerCase))
            translation.uppercase(Locale.ROOT) else translation
        val dominant = dominantStyle(words, styles, rows, slots)
        val tokens = targetStyles(target, words, styles, dominant)
        // Expanded controls borrow only independently verified blank space, not another line.
        val drawSlots = if (controlPaper != null) listOf(box) else slots
        val reflow = BlockReflow.fit(tokens, drawSlots, dominant) ?: return reject("fit")
        val sprite = BufferedImage(box.width, box.height, BufferedImage.TYPE_INT_ARGB)
        val g = sprite.createGraphics()
        try {
            g.translate(-box.x, -box.y)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
            if (flatPaper != null) {
                g.color = Color(flatPaper)
                slots.forEach { g.fill(it) }
            } else {
                // All source masks were verified above; never erase just the passing words.
                surfaces.forEach { it.eraseInk(sprite, box) }
            }
            val centered = !controlLabel && (slots.size == 1 && words.size == 1 ||
                slots.maxOf { it.x } - slots.minOf { it.x } > slots.first().height / 2 &&
                slots.maxOf { it.centerX } - slots.minOf { it.centerX } < slots.first().height)
            reflow.draw(g, drawSlots, centered)
            gapMasks.forEachIndexed { i, gaps -> surfaces[i].protectArt(sprite, box, gaps) }
        } finally { g.dispose() }

        fun drawnFont(font: Font) = font.deriveFont((font.size2D * reflow.sizeScale).toFloat())
        val rendered = buildList {
            for (token in tokens) {
                if (token.from > 0) add(dominant)
                add(token.style)
                if (token.end < token.text.length) add(dominant)
            }
        }
        val inks = rendered.map { it.ink }.consecutiveDistinct()
        val fonts = rendered.map { drawnFont(it.font) }.consecutiveDistinct()
        return ReadingPatch(sprite, box, reflow.lines, drawnFont(dominant.font), reflow.widthScale, inks, fonts)
            .also { if (key != null) cache.put(key, it) }
    }

    private fun <T> List<T>.consecutiveDistinct() = filterIndexed { i, value -> i == 0 || value != this[i - 1] }

    private fun dominantStyle(words: List<SampledWord>, styles: List<InkStyle>,
                              rows: List<List<SourceWord>>, slots: List<Rectangle>): InkStyle {
        // Count characters rather than boxes; two disjoint runs of body text still vote together.
        fun <T> vote(indices: List<Int>, key: (Int) -> T): T = indices.groupBy(key)
            .maxBy { (_, members) -> members.sumOf { words[it].word.text.length } }.key
        val all = styles.indices.toList()
        val inks = mutableListOf<Int>()
        val ink = vote(all) { i ->
            inks.firstOrNull { !differentInks(it, styles[i].ink) } ?: styles[i].ink.also { inks.add(it) }
        }
        val body = all.filter { !differentInks(styles[it].ink, ink) }
        val weight = vote(body) { styles[it].font.style }
        val face = vote(body.filter { styles[it].font.style == weight }) { styles[it].font }
        val estimates = rows.indices.map { i ->
            val sample = rows[i].joinToString(" ") { it.text }
            val height = TextLayout(sample, face, BlockReflow.frc).bounds.height.coerceAtLeast(1.0)
            (slots[i].height * face.size2D / height).toFloat()
        }.sorted()
        return InkStyle(face.deriveFont(estimates[estimates.size / 2].coerceIn(BlockReflow.MIN_EM, 180f)), ink)
    }

    private fun targetStyles(target: String, words: List<SampledWord>, styles: List<InkStyle>,
                             dominant: InkStyle): List<StyledToken> {
        // Never align by ordinal. Conflicting source occurrences and changed tokens inherit
        // the body style. Only strip surrounding sentence punctuation, not identifier syntax.
        fun key(s: String) = s.trim(',', '.', ';', ':', '!', '?', '"', '“', '”', '«', '»')
        val observed = words.indices.groupBy { key(words[it].word.text) }.mapValues { (_, indices) ->
            indices.map { i ->
                val found = styles[i]
                val face = if (found.font.family == "Consolas") found.font else dominant.font
                InkStyle(face.deriveFont(found.font.style, dominant.font.size2D),
                    if (differentInks(found.ink, dominant.ink)) found.ink else dominant.ink)
            }.distinct().singleOrNull()
        }
        val tokens = target.trim().split(spaces)
        val counts = tokens.groupingBy(::key).eachCount()
        return tokens.map { token ->
            val k = key(token)
            val style = observed[k]
            if (k.isEmpty() || counts[k] != 1 || style == null || style == dominant) StyledToken(token, dominant)
            else {
                val start = token.indexOf(k)
                StyledToken(token, style, start, start + k.length)
            }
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
}
