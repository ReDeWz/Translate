package com.curtaintranslator.desktop.capture

import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.math.roundToInt
import kotlin.test.*

class StripProbeTest {
    @Test fun physicalColumnsFollowVisiblePanesAndDefaultToCentreAtFractionalDpi() {
        val frame = ScriptedScreen.probe().frame.let { f ->
            f.copy(image = BufferedImage(1000,625,BufferedImage.TYPE_INT_RGB),
                captureToLogicalX = .8f,captureToLogicalY = .8f,
                monitor = f.monitor.copy(logicalBounds = Rectangle(-800,-40,800,500)))
        }
        val fallback = StripColumn.plan(frame,emptyList()).single()
        assertTrue(500 in fallback.x until fallback.x+fallback.width)
        val columns = StripColumn.plan(frame,listOf(Rectangle(3,120,40,20),Rectangle(853,80,40,20)))
        assertTrue(columns.size in 2..3)
        for (x in listOf(23,873)) assertTrue(columns.any { x in it.x until it.x+it.width })
        assertTrue(columns.all { it.width <= 50 && frame.monitor.logicalBounds.contains(it.bounds) })
    }

    @Test fun sameHeightStationarySidebarDoesNotFollowMovingBody() {
        val base = ScriptedScreen.probe().frame
        val width = 240
        fun pane(scroll: Int): BufferedImage {
            val img = BufferedImage(width,base.image.height,BufferedImage.TYPE_INT_RGB)
            val moving = ScriptedScreen.probe(scroll).frame.image
            for (y in 0 until img.height) for (x in 0 until width)
                img.setRGB(x,y,(if (x<100) base.image else moving).getRGB(x%80,y))
            return img
        }
        val frame = base.copy(image = pane(0),monitor = base.monitor.copy(logicalBounds = Rectangle(0,0,width,500)))
        val sidebar = Rectangle(20,200,30,10)
        val body = Rectangle(150,200,45,10)
        val columns = StripColumn.plan(frame,listOf(body,sidebar))
        val moved = pane(27)
        val motion = StripRegistration(frame,columns.map { it.rows(moved) })
        assertEquals(0,motion.offset(sidebar))
        assertEquals(-27,motion.offset(body))
    }
    @Test fun fullVerifierCanConfirmAnIsolatedStripShiftButNeverOverEditedPixels() {
        val old = ScriptedScreen.probe()
        val box = Rectangle(5,200,20,10)
        val frame = ScriptedScreen.probe()
        val dy = -35
        // Only this sprite moved. There is no page-wide row-profile scroll to discover.
        for (y in box.y until box.y+box.height) for (x in box.x until box.x+box.width) {
            frame.frame.image.setRGB(x,y,0)
            frame.frame.image.setRGB(x,y+dy,old.frame.image.getRGB(x,y))
        }
        assertNull(FrameMotion(old,frame).offset(box))
        assertEquals(dy,FrameMotion(old,frame,listOf(dy)).offset(box))
        frame.frame.image.setRGB(6,170,frame.frame.image.getRGB(6,170) xor 0xffffff)
        assertNull(FrameMotion(old,frame,listOf(dy)).offset(box))
    }

    @Test fun physicalOriginUsesDeviceDpiRatherThanTheRoundedMonitorWidthRatio() {
        // Windows reports 1707 logical px for a 2560px monitor at 150%.
        val base = ScriptedScreen.probe().frame
        val frame = base.copy(image = BufferedImage(2560,500,BufferedImage.TYPE_INT_RGB),
            captureToLogicalX = 1707f/2560f,
            monitor = base.monitor.copy(logicalBounds = Rectangle(-1707,0,1707,500),scaleX = 1.5))
        val col = StripColumn.plan(frame,listOf(Rectangle(1692,20,20,10))).single()
        val left = col.bounds.x-frame.monitor.logicalBounds.x
        assertEquals((left*1.5).roundToInt(),col.x)
    }
}
