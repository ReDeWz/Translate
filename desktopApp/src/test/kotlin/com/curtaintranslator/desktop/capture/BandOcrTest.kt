package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.test.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

class BandOcrTest {
    private val w = 120
    private val h = 500
    private val base = ocrFixtureFrame(image(0))
    // Unique high-contrast landmarks in each lane. A positive offset moves ink down.
    private fun image(a: Int, b: Int = a, c: Int = b) = BufferedImage(w,h,BufferedImage.TYPE_INT_RGB).apply {
        val offsets = intArrayOf(a,b,c)
        for (y in 0 until height) for (x in 0 until width) {
            val row = y - offsets[3*x/width] + 1000
            setRGB(x,y,(row*913781 xor row*row*313 xor x*777))
        }
    }
    private fun word(y: Int, x: Int = 6, text: String = "row") =
        OcrWord(BoundingBox(x.toFloat(),y.toFloat(),x+8f,y+14f),text)
    private fun result(vararg rows: OcrWord) =
        OcrScanResult(OcrLayoutGrouper.groupLines(rows.map { OcrRawLine(listOf(it)) }),3)
    private fun plan(frame: CapturedFrame, result: OcrScanResult = result(word(100))) =
        BandOcr.plan(FrameMotion(Probe(base,0),Probe(frame,1)),result)

    @Test fun leadingEdgePaddingAndMedianMarginInBothDirections() {
        for (dy in listOf(-120,-40,40,120)) {
            val band = plan(base.copy(image=image(dy))).panes.single()
            val n = kotlin.math.abs(dy)
            val padded = maxOf(96,n+14)
            assertEquals(Rectangle(0,if (dy>0) 0 else h-n,w,n),band.core)
            assertEquals(Rectangle(0,if (dy>0) 0 else h-padded,w,padded),band.crop)
        }
    }

    @Test fun stationaryPaneStaysFixedAndContradictoryMovingLanesFailClosed() {
        val panes = plan(base.copy(image=image(0,-40,-40))).panes
        assertEquals(listOf(0,-40),panes.map { it.dy })
        assertEquals(Rectangle(40,404,80,96),panes.last().crop)
        assertEquals(BandFallback.LANES_DISAGREE,plan(base.copy(image=image(-40,-20,-40))).reason)
        assertEquals(BandFallback.SEAM,plan(base.copy(image=image(0,-40,-40)),result(word(100,37))).reason)
    }

    @Test fun largeBandUnverifiedMotionAndInteriorDamageFailClosed() {
        assertEquals(BandFallback.NONE,plan(base.copy(image=image(186))).reason)
        assertEquals(BandFallback.TOO_TALL,plan(base.copy(image=image(187))).reason)
        assertEquals(BandFallback.TOO_TALL,plan(base.copy(image=image(210))).reason)
        assertEquals(BandFallback.NO_SCROLL,plan(base).reason)
        assertEquals(BandFallback.UNEXPLAINED,plan(base.copy(image=image(-40).apply { setRGB(59,223,0) })).reason)
    }

    @Test fun stickyHeaderAndFooterBoundTheRevealedPane() {
        for (dy in listOf(-40,40)) {
            val frame=base.copy(image=image(dy))
            for (y in (0 until 30)+(480 until h)) for (x in 0 until w)
                frame.image.setRGB(x,y,base.image.getRGB(x,y))
            val panes=plan(frame).panes
            assertEquals(listOf(0,dy,0),panes.map { it.dy })
            assertEquals(Rectangle(0,if (dy<0) 384 else 30,w,96),panes[1].crop)
        }
        val thin=base.copy(image=image(-12))
        for (y in (0 until 90)+(175 until h)) for (x in 0 until w)
            thin.image.setRGB(x,y,base.image.getRGB(x,y))
        assertEquals(BandFallback.SHORT_CONTEXT,plan(thin).reason)
    }

