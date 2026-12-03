package com.curtaintranslator.desktop.capture

import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat

/** Strong, stride-independent content address. Size, language and scale are separate key fields.
 * Stream in chunks rather than allocating another full-screen buffer for each verification. */
internal class PixelHasher {
    private val digest = MessageDigest.getInstance("SHA-256")
    private val bytes = ByteArray(16*1024)
    private val chunk = ByteBuffer.wrap(bytes).asIntBuffer()
    private var row = IntArray(0)

    fun hash(image: BufferedImage, box: Rectangle): String {
        val packed = IncrementalOcr.packed(image)
        if (row.size<box.width) row=IntArray(box.width)
        digest.reset()
        chunk.clear()
        for (y in box.y until box.y+box.height) {
            if (packed==null) image.getRGB(box.x,y,box.width,1,row,0,box.width) else {
                val start=y*image.width+box.x
                for (i in 0 until box.width) row[i]=packed[start+i] or 0xff000000.toInt()
            }
            var x=0
            while (x<box.width) {
                val n=minOf(box.width-x,chunk.remaining())
                chunk.put(row,x,n)
                x+=n
                if (!chunk.hasRemaining()) {
                    digest.update(bytes)
                    chunk.clear()
                }
            }
        }
        digest.update(bytes,0,chunk.position()*4)
        return HexFormat.of().formatHex(digest.digest())
    }
}

/** Worker-confined by IncrementalOcr's mutex. No screen pixels or absolute coordinates in entries. */
internal class LineOcrCache(private val maxEntries: Int = 4000, private val maxBytes: Long = 64L*1024*1024) {
    private data class Key(val digest: String,val width: Int,val height: Int,val lang: String,val sx: Float,val sy: Float)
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
