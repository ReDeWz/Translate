package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.capture.OcrWord
import java.awt.Color
import java.awt.Font
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.font.TextLayout
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import kotlin.math.*

internal data class SourceWord(val source: OcrWord, val box: Rectangle) {
    val text get() = source.text
    val isBullet get() = text.length == 1 && text[0] in "•‣▪◦●·"
}

internal fun OcrTextBlock.pixelRows(image: BufferedImage, sx: Float, sy: Float): List<List<SourceWord>> {
    val screen = Rectangle(0, 0, image.width, image.height)
    return lines.map { row -> row.mapNotNull { word ->
        val b = word.bounds
        val x = floor(b.left / sx + 0.0001f).toInt()
        val y = floor(b.top / sy + 0.0001f).toInt()
        val rect = Rectangle(x, y, ceil(b.right / sx - 0.0001f).toInt() - x,
            ceil(b.bottom / sy - 0.0001f).toInt() - y).intersection(screen)
        if (rect.isEmpty || word.text.isBlank()) null else SourceWord(word, rect)
    } }.filter { it.isNotEmpty() }
}

internal fun distance(a: Int, b: Int) = abs((a ushr 16 and 255) - (b ushr 16 and 255)) +
    abs((a ushr 8 and 255) - (b ushr 8 and 255)) + abs((a and 255) - (b and 255))

internal fun differentInks(a: Int, b: Int): Boolean {
    val r = (a ushr 16 and 255) - (b ushr 16 and 255)
    val g = (a ushr 8 and 255) - (b ushr 8 and 255)
    val d = (a and 255) - (b and 255)
    return maxOf(r, g, d) - minOf(r, g, d) > 30 || abs(r) + abs(g) + abs(d) > 90
}

internal data class Pigment(val paper: Int, val ink: Int, val flatRim: Boolean, val anchored: Boolean = flatRim)
internal data class Evidence(val pigment: Pigment? = null, val rejection: String = "paper",
                            val rimFlat: Boolean = pigment?.flatRim == true, val secondaryInks: List<Int> = emptyList(),
                            val hasColourOutliers: Boolean = false)

/** One bulk colour conversion serves the vote, font comparison and source-ink mask. */
internal class WordPixels private constructor(val box: Rectangle, val ring: Rectangle, private val data: IntArray) {
    constructor(image: BufferedImage, box: Rectangle) : this(image,box,
        Rectangle(box).apply { grow(1, 1) }.intersection(Rectangle(0, 0, image.width, image.height)))
    private constructor(image: BufferedImage, box: Rectangle, ring: Rectangle) :
        this(box,ring,image.getRGB(ring.x, ring.y, ring.width, ring.height, null, 0, ring.width))
    operator fun get(x: Int, y: Int) = data[(y - ring.y) * ring.width + x - ring.x]

    fun without(components: List<IntArray>, paper: Int): WordPixels {
        val clean = data.copyOf()
        for (indices in components) for (i in indices) {
            val x = box.x+i%box.width
            val y = box.y+i/box.width
            clean[(y-ring.y)*ring.width+x-ring.x] = paper
        }
        return WordPixels(box,ring,clean)
    }
}

internal class WordMark(val bounds: Rectangle, private val pixels: WordPixels, private val paper: Int,
                        private val indices: IntArray) {
    fun reveal(sprite: BufferedImage, origin: Rectangle) {
        val word = pixels.box
        for (i in indices) {
            val x = word.x+i%word.width
            val y = word.y+i/word.width
            sprite.setRGB(x-origin.x,y-origin.y,0)
            // Keep the faint antialiased edge too, without revealing neighbouring source letters.
            for (ny in max(word.y,y-1)..min(word.y+word.height-1,y+1))
                for (nx in max(word.x,x-1)..min(word.x+word.width-1,x+1))
                    if (distance(pixels[nx,ny],paper) in 1..20) sprite.setRGB(nx-origin.x,ny-origin.y,0)
        }
    }
}

