package com.curtaintranslator.desktop.capture

import kotlin.test.*

class FrameMotionVerdictsTest {
    private fun probe(time: Long, change: Boolean = false) = Probe(ScriptedScreen.probe().frame.also {
        if (change) it.image.setRGB(60,400,0)
    },time)

    @Test fun eachPairIsComparedOnceInEitherOrder() {
        val verdicts = FrameMotionVerdicts()
        val a = probe(0)
        val same = probe(1)
        val changed = probe(2,change = true)
        repeat(3) {
            assertTrue(verdicts.identical(a,same))
            assertTrue(verdicts.identical(same,a))
            assertFalse(verdicts.identical(a,changed))
        }
        assertEquals(2,verdicts.compared)
    }

    @Test fun sameProbeAndOtherGeometryNeedNoComparison() {
        val verdicts = FrameMotionVerdicts()
        val a = probe(0)
        val narrow = ScriptedScreen.probe().frame.let {
            Probe(CapturedFrame(it.image.getSubimage(0,0,40,500),it.monitor,it.captureToLogicalX,it.captureToLogicalY),1)
        }
        assertTrue(verdicts.identical(a,a))
        assertFalse(verdicts.identical(a,narrow))
        assertEquals(0,verdicts.compared)
    }

    @Test fun motionSharesTheVerdictAndKeepsItsResults() {
        val verdicts = FrameMotionVerdicts()
        val a = probe(0)
        val moved = Probe(ScriptedScreen.probe(scroll = 30).frame,1)
        val shared = FrameMotion(a,moved,verdicts = verdicts)
        val plain = FrameMotion(a,moved)
        assertEquals(plain.identical,shared.identical)
        assertEquals(plain.verifiedScroll,shared.verifiedScroll)
        assertEquals(plain.offset(java.awt.Rectangle(5,200,20,10)),shared.offset(java.awt.Rectangle(5,200,20,10)))
        assertFalse(FrameMotion(moved,a,verdicts = verdicts).identical)
        assertEquals(1,verdicts.compared)
    }
}