    @Test fun bandOwnsCrossingWordsButPreservesSeparateOccurrencesAndFractionalScale() = runTest {
        val frame = base.copy(image=image(-40),captureToLogicalX=.8f,captureToLogicalY=.75f)
        val old = base.copy(captureToLogicalX=.8f,captureToLogicalY=.75f)
        fun scaled(vararg words: OcrWord) = OcrScanResult(OcrLayoutGrouper.groupLines(
            words.map { OcrRawLine(listOf(it)) },.8f,.75f),3)
        val previous = scaled(word(100),word(120),word(485))
        val plan = BandOcr.plan(FrameMotion(Probe(old,0),Probe(frame,1)),previous)
        val out = BandOcr.read(frame,"en",previous,plan,null,LineOcrCache()) { crop,_ ->
            assertEquals(96,crop.image.height)
            assertEquals(.75f,crop.captureToLogicalY)
            // Origin 404. First word overlaps the retained boundary neighbour; band wins.
            scaled(word(449-404),word(480-404))
        }
        val words = out.result.blocks.flatMap { it.lines.flatten() }.map { it.bounds.physical(frame) }
        assertEquals(listOf(60,80,449,480),words.map { it.y }.sorted())
        assertTrue(words.all { it.x==6 && it.width==8 && it.height==14 })
    }

    @Test fun coldCasesUseFullButReturningLinesNeedNoNativeCall() = runTest {
        val moved = base.copy(image=image(-40))
        var calls = 0
        val stats=mutableListOf<BandStats>()
        val inc = IncrementalOcr({ stats+=it }) { f,_ ->
            calls++
            assertEquals(h,f.image.height,"Cold case needs full context; returning lines are cached")
            if (f === moved) result(word(60),word(470)) else result(word(28),word(100))
        }
        inc.scan(base,"en")
        assertEquals("full",inc.scan(moved,"en").mode)
        assertEquals("band",inc.scan(base,"en").mode)
        assertEquals(2,calls)
        assertEquals("identical",inc.scan(base,"en").mode)
        assertEquals(listOf(BandFallback.FIRST,BandFallback.UNVALIDATED,BandFallback.NONE),stats.map { it.fallbackReason })
        assertEquals(1,stats.last().reusedLines)
        assertEquals(40,stats.last().bandRows)
        assertEquals(56,stats.last().marginRows)
    }

    @Test fun driftInRetainedWordsInvalidatesTheEntireMerge() = runTest {
        val moved = base.copy(image=image(-40))
        var calls = 0
        val reasons=mutableListOf<BandFallback>()
        val inc = IncrementalOcr({ reasons+=it.fallbackReason }) { f,_ ->
            calls++
            if (f === moved) result(word(70),word(470)) else result(word(28),word(100))
        }
        inc.scan(base,"en"); inc.scan(moved,"en")
        assertEquals("full",inc.scan(base,"en").mode)
        assertEquals(3,calls)
        assertEquals(BandFallback.DRIFT,reasons.last())
    }

    @Test fun evictedLineUsesNativeCropAndCropFailureFallsBackToFull() = runTest {
        val moved=base.copy(image=image(-40))
        for (fail in listOf(false,true)) {
            val reasons=mutableListOf<BandFallback>()
            val calls=mutableListOf<Int>()
            val inc=IncrementalOcr({ reasons+=it.fallbackReason },LineOcrCache(maxEntries=0)) { f,_ ->
                calls+=f.image.height
                when {
                    f===moved -> result(word(60),word(470))
                    f===base -> result(word(28),word(100))
                    fail -> throw java.io.IOException()
                    else -> result(word(28))
                }
            }
            inc.scan(base,"en"); inc.scan(moved,"en"); inc.scan(base,"en")
            assertEquals(if (fail) listOf(h,h,96,h) else listOf(h,h,96),calls)
            assertEquals(if (fail) BandFallback.CROP_ERROR else BandFallback.NONE,reasons.last())
        }
    }

