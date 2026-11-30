package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.overlay.ReadingPatch
import com.curtaintranslator.shared.model.BoundingBox
import java.awt.Rectangle
import java.awt.image.BufferedImage
import kotlin.test.*

class ReadingSceneTest {
    @Test fun partialParagraphKeepsOnlyVerifiedLinesNotCoveredByANewPatch() {
        val source = ScriptedScreen.probe()
        val words = listOf(100,120,140).map { ScriptedScreen.block(it,"source").lines.single() }
        val block = OcrTextBlock(BoundingBox(5f,100f,25f,150f),"paragraph",3,10f,words)
        val sprite = ReadingPatch(BufferedImage(20,50,BufferedImage.TYPE_INT_ARGB).apply {
            for (y in 0 until height) if (y % 20 < 10) for (x in 0 until width) setRGB(x,y,-1)
        },Rectangle(5,100,20,50),listOf("One","Two","Three"))
        val lines = ReadingScene.linePatches(source.frame, block, sprite)
        val previous = ReadingScene(source, lines, "same")
        val next = ScriptedScreen.probe()
        next.frame.image.setRGB(7,142,0)
        val replacement = ScriptedScreen.patch(100,"Replacement")
        val scene = ReadingScene(next,listOf(replacement),"same").keepingVerified(previous)
        assertEquals(listOf("Replacement","Two"),scene.patches.map { it.lines.single() })
        assertEquals(Rectangle(5,120,20,10),scene.patches.last().box)
        assertTrue(ReadingScene(next,emptyList(),"other").keepingVerified(previous).patches.isEmpty())
    }

    @Test fun verifiesLargeMotionBeyondTheOriginalSearchWindow() {
        val source = ScriptedScreen.probe()
        val next = ScriptedScreen.probe(scroll=350)
        val scene = ReadingScene(source,listOf(ScriptedScreen.patch(10,"Header"),ScriptedScreen.patch(450,"Body")))
        assertEquals(listOf(0,-350),scene.positions(next))
    }

    @Test fun aStationarySidebarDoesNotMakeTheMovingDocumentAnUnrelatedPage() {
        val source = ScriptedScreen.probe()
        val next = ScriptedScreen.probe(scroll=65)
        for (y in 0 until 500) for (x in 40 until 80) {
            next.frame.image.setRGB(x,y,source.frame.image.getRGB(x,y))
        }
        val motion = FrameMotion(source,next)
        assertTrue(motion.related)
        assertEquals(-65,motion.offset(Rectangle(5,200,20,10)))
        assertEquals(0,motion.offset(Rectangle(45,200,20,10)))
    }
}