internal data class WordForeground(val ink: Int, val marks: List<WordMark>)

/** All votes are local to one OCR word, in the same physical pixels used for erasure. */
internal object StyleSampler {
    fun sample(pixels: WordPixels, blockPaper: Int? = null, bullet: Boolean = false): Evidence {
        val r = pixels.box
        val ring = pixels.ring
        val right = r.x + r.width
        val bottom = r.y + r.height
        val rim = IntArray(2 * (r.width + r.height))
        var n = 0
        for (x in r.x until right) {
            if (r.y > 0) rim[n++] = pixels[x, r.y - 1]
            if (bottom < ring.y + ring.height) rim[n++] = pixels[x, bottom]
        }
        for (y in r.y until bottom) {
            if (r.x > 0) rim[n++] = pixels[r.x - 1, y]
            if (right < ring.x + ring.width) rim[n++] = pixels[right, y]
        }
        val interior = IntArray(r.width * r.height)
        var stored = 0
        for (y in r.y until bottom) for (x in r.x until right) interior[stored++] = pixels[x, y]
        // The median is an observed colour. A split black/white rim is not a paper vote.
        rim.sort(0, n)
        val edge = if (n > 0) rim[n / 2] else 0
        val flat = n >= 4 && (0 until n).count { distance(edge, rim[it]) <= 36 } >= n * 0.90
        val cleanSides = !flat && corroboratingRim(pixels, edge)
        val anchored = flat || cleanSides
        val paper = if (blockPaper != null) {
            // A neighbour can contaminate one side of a tight OCR box. Unlike a
            // mottled rim, the remaining sides still give coherent strips of paper.
            if (interior.count { distance(blockPaper, it) <= 36 } <= interior.size / 2 ||
                !corroboratingRim(pixels, blockPaper)) return Evidence()
            blockPaper
        } else if (anchored) {
            val support = interior.count { distance(edge, it) <= 45 }
            // A tight OCR bullet can be almost entirely ink. Only the known small
            // list marker gets this exception, and it still needs an independent rim.
            val marker = bullet && flat && r.width <= r.height * 2 && r.height <= 32
            if (!marker && support < interior.size * 0.20) return Evidence(rimFlat = flat)
            // A dark outline around white paper is not the paper. Check an independent
            // inner perimeter when the outer rim contradicts the majority inside the word.
            if (!marker && support < interior.size * 0.50) {
                var agree = 0
                for (x in r.x until right) {
                    if (distance(edge, pixels[x, r.y]) <= 45) agree++
                    if (distance(edge, pixels[x, bottom-1]) <= 45) agree++
                }
                for (y in r.y until bottom) {
                    if (distance(edge, pixels[r.x, y]) <= 45) agree++
                    if (distance(edge, pixels[right-1, y]) <= 45) agree++
                }
                if (agree < 2 * (r.width + r.height) * 0.30) return Evidence(rimFlat = flat)
            }
            edge
        } else {
            interior.sort()
            val candidate = interior[interior.size / 2]
            val agree = interior.count { distance(candidate, it) <= 36 }
            val rimAgree = (0 until n).count { distance(candidate, rim[it]) <= 36 }
            if (agree < interior.size * 0.75 || agree + rimAgree < (interior.size + n) * 0.72) return Evidence()
            candidate
        }

        val distances = IntArray(766)
        var count = 0
        for (p in interior) {
            val d = distance(p, paper)
            if (d > 20) { distances[d]++; interior[count++] = p }
        }
        if (count == 0) return Evidence(rejection = "ink", rimFlat = flat)
        var endpoint = 765
        var support = distances[endpoint]
        while (support < (count + 99) / 100) support += distances[--endpoint]
        val low = max(0, endpoint - max(5, endpoint / 30))
        var size = 0
        var outliers = 0
        // Reuse the primitive buffer for the high-coverage sample; no per-pixel hash entries.
        for (i in 0 until count) if (distance(interior[i], paper) in low..endpoint+3) interior[size++] = interior[i]
        interior.sort(0, size)
        var maxCount = 0
        visitGroups(interior, size) { _, freq -> maxCount = max(maxCount, freq) }
        var ink = interior[0]
        var bestDistance = -1
        var bestCount = 0
        visitGroups(interior, size) { p, freq ->
            val d = distance(p, paper)
            if (freq * 4 >= maxCount && (d > bestDistance || d == bestDistance && freq > bestCount)) {
                ink = p; bestDistance = d; bestCount = freq
            }
        }
        for (y in r.y until bottom) for (x in r.x until right) {
            val p = pixels[x, y]
            if (distance(p, paper) <= 20 || onColorSegment(p, paper, ink)) continue
            // LCD fringes are allowed only on independently verified flat paper.
            if (flat && onColorSegment(mean(pixels[max(ring.x, x-1), y], p, pixels[min(ring.x+ring.width-1, x+1), y]), paper, ink)) continue
            interior[outliers++] = p
        }
        // A foreground-colour change is not a background change. Require a small
        // set of observed colour endpoints on anchored paper, not arbitrary RGB art.
        val inks = mutableListOf(ink)
        val hasColourOutliers = outliers != 0
        var winningShare = count - outliers
        val mixed = outliers > count * 0.18
        if (mixed && ((!anchored && blockPaper == null) || count > interior.size * 0.76)) return Evidence(rimFlat = flat)
        while (mixed && outliers > max(2, count / 12)) {
            if (inks.size == 4) return Evidence(rimFlat = flat)
            interior.sort(0, outliers)
            var other = interior[0]
            var frequency = 0
            visitGroups(interior, outliers) { color, n ->
                if (n > frequency) { other = color; frequency = n }
            }
            if (frequency < 2) return Evidence(rimFlat = flat)
            inks += other
            var left = 0
            for (i in 0 until outliers) {
                if (!onColorSegment(interior[i], paper, other)) interior[left++] = interior[i]
            }
            if (outliers - left > winningShare) { ink = other; winningShare = outliers - left }
            outliers = left
        }
        if (crossesWord(pixels, paper, max(32, inks.minOf { distance(paper, it) }/3), interior) ||
            (!bullet && containsNonTextField(pixels, paper))) return Evidence(rimFlat = flat)
        return Evidence(Pigment(paper, ink, flat, anchored), secondaryInks = inks.filterNot { it == ink },
            hasColourOutliers = hasColourOutliers)
    }

