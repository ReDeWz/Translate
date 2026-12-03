package com.curtaintranslator.desktop.capture

import java.awt.Rectangle
import java.awt.image.BufferedImage

/** Fast, stride-independent 64-bit content address of the RGB pixels in a box (alpha ignored).
 * Non-cryptographic: four FNV-1a lanes over the int pixels for throughput, seeded with the box
 * size and finished with a 64-bit avalanche. Size, language and scale are also separate key fields. */
internal class PixelHasher {
    private var row = IntArray(0)

    fun hash(image: BufferedImage, box: Rectangle): Long {
        val packed = IncrementalOcr.packed(image)
        val width = box.width
        val seed = (width.toLong() shl 32) or (box.height.toLong() and 0xffffffffL)
        var a = seed xor OFFSET
        var b = seed xor LANE_B
        var c = seed xor LANE_C
        var d = seed xor LANE_D
        for (y in box.y until box.y + box.height) {
            val pixels: IntArray
            var i: Int
            if (packed == null) {
                if (row.size < width) row = IntArray(width)
                image.getRGB(box.x, y, width, 1, row, 0, width)
                pixels = row
                i = 0
            } else {
                pixels = packed
                i = y * image.width + box.x
            }
            val end = i + width
            while (i + 3 < end) {
                a = (a xor (pixels[i] and RGB).toLong()) * PRIME
                b = (b xor (pixels[i + 1] and RGB).toLong()) * PRIME
                c = (c xor (pixels[i + 2] and RGB).toLong()) * PRIME
                d = (d xor (pixels[i + 3] and RGB).toLong()) * PRIME
                i += 4
            }
            while (i < end) {
                a = (a xor (pixels[i] and RGB).toLong()) * PRIME
                i++
            }
        }
        return mix(mix(mix(mix(a) xor b) xor c) xor d)
    }

    private companion object {
        const val RGB = 0xffffff
        const val PRIME = 0x100000001b3L
        const val OFFSET = -0x340d631b7bdddcdbL // 0xcbf29ce484222325
        const val LANE_B = -0x61c8864680b583ebL // 0x9e3779b97f4a7c15
        const val LANE_C = -0x3d4d51c2d82b14b1L // 0xc2b2ae3d27d4eb4f
        const val LANE_D = 0x165667b19e3779f9L

        /** MurmurHash3 fmix64. */
        fun mix(value: Long): Long {
            var h = value
            h = (h xor (h ushr 33)) * -0xae502812aa7333L // 0xff51afd7ed558ccd
            h = (h xor (h ushr 33)) * -0x3b314601e57a13adL // 0xc4ceb9fe1a85ec53
            return h xor (h ushr 33)
        }
    }
}

/** Worker-confined by IncrementalOcr's mutex. No screen pixels or absolute coordinates in entries. */
internal class LineOcrCache(private val maxEntries: Int = 4000, private val maxBytes: Long = 64L*1024*1024) {
    private data class Key(val digest: Long,val width: Int,val height: Int,val lang: String,val sx: Float,val sy: Float)
    private data class Entry(val relative: List<OcrWord>,val bytes: Long)
    private val entries = LinkedHashMap<Key,Entry>(16,.75f,true)
    private val pixels = PixelHasher()
    private var bytes = 0L

    fun clear() { entries.clear(); bytes=0 }

    private fun key(f: CapturedFrame,lang: String,box: Rectangle) =
        Key(pixels.hash(f.image,box),box.width,box.height,lang,f.captureToLogicalX,f.captureToLogicalY)

    fun put(frame: CapturedFrame,lang: String,line: List<OcrWord>): Rectangle? {
        val box = crop(frame,line) ?: return null
        val size = weight(box.width,box.height,line)
        if (size>maxBytes || maxEntries<=0) return box
        val entry = Entry(line.map { it.move(frame,-box.x,-box.y) },size)
        bytes += size-(entries.put(key(frame,lang,box),entry)?.bytes ?: 0L)
        val it = entries.entries.iterator()
        while (entries.size>maxEntries || bytes>maxBytes) {
            bytes -= it.next().value.bytes
            it.remove()
        }
        return box
    }

    fun get(frame: CapturedFrame,lang: String,box: Rectangle): List<OcrWord>? {
        if (!Rectangle(frame.image.width,frame.image.height).contains(box)) return null
        return entries[key(frame,lang,box)]?.relative?.map { it.move(frame,box.x,box.y) }
    }

    companion object {
        internal fun crop(frame: CapturedFrame,line: List<OcrWord>): Rectangle? {
            val ink = line.map { it.bounds.physical(frame) }.reduceOrNull(Rectangle::union) ?: return null
            ink.grow(2,2)
            return ink.intersection(Rectangle(frame.image.width,frame.image.height)).takeUnless { it.isEmpty }
        }
        // Charge even the unretained raster footprint; budget also covers text, words and map nodes.
        fun weight(width: Int,height: Int,line: List<OcrWord>) =
            512L + 4L*width*height + line.sumOf { 128L+it.text.length*2L }
    }
}
