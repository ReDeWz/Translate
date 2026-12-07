package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.model.BoundingBox
import kotlinx.coroutines.test.runTest
import java.awt.GraphicsEnvironment
import java.awt.image.BufferedImage
import kotlin.test.*
import org.junit.Assume.assumeFalse

class IncrementalOcrTest {
    @Test fun fullPassReasonCodesAndConflatedFrameAge() = runTest {
        val reasons = mutableListOf<BandFallback>()
        val inc = IncrementalOcr({ reasons += it.fallbackReason }) { _,_ ->
            OcrScanResult(listOf(block(40f,"line")),1)
        }
        val a = ocrFixtureFrame(screen())
        val b = a.copy(image=screen().apply { setRGB(17,89,0xffffff) })
        inc.scan(a,"en")
        inc.scan(a,"en",force=true)
        inc.scan(a,"es")
        val other = a.copy(monitor=a.monitor.copy(id="other"))
        inc.scan(other,"es")
        inc.scan(other.copy(captureToLogicalY=.8f),"es")
        inc.scan(other.copy(captureToLogicalY=.8f,image=BufferedImage(200,580,BufferedImage.TYPE_INT_RGB)),"es")
        inc.scan(a,"en",force=true)
        kotlinx.coroutines.withContext(OcrObservation(100,Probe(b,1),null)) { inc.scan(b,"en") }
        assertEquals(listOf(BandFallback.FIRST,BandFallback.FORCED,BandFallback.LANGUAGE,BandFallback.MONITOR,
            BandFallback.SCALE,BandFallback.SIZE,BandFallback.FORCED,BandFallback.STALE),reasons)
    }

    private fun screen() = BufferedImage(200,600,BufferedImage.TYPE_INT_RGB)
    @Test fun pixelEqualityIncludesEdgesAndRejectsSubraster() {
        val a = screen(); val b = screen()
        assertTrue(IncrementalOcr.samePixels(a,b))
        b.setRGB(199,300,0xffffff); b.setRGB(0,303,0xffffff)
        assertFalse(IncrementalOcr.samePixels(a,b))
        b.setRGB(0,1,0xffffff)
        assertFalse(IncrementalOcr.samePixels(a,b))
        assertFalse(IncrementalOcr.samePixels(a.getSubimage(0,10,200,300),b.getSubimage(0,10,200,300)))
    }

    @Test fun packedAndFallbackBmpPathsHaveIdenticalPixelsIncludingRowPadding() {
        val parent = BufferedImage(13,20,BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 20) for (x in 0 until 13) parent.setRGB(x,y,(x*31337+y*9199) and 0xffffff)
        val sub = parent.getSubimage(2,3,9,11)
        val flat = BufferedImage(9,11,BufferedImage.TYPE_INT_RGB)
        for (y in 0 until 11) for (x in 0 until 9) flat.setRGB(x,y,sub.getRGB(x,y))
        fun bytes(image: BufferedImage) = java.io.ByteArrayOutputStream().also { DesktopScreenCapture.writeFastBmp(image,it) }.toByteArray()
        assertContentEquals(bytes(sub),bytes(flat))
        val decoded = javax.imageio.ImageIO.read(bytes(flat).inputStream())
        for (y in 0 until 11) for (x in 0 until 9) assertEquals(sub.getRGB(x,y),decoded.getRGB(x,y))
    }

    private fun block(y: Float, text: String): OcrTextBlock {
        val r = BoundingBox(10f,y,45f,y+10)
        return OcrTextBlock(r,text,1,10f,listOf(listOf(OcrWord(r,text))))
    }
    @Test fun exactReuseForcesFullScanForSinglePixelEditDeletionLanguageAndManualRefresh() = runTest {
        assumeFalse("needs a desktop session", GraphicsEnvironment.isHeadless())
        val base = CapturedFrame(screen(),MonitorEnumerator.listMonitors().first(),0.8f,0.8f)
        val edited = base.copy(image = screen().apply { setRGB(20,300,0xffffff) })
        val stable = block(30f,"title")
        val at = block(240f,"new")
        var calls = 0
        val inc = IncrementalOcr { f, _ ->
            calls++
            val found = if (f.image.getRGB(20,300) and 0xffffff != 0) listOf(stable,at) else listOf(stable)
            OcrScanResult(found,7)
        }
        assertEquals("full",inc.scan(base,"es").mode)
        assertEquals("identical",inc.scan(base.copy(image = screen()),"es").mode)
        assertEquals(1,calls)
        val changed = inc.scan(edited,"es")
        assertEquals("full",changed.mode)
        assertEquals(listOf(stable,at),changed.blocks)
        assertEquals("full",inc.scan(base,"es").mode)
        assertEquals("full",inc.scan(base,"fr").mode)
        assertEquals("full",inc.scan(base,"fr",force=true).mode)
        assertEquals("full",inc.scan(base.copy(captureToLogicalY=1f),"fr").mode)
        assertEquals("full",inc.scan(base.copy(monitor=base.monitor.copy(id="other")),"fr").mode)
    }
}
