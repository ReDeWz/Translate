package com.curtaintranslator.desktop.qa

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.capture.OcrWord
import com.curtaintranslator.desktop.overlay.BlockReflow
import com.curtaintranslator.desktop.overlay.ReadingPatchBuilder
import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Color
import java.awt.Font
import java.awt.font.TextLayout
import java.awt.image.BufferedImage
import java.util.Locale
import kotlin.math.abs

internal data class TypographyScore(
    val familyCorrect: Boolean,
    val styleCorrect: Boolean,
    val sizeErrorPx: Double?,
    val iou: Double,
)

internal object TypographyRoundTrip {
    fun score(view: BenchViewport, word: BenchWord): TypographyScore {
        val r = word.box
        val bounds = BoundingBox(r.x.toFloat(), r.y.toFloat(), r.right.toFloat(), r.bottom.toFloat())
        val block = OcrTextBlock(bounds, word.text, 1, r.height.toFloat(),
            listOf(listOf(OcrWord(bounds, word.text))))

        // Use the real sampler, face matcher and fitted size on a single-word block.
        // No page-family override: the corpus intentionally mixes unrelated faces.
        val font = ReadingPatchBuilder.build(view.image, block, word.text, 1f, 1f)?.font
            ?: return TypographyScore(false, false, null, 0.0)
        // Known colours and the untouched paper are for scoring only, never detection.
        val source = sourceGlyphMask(view.image, view.paper, r, word.ink)
        val estimate = renderedGlyphMask(word.text, font)
        return TypographyScore(font.getFamily(Locale.ROOT).equals(word.family, ignoreCase = true),
            font.style == word.style, abs(font.size2D - word.pixelSize).toDouble(), glyphIou(source, estimate))
    }
}

internal data class GlyphMask(val width: Int, val height: Int, val ink: BooleanArray)

internal fun sourceGlyphMask(image: BufferedImage, paper: BufferedImage, box: BenchBox, ink: Int): GlyphMask {
    val pixels = image.getRGB(box.x, box.y, box.width, box.height, null, 0, box.width)
    val background = paper.getRGB(box.x, box.y, box.width, box.height, null, 0, box.width)
    val mask = BooleanArray(pixels.size)
    var left = box.width
    var right = -1
    var top = box.height
    var bottom = -1
    for (i in pixels.indices) {
        val p = pixels[i]
        val bg = background[i]
        val r = (bg ushr 16) and 255
        val g = (bg ushr 8) and 255
        val b = bg and 255
        val dr = ((ink ushr 16) and 255) - r
        val dg = ((ink ushr 8) and 255) - g
        val db = (ink and 255) - b
        val projection = (((p ushr 16) and 255) - r) * dr +
            (((p ushr 8) and 255) - g) * dg + ((p and 255) - b) * db
        if (2 * projection <= dr * dr + dg * dg + db * db) continue
        mask[i] = true
        val x = i % box.width
        val y = i / box.width
        left = minOf(left, x)
        right = maxOf(right, x)
        top = minOf(top, y)
        bottom = maxOf(bottom, y)
    }
    if (right < left) return GlyphMask(0, 0, BooleanArray(0))
    val width = right - left + 1
    val height = bottom - top + 1
    // Align tight ink origins to isolate face/style/size from word placement. No resizing.
    return GlyphMask(width, height, BooleanArray(width * height) {
        mask[(top + it / width) * box.width + left + it % width]
    })
}

internal fun glyphIou(a: GlyphMask, b: GlyphMask): Double {
    var both = 0
    for (y in 0 until minOf(a.height, b.height)) for (x in 0 until minOf(a.width, b.width)) {
        if (a.ink[y * a.width + x] && b.ink[y * b.width + x]) both++
    }
    val union = a.ink.count { it } + b.ink.count { it } - both
    return if (union == 0) 0.0 else both.toDouble() / union
}

internal fun renderedGlyphMask(text: String, font: Font): GlyphMask {
    val (image, paper, box) = renderGlyphFixture(text, font, ink = 0, background = 0xffffff)
    return sourceGlyphMask(image, paper, box, ink = 0)
}

internal fun renderGlyphFixture(text: String, font: Font, ink: Int, background: Int):
    Triple<BufferedImage, BufferedImage, BenchBox> {
    val frc = BlockReflow.frc
    val layout = TextLayout(text, font, frc)
    val bounds = layout.getPixelBounds(frc, 0f, 0f)
    val pad = 4
    val width = bounds.width + 2 * pad
    val height = bounds.height + 2 * pad
    val paper = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    val bg = paper.createGraphics()
    try {
        bg.color = Color(background)
        bg.fillRect(0, 0, width, height)
    } finally { bg.dispose() }
    val g = image.createGraphics()
    try {
        g.drawImage(paper, 0, 0, null)
        configureBenchText(g)
        g.color = Color(ink)
        layout.draw(g, (pad - bounds.x).toFloat(), (pad - bounds.y).toFloat())
    } finally { g.dispose() }
    return Triple(image, paper, BenchBox(0, 0, width, height))
}
