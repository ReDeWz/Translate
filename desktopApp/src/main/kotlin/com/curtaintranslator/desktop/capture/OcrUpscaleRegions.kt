package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/** A frame region re-read at [OcrUpscaleRegions.SCALE]: [source] is the padded crop in capture pixels and
 * [core] the union of the small lines it re-reads. Only words centred in the core are replaced. */
internal data class UpscaleTile(val source: Rectangle, val core: Rectangle)

/** Tiles stacked top to bottom in one image; tile `i` starts at row [rows]`[i]`. */
internal class UpscaleMosaic(val image: BufferedImage, val tiles: List<UpscaleTile>, val rows: IntArray) {
    /** Maps words recognized in the mosaic back to capture pixels of the frame, exactly (integer offsets). */
    fun mapBack(lines: List<OcrRawLine>): List<OcrRawLine> = lines.flatMap { line ->
        line.words.mapNotNull { word ->
            val b = word.bounds
            val index = tileAt((b.top + b.bottom) / 2f, (b.left + b.right) / 2f) ?: return@mapNotNull null
            val dx = tiles[index].source.x.toFloat()
            val dy = (tiles[index].source.y - rows[index]).toFloat()
            index to OcrWord(BoundingBox(b.left + dx, b.top + dy, b.right + dx, b.bottom + dy), word.text)
        }.groupBy({ it.first }, { it.second }).values.map(::OcrRawLine)
    }

    private fun tileAt(y: Float, x: Float): Int? {
        for (i in tiles.indices) {
            val source = tiles[i].source
            if (y >= rows[i] && y < rows[i] + source.height && x >= 0 && x < source.width) return i
        }
        return null
    }
}

/**
 * Hybrid OCR: the frame is read once at a base scale chosen from its reading text; lines smaller than
 * that scale's comfort height are re-read together, upscaled 2.0x, in one stacked image per request.
 */
internal object OcrUpscaleRegions {
    const val SCALE = 2.0
    /** Gutter between stacked tiles: no recognized line can span two tiles. */
    private const val GUTTER = 16
    /** Stacked image height limit, so 2.0x stays well inside the engine's maximum dimension. */
    private const val MAX_MOSAIC_HEIGHT = 2400

    /** Lines below this height (capture pixels) are hard to read at [scale]; null when nothing is. */
    fun comfortPx(scale: Double): Float? = when {
        scale >= SCALE -> null
        scale >= 1.5 -> 14f
        else -> 20f
    }

    fun plan(lines: List<OcrRawLine>, comfortPx: Float, width: Int, height: Int): List<UpscaleTile> {
        val frame = Rectangle(width, height)
        val tiles = ArrayList<UpscaleTile>()
        for (line in lines) {
            if (line.words.isEmpty()) continue
            val top = floor(line.words.minOf { it.bounds.top }).toInt()
            val bottom = ceil(line.words.maxOf { it.bounds.bottom }).toInt()
            if (bottom - top >= comfortPx) continue
            val left = floor(line.words.minOf { it.bounds.left }).toInt()
            val right = ceil(line.words.maxOf { it.bounds.right }).toInt()
            val core = Rectangle(left, top, right - left, bottom - top).intersection(frame)
            // Padded by at least one line height on every side, so no small word touches the crop edge.
            val pad = max(core.height, 4)
            val source = Rectangle(core.x - pad, core.y - pad, core.width + 2 * pad, core.height + 2 * pad)
                .intersection(frame)
            if (!core.isEmpty && !source.isEmpty) tiles += UpscaleTile(source, core)
        }
        // Overlapping crops become one: a word is read once, never cut by a neighbour's edge.
        var merged = true
        while (merged) {
            merged = false
            loop@ for (i in tiles.indices) for (j in i + 1 until tiles.size) {
                if (!tiles[i].source.intersects(tiles[j].source)) continue
                tiles[i] = UpscaleTile(tiles[i].source.union(tiles[j].source), tiles[i].core.union(tiles[j].core))
                tiles.removeAt(j)
                merged = true
                break@loop
            }
        }
        return tiles.sortedWith(compareBy({ it.source.y }, { it.source.x }))
    }

    /** One stacked image per [MAX_MOSAIC_HEIGHT] rows of tiles. Gutters and the right of narrow tiles
     * take each tile's own corner colour, so no artificial edge looks like ink. */
    fun mosaics(frame: BufferedImage, tiles: List<UpscaleTile>): List<UpscaleMosaic> {
        val groups = ArrayList<MutableList<UpscaleTile>>()
        var used = 0
        for (tile in tiles) {
            val need = tile.source.height + GUTTER
            if (groups.isEmpty() || used + need > MAX_MOSAIC_HEIGHT) {
                groups += ArrayList<UpscaleTile>()
                used = GUTTER
            }
            groups.last() += tile
            used += need
        }
        return groups.map { group ->
            val width = group.maxOf { it.source.width }
            val height = GUTTER + group.sumOf { it.source.height + GUTTER }
            val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
            val pixels = IntArray(width)
            val rows = IntArray(group.size)
            var y = 0
            for ((i, tile) in group.withIndex()) {
                val s = tile.source
                val background = frame.getRGB(s.x, s.y) and 0xffffff
                java.util.Arrays.fill(pixels, background)
                for (row in y until y + GUTTER) image.setRGB(0, row, width, 1, pixels, 0, width)
                y += GUTTER
                rows[i] = y
                for (row in 0 until s.height) {
                    frame.getRGB(s.x, s.y + row, s.width, 1, pixels, 0, width)
                    for (x in s.width until width) pixels[x] = background
                    image.setRGB(0, y + row, width, 1, pixels, 0, width)
                }
                y += s.height
            }
            java.util.Arrays.fill(pixels, frame.getRGB(group.last().source.x, group.last().source.y) and 0xffffff)
            for (row in y until height) image.setRGB(0, row, width, 1, pixels, 0, width)
            UpscaleMosaic(image, group, rows)
        }
    }

    /** Words centred in a tile's core come from the upscaled read. A base word there that the upscaled
     * read did not overlap at all stays (nothing better was found); every other word stays as it was. */
    fun merge(base: List<OcrRawLine>, tiles: List<UpscaleTile>, upscaled: List<OcrRawLine>): List<OcrRawLine> {
        fun inCore(word: OcrWord): Boolean {
            val x = (word.bounds.left + word.bounds.right) / 2f
            val y = (word.bounds.top + word.bounds.bottom) / 2f
            return tiles.any { t ->
                x >= t.core.x - 2 && x < t.core.x + t.core.width + 2 && y >= t.core.y - 2 && y < t.core.y + t.core.height + 2
            }
        }
        val replaced = upscaled.mapNotNull { line -> line.words.filter(::inCore).takeIf { it.isNotEmpty() }?.let(::OcrRawLine) }
        val found = replaced.flatMap { it.words }
        fun superseded(word: OcrWord) = inCore(word) && found.any { other ->
            other.bounds.left < word.bounds.right && word.bounds.left < other.bounds.right &&
                other.bounds.top < word.bounds.bottom && word.bounds.top < other.bounds.bottom
        }
        val kept = base.mapNotNull { line -> line.words.filterNot(::superseded).takeIf { it.isNotEmpty() }?.let(::OcrRawLine) }
        return kept + replaced
    }
}