    /** A coloured letter can join or split at antialiased edges. Compare its actual
     * pixels to the whole shaped word, not its bounding box to one model component. */
    fun classifyForeground(word: SampledWord, face: Font): WordForeground {
        val p = word.pixels
        val r = p.box
        val style = checkNotNull(word.evidence.pigment)
        val mask = ByteArray(r.width*r.height) { i ->
            if (distance(p[r.x+i%r.width,r.y+i/r.width],style.paper) > 20) 1 else 0
        }
        // Connectivity depends on paper, not the provisional ink winner. A larger
        // status mark can win that vote over a narrow stem of the actual word.
        val islands = mutableListOf<Pair<Rectangle,IntArray>>()
        val queue = IntArray(mask.size)
        components(mask.copyOf(),r.width,queue) { box,count ->
            islands += box to queue.copyOf(count)
        }
        val unchanged = WordForeground(style.ink,emptyList())
        if (islands.isEmpty()) return unchanged

        val boxes = islands.map { it.first }
        val bounds = boxes.reduce(Rectangle::union)
        val trials = mutableSetOf(bounds)
        // A trailing icon inside the OCR box must not stretch the last recognised
        // letter onto itself. Only a sole extremum can change the fitted bounds.
        fun withoutEdge(edge: (Rectangle) -> Boolean) {
            val mark = boxes.singleOrNull(edge) ?: return
            boxes.filterNot { it === mark }.reduceOrNull(Rectangle::union)?.let(trials::add)
        }
        withoutEdge { it.x == bounds.x }; withoutEdge { it.maxX == bounds.maxX }
        withoutEdge { it.y == bounds.y }; withoutEdge { it.maxY == bounds.maxY }
        val outline = TextLayout(word.word.text,face,BlockReflow.frc).getOutline(null)
        val b = outline.bounds2D
        var best = ByteArray(mask.size)
        var bestScore = -1.0
        if (!b.isEmpty) for (trial in trials) {
            val model = BufferedImage(r.width,r.height,BufferedImage.TYPE_BYTE_GRAY)
            val g = model.createGraphics()
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g.translate(trial.x,trial.y)
                g.scale(trial.width/b.width,trial.height/b.height)
                g.translate(-b.x,-b.y)
                g.color = Color.WHITE
                g.fill(outline)
            } finally { g.dispose() }
            val ink = (model.raster.dataBuffer as DataBufferByte).data
            var matches = 0
            var total = 0
            for (y in trial.y until trial.y+trial.height) for (x in trial.x until trial.x+trial.width) {
                val i = y*r.width+x
                val observed = mask[i].toInt() != 0
                val expected = (ink[i].toInt() and 255) > 20
                if (observed) total++
                if (expected) total++
                if (observed && expected) matches++
            }
            // Compare silhouette agreement at a plausible text height and aspect ratio.
            // A rectangle can cover a dot perfectly if we squash a thin "I" into a square.
            val sx = trial.width/b.width
            val sy = trial.height/b.height
            val aspect = min(sx,sy)/max(sx,sy)
            val score = matches.toDouble()/total.coerceAtLeast(1) * trial.height/bounds.height * (1+aspect)
            if (score > bestScore) { bestScore = score; best = ink }
        }
        val artwork = islands.filterNot { (box,indices) ->
            // Strokes from a different rasterizer can shift a pixel or two. Do not
            // give that allowance to a compact solid dot in the gap beside a letter.
            val compact = max(box.width,box.height) <= max(4,r.height/3) &&
                indices.size * 3L >= box.width.toLong()*box.height*2
            val slack = if (compact) 0 else (r.height/16).coerceIn(1,2)
            val overlap = indices.count { i ->
                val x = i%r.width
                val y = i/r.width
                (max(0,y-slack)..min(r.height-1,y+slack)).any { row ->
                    (max(0,x-slack)..min(r.width-1,x+slack)).any { col -> (best[row*r.width+col].toInt() and 255) > 20 }
                }
            }
            if (compact) overlap * 2L >= indices.size else overlap * 4L >= indices.size
        }
        if (artwork.isEmpty()) return unchanged
        // Preserve the established AA/endpoint vote, but count only glyph components.
        val glyphs = p.without(artwork.map { it.second },style.paper)
        val ink = (sample(glyphs,bullet=word.word.isBullet).pigment
            ?: sample(glyphs,style.paper,word.word.isBullet).pigment)?.ink ?: style.ink
        return WordForeground(ink,artwork.map { (box,indices) ->
            WordMark(Rectangle(box).apply { translate(r.x,r.y) },p,style.paper,indices)
        })
    }

    /** Consume each eight-connected component, retaining its extent and pixels. */
    private inline fun components(mask: ByteArray, width: Int, queue: IntArray, visit: (Rectangle,Int) -> Unit) {
        val height = mask.size/width
        for (start in mask.indices) {
            if (mask[start].toInt() == 0) continue
            var head = 0
            var tail = 1
            mask[start] = 0
            queue[0] = start
            val box = Rectangle(start%width,start/width,1,1)
            while (head < tail) {
                val i = queue[head++]
                val x = i%width
                val y = i/width
                box.add(x,y)
                box.add(x+1,y+1)
                for (ny in max(0,y-1)..min(height-1,y+1)) for (nx in max(0,x-1)..min(width-1,x+1)) {
                    val j = ny*width+nx
                    if (mask[j].toInt() == 0) continue
                    mask[j] = 0
                    queue[tail++] = j
                }
            }
            visit(box,tail)
        }
    }

    // A filled rectangle behind glyphs (selection, gradient, or art) is not
    // another ink endpoint, even if its colour happens to lie on the AA segment.
    private fun containsNonTextField(p: WordPixels, paper: Int): Boolean {
        val r = p.box
        val height = max(5, (r.height * 0.48).toInt())
        val width = max(8, (r.height * 0.85).toInt())
        if (r.width < width || r.height < height) return false
        val columns = IntArray(r.width)
        var checkerTiles = 0
        for (y in r.y until r.y + r.height) {
            var span = 0
            var aboveLeft = false
            var left = false
            for (i in columns.indices) {
                val above = columns[i] > 0
                val mark = distance(p[r.x + i, y], paper) > 36
                // A flat margin around a halftone tile is not evidence that the
                // tile contains text. A glyph can have isolated diagonals, not a field of them.
                if (i > 0 && y > r.y && aboveLeft == mark && left == above && above != mark) {
                    if (++checkerTiles > max(4, r.width * r.height / 12)) return true
                }
                aboveLeft = above
                left = mark
                columns[i] = if (mark) columns[i] + 1 else 0
                span = if (columns[i] >= height) span + 1 else 0
                if (span >= width) return true
            }
        }
        return false
    }

    private fun corroboratingRim(p: WordPixels, paper: Int): Boolean {
        val r = p.box
        fun clean(length: Int, at: (Int) -> Int) =
            (0 until length).count { distance(at(it), paper) <= 36 } >= length * 0.90
        var sides = 0
        if (r.y > p.ring.y && clean(r.width) { p[r.x + it, r.y - 1] }) sides++
        if (r.maxY < p.ring.maxY && clean(r.width) { p[r.x + it, r.y + r.height] }) sides++
        if (r.x > p.ring.x && clean(r.height) { p[r.x - 1, r.y + it] }) sides++
        if (r.maxX < p.ring.maxX && clean(r.height) { p[r.x + r.width, r.y + it] }) sides++
        return sides >= 2
    }

    /** Type normally ends at the OCR box. A connected stroke entering AND leaving it
     * belongs to the surrounding image as well: even a perfect two-colour vote is unsafe. */
    private fun crossesWord(p: WordPixels, paper: Int, threshold: Int, queue: IntArray): Boolean {
        val r = p.box
        fun ink(x: Int, y: Int) = distance(p[x, y], paper) > threshold
        fun sides(x: Int, y: Int): Int {
            var mask = 0
            if (x == r.x && p.ring.x < x && ink(x-1, y)) mask = mask or 1
            if (x == r.x+r.width-1 && p.ring.maxX > x+1 && ink(x+1, y)) mask = mask or 2
            if (y == r.y && p.ring.y < y && ink(x, y-1)) mask = mask or 4
            if (y == r.y+r.height-1 && p.ring.maxY > y+1 && ink(x, y+1)) mask = mask or 8
            return mask
        }
        // Most words have an empty rim; only trace components when two edges have continuations.
        var touched = 0
        fun check(x: Int, y: Int) { if (ink(x, y)) touched = touched or sides(x, y) }
        for (x in r.x until r.x+r.width) { check(x, r.y); check(x, r.y+r.height-1) }
        for (y in r.y until r.y+r.height) { check(r.x, y); check(r.x+r.width-1, y) }
        if (Integer.bitCount(touched) < 2) return false
        val visited = BooleanArray(queue.size)
        for (start in visited.indices) {
            val x0 = r.x + start % r.width; val y0 = r.y + start / r.width
            if (visited[start] || sides(x0, y0) == 0 || !ink(x0, y0)) continue
            var edges = 0
            var extended = 0
            var head = 0; var tail = 1
            queue[0] = start; visited[start] = true
            while (head < tail) {
                val i = queue[head++]
                val x = r.x + i % r.width; val y = r.y + i / r.width
                val contact = sides(x, y)
                edges = edges or contact
                // Two samples at one clipped corner are not a crossing. Opposite
                // sides, or an adjacent contact away from that corner, still are.
                if (contact != 0) {
                    if (contact and 3 != 0 && y > r.y + 1) extended = extended or 4
                    if (contact and 3 != 0 && y < r.y + r.height - 2) extended = extended or 8
                    if (contact and 12 != 0 && x > r.x + 1) extended = extended or 1
                    if (contact and 12 != 0 && x < r.x + r.width - 2) extended = extended or 2
                    if (edges and 3 == 3 || edges and 12 == 12 || edges and extended != 0) return true
                }
                for (ny in max(r.y, y-1)..min(r.y+r.height-1, y+1))
                    for (nx in max(r.x, x-1)..min(r.x+r.width-1, x+1)) {
                        val j = (ny-r.y)*r.width + nx-r.x
                        if (!visited[j] && ink(nx, ny)) { visited[j] = true; queue[tail++] = j }
                    }
            }
        }
        return false
    }
    private inline fun visitGroups(sorted: IntArray, size: Int, visit: (Int, Int) -> Unit) {
        var i = 0
        while (i < size) {
            val start = i++
            while (i < size && sorted[i] == sorted[start]) i++
            visit(sorted[start], i - start)
        }
    }
    private fun mean(a: Int, b: Int, c: Int): Int {
        fun channel(s: Int) = ((a ushr s and 255) + (b ushr s and 255) + (c ushr s and 255)) / 3
        return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }
}

