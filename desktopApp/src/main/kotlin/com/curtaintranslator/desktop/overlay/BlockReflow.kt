package com.curtaintranslator.desktop.overlay

import java.awt.Color
import java.awt.Font
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.font.FontRenderContext
import java.awt.font.TextAttribute
import java.awt.font.TextLayout
import java.awt.font.TextMeasurer
import java.text.AttributedString
import kotlin.math.max
import kotlin.math.min

internal data class InkStyle(val font: Font, val ink: Int)
internal data class StyledToken(val text: String, val style: InkStyle, val from: Int = 0, val end: Int = text.length)

/** Shape whole target lines, not OCR word boxes. Shaping is shared by every fit trial;
 * horizontal compression and point size are properties of the block, not of a line. */
internal class BlockReflow private constructor(
    private val rows: List<Line?>, val sizeScale: Double, val widthScale: Double,
) {
    private data class Line(val text: String, val layout: TextLayout)
    val lines get() = rows.map { it?.text.orEmpty() }

    fun draw(g: Graphics2D, slots: List<Rectangle>, centered: Boolean) {
        for ((i, row) in rows.withIndex()) {
            if (row == null) continue
            val slot = slots[i]
            val bounds = row.layout.bounds
            val sx = sizeScale * widthScale
            val x = slot.x + if (centered) (slot.width - bounds.width * sx) / 2 else 0.0
            val y = slot.centerY - bounds.centerY * sizeScale
            val canvas = g.create() as Graphics2D
            try {
                canvas.clip(slot)
                canvas.translate(x - bounds.x * sx, y)
                canvas.scale(sx, sizeScale)
                row.layout.draw(canvas, 0f, 0f)
            } finally { canvas.dispose() }
        }
    }

    companion object {
        val frc = FontRenderContext(null, true, true)
        private const val MIN_WIDTH = 0.85
        const val MIN_EM = 10f

        fun fit(tokens: List<StyledToken>, slots: List<Rectangle>, dominant: InkStyle, extra: Rectangle? = null): BlockReflow? {
            val text = tokens.joinToString(" ") { it.text }
            val attributed = AttributedString(text)
            attributed.addAttribute(TextAttribute.FONT, dominant.font)
            attributed.addAttribute(TextAttribute.FOREGROUND, Color(dominant.ink))
            val starts = IntArray(tokens.size)
            var cursor = 0
            for ((i, token) in tokens.withIndex()) {
                starts[i] = cursor
                cursor += token.text.length + if (i < tokens.lastIndex) 1 else 0
                if (token.style != dominant) {
                    val from = starts[i] + token.from
                    val to = starts[i] + token.end
                    attributed.addAttribute(TextAttribute.FONT, token.style.font, from, to)
                    attributed.addAttribute(TextAttribute.FOREGROUND, Color(token.style.ink), from, to)
                }
            }
            val measurer = TextMeasurer(attributed.iterator, frc)
            val layouts = mutableMapOf<Pair<Int, Int>, TextLayout>()
            fun end(i: Int) = starts[i] + tokens[i].text.length
            fun layout(first: Int, last: Int) = layouts.getOrPut(first to last) {
                measurer.getLayout(starts[first], end(last))
            }

            fun wrap(size: Double, width: Double, available: List<Rectangle> = slots): BlockReflow? {
                val rows = mutableListOf<Line?>()
                var first = 0
                for (slot in available) {
                    var last = first - 1
                    // getLineBreakIndex is based on advances. Verify the actual ink bounds
                    // on both sides of that estimate (bearings and italic overhangs differ).
                    if (first < tokens.size) {
                        val stop = measurer.getLineBreakIndex(starts[first], (slot.width / (size * width)).toFloat())
                        var lo = first
                        var hi = tokens.size
                        while (lo < hi) {
                            val m = (lo + hi) ushr 1
                            if (end(m) <= stop) lo = m + 1 else hi = m
                        }
                        fun fits(i: Int): Boolean {
                            val b = layout(first, i).bounds
                            return b.width * size * width <= slot.width && b.height * size <= slot.height
                        }
                        last = lo - 1
                        while (last >= first && !fits(last)) last--
                        while (last + 1 < tokens.size && fits(last + 1)) last++
                    }
                    if (last < first) rows.add(null) else {
                        rows.add(Line(text.substring(starts[first], end(last)), layout(first, last)))
                        first = last + 1
                    }
                }
                return if (first == tokens.size) BlockReflow(rows, size, width) else null
            }

            wrap(1.0, 1.0)?.let { return it }
            // Keep the largest readable size, preferring less compression at that size.
            fun largest(low: Double, high: Double, initial: BlockReflow, trial: (Double) -> BlockReflow?): BlockReflow {
                var a = low; var b = high; var best = initial
                repeat(7) {
                    val middle = (a + b) / 2
                    val result = trial(middle)
                    if (result == null) b = middle else { a = middle; best = result }
                }
                return best
            }
            wrap(1.0, MIN_WIDTH)?.let { return largest(MIN_WIDTH, 1.0, it) { w -> wrap(1.0, w) } }
            if (extra != null) {
                val extended = slots + extra
                wrap(1.0, 1.0, extended)?.let { return it }
                wrap(1.0, MIN_WIDTH, extended)?.let {
                    return largest(MIN_WIDTH, 1.0, it) { w -> wrap(1.0, w, extended) }
                }
            }
            val floor = min(1.0, max(0.65, MIN_EM.toDouble() / dominant.font.size2D))
            val smallest = wrap(floor, MIN_WIDTH) ?: return null
            val shrunk = largest(floor, 1.0, smallest) { size -> wrap(size, MIN_WIDTH) }
            // A taller target glyph can be height-limited without needing any compression.
            return wrap(shrunk.sizeScale, 1.0) ?: shrunk
        }
    }
}
