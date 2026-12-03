package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.test.*

class LineOcrCacheTest {
    private val frame = ocrFixtureFrame(BufferedImage(80,120,BufferedImage.TYPE_INT_RGB),.8f,.75f)
    private fun line(x: Int) = listOf(OcrWord(BoundingBox(x*.8f,15f,(x+8)*.8f,24f),"test"))
    @Test fun exactExpandedPixelsRelativeWordsLanguageAndBothScales() {
        val cache = LineOcrCache()
        val area = cache.put(frame,"en",line(10))!!
        assertEquals(Rectangle(8,18,12,16),area)
        val back = Rectangle(area).apply { translate(5,12) }
        val hit = cache.get(frame,"en",back)!!.single()
        assertEquals(Rectangle(15,32,8,12),hit.bounds.physical(frame))
        assertNull(cache.get(frame,"es",back))
        assertNull(cache.get(frame.copy(captureToLogicalX=1f),"en",back))
        assertNull(cache.get(frame.copy(captureToLogicalY=1f),"en",back))
        frame.image.setRGB(back.x,back.y,0xffffff)
        assertNull(cache.get(frame,"en",back),"Even the outermost margin pixel belongs to the key")
    }

    @Test fun leastRecentlyUsedEvictionByCountAndByteBudget() {
        for (cache in listOf(LineOcrCache(maxEntries=2),LineOcrCache(maxBytes=2*LineOcrCache.weight(12,16,line(10))))) {
            fun put(x: Int): Rectangle {
                frame.image.setRGB(x,22,x)
                return cache.put(frame,"en",line(x))!!
            }
            val a=put(10); val b=put(30)
            assertNotNull(cache.get(frame,"en",a))
            val c=put(50)
            assertNull(cache.get(frame,"en",b))
            assertNotNull(cache.get(frame,"en",a)); assertNotNull(cache.get(frame,"en",c))
        }
    }
}
