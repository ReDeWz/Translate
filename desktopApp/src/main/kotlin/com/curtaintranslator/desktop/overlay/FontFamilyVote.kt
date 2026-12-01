package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrTextBlock
import java.awt.image.BufferedImage
import kotlin.math.floor

/** Without a page inventory, stay inside the source slots. Coordinates are capture pixels. */
internal data class PatchContext(val family: String? = null, val bottomLimit: Int = 0)

internal class PageTypography(
    val family: Lazy<String>,
    private val blocks: List<OcrTextBlock>,
    private val sy: Float,
    private val height: Int,
) {
    fun contextFor(block: OcrTextBlock): PatchContext {
        val b = block.bounds
        val next = blocks.asSequence().filter { it !== block }.map { it.bounds }
            .filter { it.left < b.right && it.right > b.left && it.bottom > b.bottom }
            .minOfOrNull { floor(it.top / sy + 0.0001f).toInt() } ?: height
        return PatchContext(family.value, next)
    }
}

/** OCR owns no page ID. Recognise a continuing viewport by overlapping content and
 * glyph samples relative to the word, not absolute screen positions or delivery order. */
internal class FontFamilyVote {
    private var previous = emptySet<Long>()
    private var family = lazy { GlyphMaskCache.defaultFamily }

    fun forPage(image: BufferedImage, blocks: List<OcrTextBlock>, sx: Float, sy: Float): PageTypography {
        // One informative glyph sample per block, one vote per block. A toolbar or
        // a long paragraph must not acquire more votes just by containing more words.
        val samples = blocks.mapNotNull { block ->
            val word = block.pixelRows(image, sx, sy).asSequence().flatten()
                .maxByOrNull { it.text.count(Char::isLetterOrDigit) } ?: return@mapNotNull null
            val r = word.box
            var hash = (block.text.hashCode().toLong() * 31 + r.width) * 31 + r.height
            for (j in 1..3) for (i in 1..7) {
                hash = hash * 31 + image.getRGB(r.x + r.width * i / 8, r.y + r.height * j / 4)
            }
            hash to word
        }
        val keys = samples.mapTo(mutableSetOf()) { it.first }
        val overlap = keys.count { it in previous }
        if (previous.isEmpty() || overlap * 2 < maxOf(previous.size, keys.size)) {
            val retainingStyle = overlap > 0 && family.isInitialized()
            // Let recognition return and provider requests start immediately. Local
            // labels and remote batches share one thread-safe first layout vote.
            family = lazy {
                val votes = samples.mapNotNull { (_, word) ->
                    val pixels = WordPixels(image, word.box)
                    val evidence = StyleSampler.sample(pixels, bullet = word.isBullet)
                    val pigment = evidence.pigment ?: return@mapNotNull null
                    GlyphMaskCache.match(pixels, word, pigment, secondaryInks = evidence.secondaryInks).family
                }.groupingBy { it }.eachCount()
                votes.keys.maxWithOrNull(compareBy<String> { votes.getValue(it) }
                    .thenBy { GlyphMaskCache.isUiFamily(it) }.thenBy { it }) ?: GlyphMaskCache.defaultFamily
            }
            // A rendered survivor may need restyling. Resolve this replacement on
            // the OCR worker so the scene can compare actual names without blocking tracking.
            if (retainingStyle) family.value
        }
        previous = keys
        return PageTypography(family, blocks, sy, image.height)
    }
}
