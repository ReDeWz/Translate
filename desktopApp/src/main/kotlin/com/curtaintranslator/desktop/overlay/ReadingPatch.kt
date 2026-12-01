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

internal data class PatchRejection(val reason: String, val lines: Int, val chars: Int, val inks: Int,
                                   val paperShare: Double, val rimFlat: Boolean) {
    fun logEvent() = "event=patch_rejected reason=$reason lines=$lines chars=$chars inks=$inks " +
        "paperShare=${String.format(Locale.ROOT, "%.3f", paperShare)} rimFlat=$rimFlat"
}

internal object ReadingPatchBuilder {
    private val spaces = Regex("\\s+")

    /** Compatibility for the developer ink probe. A translation unit is never split by colour. */
    @Deprecated("Use the whole OCR block")
    @Suppress("UNUSED_PARAMETER")
    fun separateInks(image: BufferedImage, block: OcrTextBlock, sx: Float, sy: Float): List<OcrTextBlock> = listOf(block)

    fun build(image: BufferedImage, block: OcrTextBlock, translation: String, sx: Float, sy: Float,
              cache: PatchReuse? = null, controlLabel: Boolean = false, onReject: ((String) -> Unit)? = null): ReadingPatch? =
        build(image, block, translation, sx, sy, PatchContext(), cache, controlLabel,
            onReject?.let { callback -> { rejection -> callback(rejection.reason) } })