private fun onColorSegment(pixel: Int, bg: Int, ink: Int, tolerance: Int = 90): Boolean {
    fun channel(p: Int, s: Int) = (p ushr s and 255) - (bg ushr s and 255)
    val dr = channel(ink, 16); val dg = channel(ink, 8); val db = channel(ink, 0)
    val r = channel(pixel, 16); val g = channel(pixel, 8); val b = channel(pixel, 0)
    val f = ((r*dr + g*dg + b*db).toDouble() / max(1, dr*dr + dg*dg + db*db)).coerceIn(0.0, 1.0)
    return abs(r-f*dr) + abs(g-f*dg) + abs(b-f*db) < tolerance
}

/** A majority of non-ink pixels across actual line slots, not the paragraph rectangle.
 * The candidate is only a hypothesis: each line independently verifies it before any fill. */
internal class PaperVote {
    private var color = 0
    private var balance = 0
    val candidate: Int? get() = if (balance > 0) color else null
    fun add(pixel: Int) {
        if (balance == 0) color = pixel
        // Nearby observed shades are one paper hypothesis. Do not average or
        // walk the candidate across a gradient; every line must still support it.
        balance += if (distance(color, pixel) <= 12) 1 else -1
    }
}

internal class SampledWord(val word: SourceWord, val pixels: WordPixels, var evidence: Evidence) {
    val safeMask = evidence.pigment != null
}