    @Test fun cropDeadlineFailsTheScanWithoutASecondFullDeadline() = runTest {
        val moved=base.copy(image=image(-40))
        var stuck=false
        val inc=IncrementalOcr({},LineOcrCache(maxEntries=0)) { f,_ ->
            when {
                f===moved -> result(word(60),word(470))
                f===base && !stuck -> result(word(28),word(100))
                else -> { delay(5_000); throw java.net.SocketTimeoutException("Windows OCR request exceeded 5000 ms") }
            }
        }
        inc.scan(base,"en"); inc.scan(moved,"en")
        stuck=true
        val start=currentTime
        assertFailsWith<java.net.SocketTimeoutException> { inc.scan(base,"en") }
        assertTrue(currentTime-start<=5_100,"Scan held the OCR lock for ${currentTime-start} ms")
    }

    @Test fun paneCropOffsetsXAndYWithoutMovingTheFixedColumn() = runTest {
        val frame=base.copy(image=image(0,-40,-40))
        val old=result(word(100),word(160,50))
        val read=BandOcr.read(frame,"en",old,plan(frame,old),null,LineOcrCache()) { crop,_ ->
            assertEquals(80,crop.image.width)
            result(word(66,10))
        }
        val boxes=read.result.blocks.flatMap { it.lines.flatten() }.map { it.bounds.physical(frame) }
        assertEquals(listOf(6 to 100,50 to 120,50 to 470),boxes.map { it.x to it.y })
    }

    @Test fun witnessUsesAllFourPhysicalCoordinatesAndMultiplicity() {
        val f=base.copy(captureToLogicalX=.5f,captureToLogicalY=.75f)
        val w=word(100)
        val witness=BandWitness.from(f,result(w,w.copy(bounds=word(200).bounds)))
        val other=word(200)
        assertTrue(witness.accepts(f,result(other,w.copy(bounds=w.bounds.copy(right=w.bounds.right+1)))))
        assertFalse(witness.accepts(f,result(other,w.copy(bounds=w.bounds.copy(bottom=w.bounds.bottom+1.6f)))))
        assertFalse(witness.accepts(f,result(w,w)))
        assertFalse(witness.accepts(f,result(w)))
        assertFalse(witness.accepts(f,result(w,other.copy(text="different"))))
    }

    @Test fun witnessRejectsTheSameWordsAndBoxesRegroupedIntoOtherLines() {
        val left=OcrWord(BoundingBox(6f,100f,14f,114f),"left")
        val right=OcrWord(BoundingBox(60f,100f,80f,114f),"right")
        fun block(vararg line: OcrWord) = OcrTextBlock(
            BoundingBox(line.minOf { it.bounds.left },100f,line.maxOf { it.bounds.right },114f),
            line.joinToString(" ") { it.text },1,14f,listOf(line.toList()))
        val full=OcrScanResult(listOf(block(left,right)),3)
        val split=OcrScanResult(listOf(block(left),block(right)),3)
        assertNotEquals(full.blocks,split.blocks)
        val witness=BandWitness.from(base,full)
        assertTrue(witness.accepts(base,OcrScanResult(listOf(block(left,right)),5)))
        assertFalse(witness.accepts(base,split),"One native row became two translation blocks")
        assertFalse(witness.accepts(base,OcrScanResult(listOf(block(right,left)),3)),"Word order within the line changed")
    }

    @Test fun partialCacheHitOnlyReadsTheMissingRunWithContext() = runTest {
        val frame=base.copy(image=image(-150))
        val previous=result(word(220))
        val plan=plan(frame,previous)
        val cache=LineOcrCache()
        val cached=listOf(word(355)); val missing=listOf(word(480))
        val inventory=listOf(cache.put(frame,"en",cached)!!,LineOcrCache.crop(frame,missing)!!)
        var calls=0
        val read=BandOcr.read(frame,"en",previous,plan,inventory,cache) { crop,_ ->
            calls++
            assertEquals(96,crop.image.height)
            assertEquals(frame.image.getRGB(0,404),crop.image.getRGB(0,0))
            result(word(76))
        }
        assertEquals(1,calls); assertEquals(1,read.reused)
        assertEquals(listOf(70,355,480),read.result.blocks.flatMap { it.lines.flatten() }.map { it.bounds.top.toInt() }.sorted())
    }
}