    fun build(image: BufferedImage, block: OcrTextBlock, translation: String, sx: Float, sy: Float,
              context: PatchContext, cache: PatchReuse? = null, controlLabel: Boolean = false,
              onDiagnostic: ((PatchRejection) -> Unit)? = null): ReadingPatch? {
        var surfaces = emptyList<PaperLine>()
        val vote = PaperVote()
        fun reject(reason: String): ReadingPatch? {
            if (onDiagnostic != null) {
                val evidence = surfaces.flatMap { it.words }.map { it.evidence }
                val inks = evidence.flatMap { listOfNotNull(it.pigment?.ink) + it.secondaryInks }.distinct()
                val total = surfaces.sumOf { it.slot.width.toLong() * it.slot.height }
                val matches = vote.candidate?.let { p -> surfaces.sumOf { it.paperPixels(p).toLong() } } ?: 0L
                onDiagnostic(PatchRejection(reason, block.lines.size, block.text.length, inks.size,
                    matches.toDouble() / total.coerceAtLeast(1L), evidence.isNotEmpty() && evidence.all { it.rimFlat }))
            }
            return null
        }
        val rows = block.pixelRows(image, sx, sy)
        if (rows.isEmpty() || translation.isBlank() || rows.size != block.lines.size ||
            rows.indices.any { rows[it].size != block.lines[it].size }) return reject("noGeometry")
        val slots = rows.map { row -> row.map { it.box }.reduce(Rectangle::union) }
        val source = slots.reduce(Rectangle::union)
        fun sample(word: SourceWord): SampledWord {
            val pixels = WordPixels(image, word.box)
            return SampledWord(word, pixels, StyleSampler.sample(pixels, bullet = word.isBullet))
        }
        // Recompute control expansion even on a cache hit: a new icon may narrow the slot.
        val control = if (controlLabel && rows.size == 1) sample(rows.first().first()) else null
        val controlPaper = control?.evidence?.pigment?.takeIf { it.flatRim }
        val baseBox = if (controlPaper != null) controlSpace(image, source, controlPaper.paper) else source
        val overflow = if (controlLabel) null else clearOverflow(image, slots, source, context.bottomLimit)
        val key = cache?.let {
            var hash = if (controlLabel) 2L else 1L
            hash = 31 * hash + context.family.hashCode()
            hash = 31 * hash + (overflow?.second?.toLong() ?: 0L)
            for (row in rows) {
                hash = hash * 31 + row.size
                for ((word, r) in row) {
                    hash = 31 * hash + word.text.hashCode()
                    hash = 31 * (31 * hash + r.x - baseBox.x) + r.y - baseBox.y
                    hash = 31 * (31 * hash + r.width) + r.height
                }
            }
            it.key(image, baseBox, hash, translation, if (controlLabel) listOf(baseBox) else slots)
        }
        if (key != null) cache.get(key, baseBox)?.let {
            return if (it.pixels.height == baseBox.height) it else
                it.copy(box = Rectangle(baseBox.x, baseBox.y, it.pixels.width, it.pixels.height))
        }

        surfaces = rows.mapIndexed { i, row ->
            PaperLine(image, slots[i], row.map { if (control != null && control.word == it) control else sample(it) })
                .also { it.vote(vote) }
        }
        val words = surfaces.flatMap { it.words }
        // A surviving vote is only a hypothesis. Anchor it to a word whose rim
        // independently identified the same background, before retrying any word.
        val paper = vote.candidate?.takeIf { color -> words.any { w ->
            w.evidence.pigment?.let { it.anchored && distance(it.paper, color) <= 12 } == true
        } }
        for (word in words) {
            if (paper != null && word.evidence.pigment == null && word.evidence.rejection == "paper")
                word.evidence = StyleSampler.sample(word.pixels, paper, word.word.isBullet)
            if (word.evidence.pigment == null) return reject(word.evidence.rejection)
        }

        // A coloured alternate surface may be a selection. Do not treat it as
        // a neutral inline code chip, or fall back to erasing its source glyphs.
        val papers = words.map { it.evidence.pigment!!.paper }.distinct()
        val background = paper ?: papers.first()
        if (papers.any { p -> selectionContrast(p, background) } ||
            papers.size > 1 && surfaces.any { it.hasContinuousHighlight(background) }) return reject("paper")
        val support = paper?.let { p -> surfaces.mapNotNull { it.flatSupport(p) } }.orEmpty()
        val flatPaper = paper?.takeIf {
            support.size == surfaces.size && support.sumOf { it.matching.toLong() } * 3 >=
                support.sumOf { it.samples.toLong() } * 2
        }
        if (flatPaper == null && papers.any { distance(it, background) > 36 }) return reject("paper")
        val gapMasks = if (flatPaper != null) support.map { it.protectedGap }
            else surfaces.map { it.verifiedGapMask() ?: return reject("paper") }
        val marks = mutableListOf<WordMark>()
        val styles = words.map { w ->
            val pigment = w.evidence.pigment!!
            val face = GlyphMaskCache.match(w.pixels, w.word, pigment, context.family, w.evidence.secondaryInks)
            val ink = if (w.evidence.hasColourOutliers) {
                // Page typography constrains the translation, not the source lettering.
                val sourceFace = if (context.family == null) face else
                    GlyphMaskCache.match(w.pixels,w.word,pigment,secondaryInks=w.evidence.secondaryInks)
                val foreground = StyleSampler.classifyForeground(w,sourceFace)
                marks += foreground.marks
                foreground.ink
            } else pigment.ink
            InkStyle(face,ink)
        }
        val letters = block.text.filter(Char::isLetter)
        val target = if (letters.count(Char::isUpperCase) >= 4 && letters.none(Char::isLowerCase))
            translation.uppercase(Locale.ROOT) else translation
        val dominant = dominantStyle(words, styles, rows, slots)
        val tokens = targetStyles(target, words, styles, dominant)
        // Expanded controls borrow only independently verified blank space, not another line.
        val originalSlots = if (controlPaper != null) listOf(baseBox) else slots
        val extra = overflow?.takeIf { flatPaper != null && distance(it.second, flatPaper) <= 6 }?.first
        val spans = if (marks.isEmpty()) emptyList() else originalSlots.map { slot -> freeSpans(slot,marks) }
        val available = if (marks.isEmpty()) originalSlots else spans.flatten()
        val reflow = BlockReflow.fit(tokens, available, dominant, extra) ?: return reject("fit")
        val fragments = reflow.lines
        val usedExtra = extra?.takeIf { fragments.size > available.size }
        val drawSlots = if (usedExtra == null) available else available + usedExtra
        // Two fragments on either side of an icon still share a baseline and are one line.
        var index = 0
        val lines = if (marks.isEmpty()) fragments else spans.map { row ->
            row.map { fragments[index++] }.filter(String::isNotEmpty).joinToString(" ")
        } + fragments.drop(available.size)
        val box = usedExtra?.let(baseBox::union) ?: baseBox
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
            marks.forEach { it.reveal(sprite,box) }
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
        return ReadingPatch(sprite, box, lines, drawnFont(dominant.font), reflow.widthScale, inks, fonts)
            .also { if (key != null) cache.put(key, it) }
    }

    private fun <T> List<T>.consecutiveDistinct() = filterIndexed { i, value -> i == 0 || value != this[i - 1] }

    /** Reserve the mark before shaping text, rather than punching a hole in a translated glyph. */
    private fun freeSpans(slot: Rectangle, marks: List<WordMark>): List<Rectangle> {
        val end = slot.x+slot.width
        var start = slot.x
        return buildList {
            for (box in marks.map { it.bounds }.filter(slot::intersects).sortedBy { it.x }) {
                val left = (box.x-1).coerceIn(slot.x,end)
                if (left > start) add(Rectangle(start,slot.y,left-start,slot.height))
                start = max(start,(box.x+box.width+1).coerceAtMost(end))
            }
            if (start < end) add(Rectangle(start,slot.y,end-start,slot.height))
        }
    }