/** Owner index zero denotes a gap (including space above/below shorter words).
 * Gaps participate in the paper vote but never in the fallback source-ink mask. */
internal class PaperLine(image: BufferedImage, val slot: Rectangle, val words: List<SampledWord>) {
    private val source = image.getRGB(slot.x, slot.y, slot.width, slot.height, null, 0, slot.width)
    private val owner = IntArray(source.size)
    init {
        for ((i, word) in words.withIndex()) {
            val r = word.word.box
            for (y in r.y until r.y + r.height) {
                val start = (y - slot.y) * slot.width + r.x - slot.x
                owner.fill(i + 1, start, start + r.width)
            }
        }
    }

    fun vote(vote: PaperVote) {
        for (i in source.indices) {
            val pigment = if (owner[i] == 0) null else words[owner[i]-1].evidence.pigment
            if (pigment == null) vote.add(source[i])
            else if (distance(source[i], pigment.paper) <= 16) vote.add(pigment.paper)
        }
    }

    fun paperPixels(paper: Int) = source.count { distance(it, paper) <= 16 }

    /** A single alternate surface extending behind neighbouring OCR words is
     * indistinguishable from a selection. Two separate chips have paper between them. */
    fun hasContinuousHighlight(paper: Int): Boolean = words.zipWithNext().any { (a, b) ->
        val alt = a.evidence.pigment!!.paper
        val left = a.word.box
        val right = b.word.box
        val top = max(left.y, right.y)
        val bottom = min(left.y + left.height, right.y + right.height)
        distance(alt, paper) > 16 && distance(alt, b.evidence.pigment!!.paper) <= 12 && top < bottom &&
            (left.x + left.width until right.x).all { x ->
                distance(source[((top + bottom) / 2 - slot.y) * slot.width + x - slot.x], alt) <= 16
            }
    }

