package com.curtaintranslator.desktop.overlay

import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.util.concurrent.atomic.AtomicLong

/** Session-local LRU. Identical words at a new Y can reuse layout ONLY if the underlying artwork,
 * paper (including the one-pixel sampling ring) and relative word geometry also stayed identical. */
internal class PatchReuse(private val pixelBudget: Int = 2_000_000) {
    data class Key(val translation: String, val shapeAndPixels: Long)
    private val entries = LinkedHashMap<Key, ReadingPatch>(32, 0.75f, true)
    private var pixels = 0
    val hits = AtomicLong()

    fun key(image: BufferedImage, box: Rectangle, layoutHash: Long, translation: String): Key? {
        if (box.width.toLong() * box.height > pixelBudget / 4) return null
        val ring = Rectangle(box).apply { grow(1, 1) }.intersection(Rectangle(0, 0, image.width, image.height))
        var hash = 31 * (31 * layoutHash + box.x - ring.x) + box.y - ring.y
        hash = 31 * (31 * hash + ring.width) + ring.height
        val row = IntArray(ring.width)
        for (y in ring.y until ring.y + ring.height) {
            image.getRGB(ring.x, y, ring.width, 1, row, 0, ring.width)
            for (p in row) hash = (hash xor p.toLong()) * 1099511628211L
        }
        return Key(translation, hash)
    }

    @Synchronized fun get(key: Key, box: Rectangle): ReadingPatch? =
        entries[key]?.also { hits.incrementAndGet() }?.copy(box = box)

    @Synchronized fun put(key: Key, patch: ReadingPatch) {
        entries.put(key, patch)?.let { pixels -= it.pixels.width * it.pixels.height }
        pixels += patch.pixels.width * patch.pixels.height
        val iter = entries.values.iterator()
        while ((pixels > pixelBudget || entries.size > 180) && iter.hasNext()) {
            val old = iter.next()
            pixels -= old.pixels.width * old.pixels.height
            iter.remove()
        }
    }
}

