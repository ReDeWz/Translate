package com.curtaintranslator.desktop.overlay

import java.awt.Color
import java.awt.Font
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.*

/**
 * Font includes family, style and em size. Layout positions are word-specific; glyph ink is not.
 *
 * Threading: the page font vote, patch preparation and the warm-up call this object from different
 * threads at once. `masks` is access-ordered, so even a lookup reorders it: every access holds `lock`,
 * and only for the map operation. Glyphs are rendered outside the lock, each thread on its own drawing
 * surface (`scratch`), so a cached lookup never waits for a cold render. Two threads may render the same
 * glyph at once; the first insert wins and the duplicate is dropped. `candidates` and `frc` are immutable.
 */
internal object GlyphMaskCache {
    private data class Key(val font: Font, val code: Int)
    internal class Mask(val box: Rectangle, val bytes: ByteArray)
    private val lock = Any()
    private val masks = object : LinkedHashMap<Key, Mask>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Mask>?) =
            size > TypographyTuning.MASK_CACHE_CAPACITY
    }
    // Cold misses copy only coverage bytes. A thread's candidates share one grayscale drawing surface.
    private val scratch = ThreadLocal.withInitial {
        BufferedImage(TypographyTuning.SCRATCH_PX, TypographyTuning.SCRATCH_PX, BufferedImage.TYPE_BYTE_GRAY)
    }
    private val rendered = AtomicLong()
    private val warmed = AtomicLong()
    /** Glyph masks rendered because a lookup missed, by the vote or patch matching. */
    val rasterAllocations get() = rendered.get()
    /** Glyph masks rendered ahead of use by [warm]. */
    val warmedMasks get() = warmed.get()
    /** Test seam: called on the rendering thread with each glyph about to be rendered, outside the lock. */
    @Volatile internal var renderProbe: ((Font, Int) -> Unit)? = null

    private val frc = FontRenderContext(null, true, true)
    fun isUiFamily(name: String) = name == "Segoe UI" || name.startsWith("Segoe UI Variable")
    private val candidates = listOf("Segoe UI", "Segoe UI Variable", "Segoe UI Variable Text", "Arial", "Georgia", "Arial Narrow", "Impact", "Times New Roman", "Comic Sans MS", "Consolas")
        .flatMap { family -> (0..3).map { style -> Font(family, style, TypographyTuning.MASK_EM_PX) } }
        .filterNot { it.family == Font.DIALOG }
        .distinctBy { it.family to it.style }
        .ifEmpty { (0..3).map { style -> Font(Font.DIALOG, style, TypographyTuning.MASK_EM_PX) } }
    internal val faces: List<Font> get() = candidates

    internal fun contains(font: Font, code: Int) = synchronized(lock) { Key(font, code) in masks }

    internal fun mask(font: Font, code: Int): Mask = mask(font, code, rendered)

    private fun mask(font: Font, code: Int, counter: AtomicLong): Mask {
        val key = Key(font, code)
        synchronized(lock) { masks[key] }?.let { return it }
        renderProbe?.invoke(font, code)
        val fresh = render(font, code)
        if (fresh.bytes.isNotEmpty()) counter.incrementAndGet()
        return synchronized(lock) { masks.putIfAbsent(key, fresh) ?: fresh }
    }

    /**
     * Renders the masks of [glyphs] for every candidate face, one character across all faces before the
     * next, so the most common characters are ready first. Cached masks are skipped. Returns the number
     * of masks this call rendered. Runs on the caller's thread; the cache stays usable meanwhile.
     */
    internal fun warm(glyphs: String): Int {
        val count = AtomicLong()
        try {
            for (ch in glyphs) for (font in candidates) {
                val code = font.layoutGlyphVector(frc, charArrayOf(ch), 0, 1, Font.LAYOUT_LEFT_TO_RIGHT).getGlyphCode(0)
                mask(font, code, count)
            }
        } finally { warmed.addAndGet(count.get()) }
        return count.toInt()
    }

    /** Renders one glyph on the calling thread's own surface; never touches the cache. */
    internal fun render(font: Font, code: Int): Mask {
        val shape = font.createGlyphVector(frc, intArrayOf(code)).getGlyphOutline(0)
        val b = shape.bounds
        if (b.isEmpty) return Mask(b, ByteArray(0))
        var surface = scratch.get()
        if (b.width > surface.width || b.height > surface.height) {
            surface = BufferedImage(max(b.width, surface.width), max(b.height, surface.height), BufferedImage.TYPE_BYTE_GRAY)
            scratch.set(surface)
        }
        val g = surface.createGraphics()
        try {
            g.color = Color.BLACK
            g.fillRect(0, 0, b.width, b.height)
            g.color = Color.WHITE
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.translate(-b.x, -b.y)
            g.fill(shape)
        } finally { g.dispose() }
        val bytes = ByteArray(b.width*b.height)
        val data = (surface.raster.dataBuffer as DataBufferByte).data
        for (y in 0 until b.height) data.copyInto(bytes, y*b.width, y*surface.width, y*surface.width+b.width)
        return Mask(b, bytes)
    }

    val defaultFamily get() = candidates.first().family

    fun match(pixels: WordPixels, word: SourceWord, style: Pigment, family: String? = null,
              secondaryInks: List<Int> = emptyList()): Font {
        val r = word.box
        val rw = min(160, r.width); val rh = min(64, r.height)
        val contrast = distance(style.ink, style.paper).coerceAtLeast(1)
        val endpoints = secondaryInks.map { it to distance(it, style.paper).coerceAtLeast(1) }
        val delta = IntArray(rw * rh) { k ->
            val pixel = pixels[r.x + (k % rw)*r.width/rw, r.y + (k / rw)*r.height/rh]
            val d = distance(style.paper, pixel)
            // A fully covered blue stem must weigh as much as a white stem.
            // Choose the closest AA segment before estimating coverage.
            if (endpoints.isEmpty() || d == 0) d else {
                var span = contrast
                var error = segmentError(pixel, style.paper, style.ink, d, contrast)
                for ((ink, length) in endpoints) {
                    val residual = segmentError(pixel, style.paper, ink, d, length)
                    if (residual < error) { error = residual; span = length }
                }
                min(contrast, d * contrast / span)
            }
        }
        var x0 = rw; var y0 = rh; var x1 = -1; var y1 = -1
        for (k in delta.indices) if (delta[k] > contrast * 0.25) {
            val x = k % rw; val y = k / rw
            x0 = min(x0,x); y0 = min(y0,y); x1 = max(x1,x); y1 = max(y1,y)
        }
        val faces = if (family == null) candidates else candidates.filter { it.family == family }.ifEmpty { candidates }
        var best = faces.first()
        if (x1 < x0 || y1 < y0) return best
        val iw = x1-x0+1; val ih = y1-y0+1
        val w = min(iw,80); val h = min(ih,32)
        val actual = IntArray(w*h) { k ->
            val x = x0 + ((2*(k%w)+1)*iw)/(2*w)
            val y = y0 + ((2*(k/w)+1)*ih)/(2*h)
            min(255, 255 * delta[y*rw + x] / contrast)
        }
        val candidate = IntArray(actual.size)
        val chars = word.text.toCharArray()
        val aspect = iw.toDouble() * r.width/rw / (ih.toDouble()*r.height/rh)
        var bestCost = Double.MAX_VALUE
        var uiCost = Double.MAX_VALUE
        var uiFace: Font? = null
        for (font in faces) {
            val glyphs = font.layoutGlyphVector(frc, chars, 0, chars.size, Font.LAYOUT_LEFT_TO_RIGHT)
            val b = glyphs.visualBounds
            if (b.isEmpty) continue
            candidate.fill(0)
            for (i in 0 until glyphs.numGlyphs) {
                val pos = glyphs.getGlyphPosition(i)
                blit(candidate, w, h, b, pos.x, pos.y, mask(font, glyphs.getGlyphCode(i)))
            }
            var error = 0; var mass = 0
            for (i in actual.indices) {
                val diff = candidate[i] - actual[i]
                error += abs(diff); mass += diff
            }
            val small = ih < 16 || chars.size < 4
            val prior = (if (isUiFamily(font.family) || font.family == "Arial") 0.0 else if (small) 0.065 else 0.022) +
                (if (!font.isItalic) 0.0 else if (small) 0.065 else 0.025)
            val cost = (error + 0.55*abs(mass)) / (255.0*actual.size) + prior + 0.12*abs(ln(b.width/b.height/aspect))
            if (cost < bestCost) { bestCost = cost; best = font }
            if (isUiFamily(font.family) && cost < uiCost) { uiCost = cost; uiFace = font }
        }
        return uiFace?.takeIf { uiCost <= bestCost + 0.012 } ?: best
    }

    private fun segmentError(pixel: Int, paper: Int, ink: Int, delta: Int, span: Int): Int {
        fun channel(s: Int): Int {
            val base = paper ushr s and 255
            val blend = base + ((ink ushr s and 255) - base) * min(delta, span) / span
            return abs((pixel ushr s and 255) - blend)
        }
        return channel(16) + channel(8) + channel(0)
    }

    /** Composite a positioned glyph into the one reusable comparison buffer for this word. */
    private fun blit(dst: IntArray, w: Int, h: Int, b: Rectangle2D, gx: Double, gy: Double, mask: Mask) {
        val m = mask.box
        val left = gx + m.x - b.x; val top = gy + m.y - b.y
        val dx = b.width / w; val dy = b.height / h
        for (y in max(0, floor(top/dy).toInt()) until min(h, ceil((top+m.height)/dy).toInt())) {
            val sy = floor((y+0.5)*dy-top).toInt()
            if (sy !in 0 until m.height) continue
            for (x in max(0, floor(left/dx).toInt()) until min(w, ceil((left+m.width)/dx).toInt())) {
                val sx = floor((x+0.5)*dx-left).toInt()
                if (sx in 0 until m.width) {
                    val p = mask.bytes[sy*m.width + sx].toInt() and 255
                    dst[y*w+x] = max(dst[y*w+x], p)
                }
            }
        }
    }
}