    data class Background(val matching: Int, val samples: Int, val protectedGap: IntArray)

    fun flatSupport(paper: Int): Background? {
        val chips = words.filter { distance(it.evidence.pigment!!.paper, paper) > 12 }
        if (chips.size == words.size || chips.any { !it.evidence.pigment!!.anchored }) return null
        var background = 0
        var matching = 0
        val protectedGap = mutableListOf<Int>()
        for (i in source.indices) {
            val p = source[i]
            val word = if (owner[i] == 0) null else words[owner[i]-1]
            if (word != null && !word.safeMask) {
                // This word borrowed the block's paper. Do not discard its disagreeing
                // pixels as inferred "ink" and then count 100% agreement with that paper.
                background++
                if (distance(p, paper) <= 16) matching++
                continue
            }
            val local = word?.evidence?.pigment
            if (local != null && distance(p, local.paper) > 20) continue // verified ink
            background++
            if (distance(local?.paper ?: p, paper) <= 12) { matching++; continue }
            if (local != null) continue // inside a verified chip word, not the surrounding gap
            // An observed, flat alternate paper is allowed immediately around its own
            // chip, not anywhere else in the row (e.g. a black stroke between words).
            val x = slot.x + i % slot.width
            val y = slot.y + i / slot.width
            if (chips.none {
                val r = it.word.box
                val pad = r.height
                x >= r.x - pad && x < r.maxX + pad && y >= r.y - pad / 2 && y < r.maxY + pad / 2 &&
                    // Antialiased corners blend only the two observed papers.
                    onColorSegment(p, paper, it.evidence.pigment!!.paper, tolerance = 12)
            }) {
                // Padding in a line slot can catch a bullet, a neighbouring
                // descender, or a balloon border. Never paint those pixels.
                if (protectedGap.size >= source.size / 10) return null
                protectedGap += i
            }
        }
        return if (matching > 0) Background(matching, background, protectedGap.toIntArray()) else null
    }

    fun eraseInk(sprite: BufferedImage, box: Rectangle) {
        for (i in source.indices) {
            if (owner[i] == 0) continue
            val paper = words[owner[i]-1].evidence.pigment!!.paper
            if (distance(source[i], paper) > 16)
                sprite.setRGB(slot.x - box.x + i % slot.width, slot.y - box.y + i / slot.width, paper)
        }
    }

    /** A narrow border can be masked; reflow across a broad patch of unverified art
     * would cut pieces out of the target glyphs. In that case fail the entire block. */
    fun verifiedGapMask(): IntArray? {
        if (words.any { !it.safeMask }) return null
        val papers = words.map { it.evidence.pigment!!.paper }.distinct()
        val gaps = IntArray(source.size / 10)
        var count = 0
        for (i in source.indices) if (owner[i] == 0 && papers.none { distance(source[i], it) <= 36 }) {
            if (count == gaps.size) return null
            gaps[count++] = i
        }
        return gaps.copyOf(count)
    }

    fun protectArt(sprite: BufferedImage, box: Rectangle, gaps: IntArray) {
        for (i in gaps) sprite.setRGB(slot.x - box.x + i % slot.width, slot.y - box.y + i / slot.width, 0)
    }
}
