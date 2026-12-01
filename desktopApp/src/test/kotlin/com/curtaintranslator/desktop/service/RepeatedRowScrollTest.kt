package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.translation.TranslationEngineType.FAST_WEB
import com.curtaintranslator.shared.model.CurtainDirection.ABOVE_TRANSLATED
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class RepeatedRowScrollTest {
    private companion object {
        const val ROW = 20
        const val REPEATED = 200
        const val LANDMARK = 320
    }

    /** One wide table column. The middle of each repeated cell has the same ink pattern;
     * its little ID glyph at the left edge (outside the camera strip) changes every row. */
    private fun table(scroll: Int): CapturedFrame {
        val frame = ScriptedScreen.probe(scroll).frame
        for (y in 0 until frame.image.height) {
            val source = y+scroll
            if (source !in 140 until 280) continue
            val line = source % ROW
            for (x in 0 until frame.image.width) {
                val ink = if (x < 12) line in 2..8 && (((source/ROW) shr (x/3)) and 1) != 0
                          else line in 2..8 && (x+line)%7 < 2
                frame.image.setRGB(x,y,if (ink) 0xf0f0f0 else 0x141414)
            }
        }
        return frame
    }

    /** Exactly two moving landmarks in this strip. The hover interrupts any contiguous
     * shifted match between the lower landmarks and the repeated row at y=200. */
    private fun interruptedTable(scroll: Int): CapturedFrame {
        val frame = table(scroll)
        val box = Rectangle(0,REPEATED,frame.image.width,10)
        val col = StripColumn.plan(frame,listOf(box)).single()
        for (y in 0 until frame.image.height) {
            val ink = when {
                y < 90 -> 0x100000+y // Fixed, distinctive header.
                scroll != 0 && y == 260 -> 0x663344
                y+scroll == LANDMARK -> 0xabcdef
                y+scroll == 380 -> 0x998877
                else -> 0x141414
            }
            for (x in col.x until col.x+col.width) frame.image.setRGB(x,y,ink)
        }
        return frame
    }

    private inner class Replay(val test: TestScope, val anchor: CapturedFrame = table(0), val scrollOnRescan: Int? = null) {
        var live = anchor
        var probes = 0
        val draws = mutableListOf<Map<String,Int>>()
        val rows = mapOf("Header" to 30,"Repeated" to REPEATED,"Adjacent" to REPEATED+ROW,"Landmark" to LANDMARK)
        val reader = ScanCoordinator(test.backgroundScope,TranslationRoute("es","en",FAST_WEB),
            TranslationQueue(test.backgroundScope),provider { error("local translations only") },
            recognize = { probe -> Recognition(rows.map { (label,originalY) ->
                val dy = if (label == "Header" || probe.frame === anchor) 0 else -(scrollOnRescan ?: 0)
                val block = ScriptedScreen.block(originalY+dy,"source $originalY")
                val box = block.bounds.copy(left=0f,right=anchor.image.width.toFloat())
                Candidate(block.copy(bounds=box,lines=listOf(listOf(OcrWord(box,block.text)))),label)
            },rows.size,1) },
            prepare = { _,c,label ->
                val y = c.block.bounds.top.toInt()
                val w = anchor.image.width
                listOf(ScriptedScreen.patch(y,label).copy(box=Rectangle(0,y,w,10),
                    pixels=BufferedImage(w,10,BufferedImage.TYPE_INT_RGB)))
            },
            view = { ReadingView(490f,500f,ABOVE_TRANSLATED,80f) },
            show = { u -> draws += u.scene.patches.associate { it.lines.single() to it.box.y } },
            automatic = { scrollOnRescan != null },nowNs = { test.testScheduler.currentTime*1_000_000L })

        init {
            anchor.readStrips = { _,columns ->
                probes++
                val col = columns.single()
                check(col.x >= 12)
                listOf(col.rows(live.image))
            }
            reader.offer(Probe(anchor,0)); test.runCurrent()
            assertEquals(rows,draws.last())
        }

        fun tick(ms: Long) { test.advanceTimeBy(ms); test.runCurrent() }
    }

    @Test fun oneRowScrollCannotKeepThePredecessorOverAnIdenticalSampledCell() = runTest {
        val r = Replay(this)
        r.live = table(ROW)
        val cell = Rectangle(0,REPEATED,r.anchor.image.width,10)
        val sampled = StripColumn.plan(r.anchor,listOf(cell)).single()
        val stripCell = Rectangle(sampled.x,cell.y,sampled.width,cell.height)
        assertTrue(FrameMotion.sameRegion(r.anchor.image,r.live.image,stripCell,0))
        assertFalse(FrameMotion.sameRegion(r.anchor.image,r.live.image,cell,0))
        assertTrue(FrameMotion.sameRegion(r.anchor.image,r.live.image,cell,-ROW))

        val before = r.draws.size
        r.tick(12) // Only the strip camera gets the new pixels.
        assertEquals(LANDMARK-ROW,r.draws.last()["Landmark"],"the same lane detected the scroll")
        assertTrue(r.draws.drop(before).all { draw ->
            draw["Repeated"] == null || draw["Repeated"] == REPEATED-ROW
        },"an identical sampled cell is not evidence that the whole row stayed put")

        r.reader.offer(Probe(r.live,testScheduler.currentTime*1_000_000L)); runCurrent()
        assertEquals(REPEATED-ROW,r.draws.last()["Repeated"],"the full-width pixels confirm the correct row")
    }

    @Test fun sparseLandmarksStillEstablishScrollBetweenRepeatedCells() {
        val frame = table(0)
        val box = Rectangle(0,REPEATED,frame.image.width,10)
        val col = StripColumn.plan(frame,listOf(box)).single()
        val moved = table(ROW)
        fun marker(y: Int) = when (y) { 140 -> 0xabcdef; 320 -> 0x998877; else -> 0x141414 }
        // Only four sampled scanlines differ, but each of the two distinctive moving
        // landmarks supplies three independent row triples to the lane's shift vote.
        for (y in 0 until frame.image.height) for (x in col.x until col.x+col.width) {
            frame.image.setRGB(x,y,marker(y))
            moved.image.setRGB(x,y,marker(y+ROW))
        }
        val registration = StripRegistration(frame,listOf(col.rows(moved.image)))
        assertEquals(listOf(-ROW),registration.shifts())
        assertNull(registration.offset(box),"identical paper at both positions cannot verify a row ID")
    }

    @Test fun independentHoverCannotShieldAnAmbiguousRowFromTheFirstScrollUpdate() = runTest {
        val r = Replay(this,interruptedTable(0))
        r.live = interruptedTable(ROW)
        val cell = Rectangle(0,REPEATED,r.anchor.image.width,10)
        val col = StripColumn.plan(r.anchor,listOf(cell)).single()
        val sampled = Rectangle(col.x,cell.y,col.width,cell.height)
        for (dy in listOf(0,-ROW)) assertTrue(FrameMotion.sameRegion(r.anchor.image,r.live.image,sampled,dy))
        assertFalse(FrameMotion.sameRegion(r.anchor.image,r.live.image,cell,0))
        assertTrue(FrameMotion.sameRegion(r.anchor.image,r.live.image,cell,-ROW))

        val probes = r.probes
        val before = r.draws.size
        r.tick(10) // No full capture has returned.
        assertEquals(probes+1,r.probes)
        assertEquals(LANDMARK-ROW,r.draws.last()["Landmark"])
        assertTrue(r.draws.drop(before).all { "Repeated" !in it },"both hypotheses match the strip at y=200")
        assertTrue(r.draws.drop(before).all { it["Header"] == 30 },"the fixed header must stay visible")

        r.reader.offer(Probe(r.live,testScheduler.currentTime*1_000_000L)); runCurrent()
        assertEquals(REPEATED-ROW,r.draws.last()["Repeated"])
    }

    @Test fun patchHypothesesPreserveTheFixedHeaderInTheScrollingLane() {
        val anchor = interruptedTable(0)
        val live = interruptedTable(ROW)
        val header = Rectangle(0,30,anchor.image.width,10)
        val col = StripColumn.plan(anchor,listOf(header)).single()
        val motion = StripRegistration(anchor,listOf(col.rows(live.image)))
        assertEquals(listOf(-ROW),motion.shifts())
        assertEquals(0,motion.offset(header),"only the fixed position matches")
        assertEquals(-ROW,motion.offset(Rectangle(0,LANDMARK,header.width,1)),"only the shifted position matches")
        assertNull(motion.offset(Rectangle(0,260,header.width,ROW+1)),"the hover spoils both positions")
    }

    private fun toolbarTable(scroll: Int, hovered: Boolean): CapturedFrame {
        val frame = table(scroll)
        val label = Rectangle(0,30,frame.image.width,10)
        val strip = StripColumn.plan(frame,listOf(label)).single()
        val sampled = strip.x until strip.x+strip.width
        for (y in 0 until 80) for (x in 0 until frame.image.width) {
            val ink = when {
                hovered && y in 32..35 && x in sampled -> 0x555555
                x !in sampled && y in 32..37 && x%5 < 3 -> 0xeeeeee // Fixed words on either side of the gap.
                x !in sampled && y in 12..14 && x%3 == 0 -> 0xaaaaaa // Unrelated ink at the proposed target.
                else -> 0x141414
            }
            frame.image.setRGB(x,y,ink)
        }
        // Vertical strokes: every sampled scanline has the same hash, but contains real ink transitions.
        for (y in LANDMARK-scroll until LANDMARK-scroll+10) for (x in sampled)
            frame.image.setRGB(x,y,if (x%5 < 2) 0xf0f0f0 else 0x141414)
        return frame
    }

    @Test fun hoverOnToolbarWhitespaceCannotMoveFixedWordsWithTheBody() = runTest {
        val r = Replay(this,toolbarTable(0,false),scrollOnRescan=ROW)
        r.live = toolbarTable(ROW,true)
        val label = Rectangle(0,30,r.anchor.image.width,10)
        val col = StripColumn.plan(r.anchor,listOf(label)).single()
        val gap = Rectangle(col.x,label.y,col.width,label.height)
        assertFalse(FrameMotion.sameRegion(r.anchor.image,r.live.image,gap,0))
        assertTrue(FrameMotion.sameRegion(r.anchor.image,r.live.image,gap,-ROW))
        assertFalse(FrameMotion.sameRegion(r.anchor.image,r.live.image,label,-ROW))

        val probes = r.probes
        val before = r.draws.size
        r.tick(10)
        assertEquals(probes+1,r.probes)
        assertTrue(r.draws.size > before)
        assertNull(r.draws.last()["Header"],"blank paper must not authorize a move")
        r.tick(40)
        assertTrue(r.draws.drop(before).all { "Header" !in it })
        // The hover persists. Authoritative full-frame recognition can lay out the fixed words anew.
        r.reader.offer(Probe(r.live,testScheduler.currentTime*1_000_000L)); runCurrent()
        assertEquals(label.y,r.draws.last()["Header"])
        assertTrue(r.draws.none { it["Header"] == label.y-ROW })
    }

    @Test fun matchingBodyInkMovesEvenWhenEveryScanlineHasTheSamePattern() = runTest {
        val r = Replay(this,toolbarTable(0,false))
        r.live = toolbarTable(ROW,true)
        r.tick(10) // No new full frame.
        assertEquals(LANDMARK-ROW,r.draws.last()["Landmark"])
    }

    @Test fun aOneScanlineMatchNeedsAnInkTransitionNotJustMatchingPaper() {
        val anchor = toolbarTable(0,false)
        val live = toolbarTable(ROW,true)
        val labelRow = Rectangle(0,33,anchor.image.width,1)
        val col = StripColumn.plan(anchor,listOf(labelRow)).single()
        val motion = StripRegistration(anchor,listOf(col.rows(live.image)))
        assertEquals(listOf(-ROW),motion.shifts())
        assertNull(motion.offset(labelRow))
    }

    @Test fun staticTableKeepsAllRepeatedRowPatchesInPlaceAcrossProbes() = runTest {
        val r = Replay(this)
        val before = r.draws.lastIndex
        val captures = r.probes
        r.tick(1200)
        assertTrue(r.probes > captures)
        assertTrue(r.draws.drop(before).all { it == r.rows })
    }
}