    private fun dominantStyle(words: List<SampledWord>, styles: List<InkStyle>,
                              rows: List<List<SourceWord>>, slots: List<Rectangle>): InkStyle {
        // Count characters rather than boxes; two disjoint runs of body text still vote together.
        fun <T> vote(indices: List<Int>, key: (Int) -> T): T = indices.groupBy(key)
            .maxBy { (_, members) -> members.sumOf { words[it].word.text.length } }.key
        val all = styles.indices.filterNot { words[it].word.isBullet }.ifEmpty { styles.indices.toList() }
        val inks = mutableListOf<Int>()
        val ink = vote(all) { i ->
            inks.firstOrNull { !differentInks(it, styles[i].ink) } ?: styles[i].ink.also { inks.add(it) }
        }
        // A regular link counts towards regular weight even when its ink differs.
        val weight = vote(all) { styles[it].font.style }
        val face = vote(all.filter { styles[it].font.style == weight }) { styles[it].font }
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
        fun normalized(i: Int): InkStyle {
            val found = styles[i]
            val face = if (found.font.family == "Consolas") found.font else dominant.font
            return InkStyle(face.deriveFont(found.font.style, dominant.font.size2D),
                if (differentInks(found.ink, dominant.ink)) found.ink else dominant.ink)
        }
        val first = words.indexOfFirst { !it.word.isBullet }
        val end = words.indexOfFirst { it.word.text.endsWith(':') || it.word.text.endsWith('—') }
        val prefix = if (first >= 0 && end >= first) first..end else IntRange.EMPTY
        val label = prefix.firstOrNull()?.let(::normalized)?.takeIf { style ->
            val bold = style.font.isBold && !dominant.font.isBold
            val coloured = differentInks(style.ink, dominant.ink)
            (bold || coloured) && prefix.all { i ->
                words[i].word.text.none(Char::isLetterOrDigit) ||
                    ((!bold || styles[i].font.isBold) && (!coloured || !differentInks(styles[i].ink, style.ink)))
            }
        }
        val observed = words.indices.groupBy { key(words[it].word.text) }.mapValues { (_, indices) ->
            indices.map { if (label != null && it in prefix) dominant else normalized(it) }.distinct().singleOrNull()
        }
        val tokens = target.trim().split(spaces)
        val counts = tokens.groupingBy(::key).eachCount()
        val delimiter = if (label == null) -1 else tokens.indexOfFirst { ':' in it || '—' in it }
        return tokens.mapIndexed { i, token ->
            if (label != null && i <= delimiter) {
                val stop = if (i == delimiter) token.indexOfAny(charArrayOf(':', '—')) + 1 else token.length
                return@mapIndexed StyledToken(token, label, end = stop)
            }
            val k = key(token)
            val style = observed[k]
            if (k.isEmpty() || counts[k] != 1 || style == null || style == dominant) StyledToken(token, dominant)
            else {
                val start = token.indexOf(k)
                StyledToken(token, style, start, start + k.length)
            }
        }
    }

    private fun selectionContrast(a: Int, b: Int): Boolean {
        fun delta(shift: Int) = (a ushr shift and 255) - (b ushr shift and 255)
        val r = delta(16); val g = delta(8); val blue = delta(0)
        return maxOf(r, g, blue) - minOf(r, g, blue) > 32
    }

    /** Prove the entire strip, including its gutter, before offering a layout slot.
     * The cache only needs the outcome and colour of this proof, never the frame. */
    private fun clearOverflow(image: BufferedImage, slots: List<Rectangle>, source: Rectangle,
                              bottomLimit: Int): Pair<Rectangle, Int>? {
        val bottom = source.y + source.height
        if (bottomLimit <= bottom) return null
        val last = slots.last()
        val gap = if (slots.size == 1) last.height / 4 else
            (last.y - slots[slots.lastIndex - 1].maxY.toInt()).coerceIn(1, last.height)
        val rect = Rectangle(last.x, bottom + max(1, gap), source.x + source.width - last.x, last.height)
        if (rect.y + rect.height > min(image.height, bottomLimit)) return null
        val pixels = image.getRGB(rect.x, bottom, rect.width, rect.y + rect.height - bottom, null, 0, rect.width)
        val paper = pixels.first()
        return if (pixels.all { distance(it, paper) <= 6 }) rect to paper else null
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
