package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.overlay.*
import com.curtaintranslator.desktop.translation.TranslationEngineType.FAST_WEB
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.CurtainDirection.ABOVE_TRANSLATED
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.font.FontRenderContext
import java.awt.font.TextLayout
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PageInventoryRegressionTest {
    private val route = TranslationRoute("es","en",FAST_WEB)
    private val view = ReadingView(490f,500f,ABOVE_TRANSLATED,80f)
    private val cache = PatchReuse()

    private fun page(vararg words: Pair<String,String>): Pair<CapturedFrame,List<OcrTextBlock>> {
        val image = BufferedImage(400,500,BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0,0,image.width,image.height)
            // Stable informative sidebar establishes page continuity during the restyle.
            g.color = Color.GRAY
            for (x in 280 until image.width step 2) g.drawLine(x,0,x,image.height-1)
            g.color = Color.BLACK
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val blocks = words.mapIndexed { i,(text,family) ->
                val shape = TextLayout(text,Font(family,Font.PLAIN,32),FontRenderContext(null,true,true))
                    .getOutline(AffineTransform.getTranslateInstance(15.0,45.0+70*i))
                g.fill(shape)
                val r = shape.bounds
                val b = BoundingBox(r.x.toFloat(),r.y.toFloat(),r.maxX.toFloat(),r.maxY.toFloat())
                OcrTextBlock(b,text,1,b.height,listOf(listOf(OcrWord(b,text))))
            }
            return ScriptedScreen.probe().frame.copy(image=image) to blocks
        } finally { g.dispose() }
    }

    @Test fun provisionalOverflowMissRetriesWhenTheCurrentFramesOcrCompletes() = runTest {
        val (first,blocks) = page("Reading" to "Georgia")
        val (edited,_) = page("Reading" to "Georgia")
        edited.image.setRGB(1,418,Color.BLACK.rgb)
        val block = blocks.single()
        val typography = FontFamilyVote().forPage(first.image,blocks,1f,1f)
        val free = typography.contextFor(block)
        val translation = (2..40).asSequence().map { n -> List(n) { "ii" }.joinToString(" ") }.first { value ->
            ReadingPatchBuilder.build(first.image,block,value,1f,1f,free.copy(bottomLimit=0)) == null &&
                ReadingPatchBuilder.build(first.image,block,value,1f,1f,free)?.lines?.size == 2
        }
        val endFirst = CompletableDeferred<Unit>()
        val endSecond = CompletableDeferred<Unit>()
        var scans = 0
        var attempts = 0
        val draws = mutableListOf<DisplayUpdate>()
        val r = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope,coalescingWindowMs=0),
            provider { keys -> keys.associateWith { translation } }, recognize = {
                if (++scans == 1) endFirst.await() else endSecond.await()
                Recognition(listOf(Candidate(block)),1,1,typography=typography)
            }, prepare = { frame,c,value -> attempts++; prepareReadingPatch(frame,c,value,cache) },
            view = { view },show = { draws += it },nowNs = { currentTime*1_000_000L })
        r.offer(Probe(first,0)); runCurrent()
        advanceTimeBy(1); r.offer(Probe(edited,1_000_000)); runCurrent()
        endFirst.complete(Unit); runCurrent()
        assertEquals(2,scans)
        assertEquals(1,attempts)
        assertTrue(draws.last().scene.patches.isEmpty())
        endSecond.complete(Unit); runCurrent()
        assertEquals(translation,draws.last().scene.patches.single().lines.joinToString(" "))
        assertEquals(2,attempts)
    }

    @Test fun retainedBlockUsesNewMajorityFamilyWithoutRequestingItsTranslationAgain() = runTest {
        val texts = listOf("Reading","paragraph","details")
        val (first,old) = page(*texts.map { it to "Georgia" }.toTypedArray())
        val (next,new) = page(texts[0] to "Georgia",texts[1] to "Consolas",texts[2] to "Consolas")
        val votes = FontFamilyVote()
        val calls = mutableListOf<String>()
        val draws = mutableListOf<DisplayUpdate>()
        val r = ScanCoordinator(backgroundScope,route,TranslationQueue(backgroundScope,coalescingWindowMs=0),
            provider { keys -> calls += keys; keys.associateWith { "New" } }, recognize = { probe ->
                val blocks = if (probe.frame === first) old else new
                val typography = votes.forPage(probe.frame.image,blocks,1f,1f)
                Recognition(blocks.map { Candidate(it) },blocks.size,1,typography=typography)
            }, prepare = { frame,c,value -> prepareReadingPatch(frame,c,value,cache) },
            view = { view },show = { draws += it },nowNs = { currentTime*1_000_000L })
        r.offer(Probe(first,0)); runCurrent()
        val before = draws.last().scene.patches
        assertEquals(3,before.size)
        assertTrue(before.all { it.font.family == "Georgia" })
        advanceTimeBy(1); r.offer(Probe(next,1_000_000)); runCurrent()
        val after = draws.last().scene.patches
        assertEquals(3,after.size)
        assertTrue(after.all { p -> p.runFonts.all { it.family == "Consolas" } })
        assertEquals(1,calls.count { it.equals(texts.first(),ignoreCase=true) })
    }
}
