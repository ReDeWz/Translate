package com.curtaintranslator.desktop.qa

import com.curtaintranslator.desktop.capture.*
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/** Runs against the installed language pack; never captures a monitor or contacts a provider. */
class BandOcrValidation {
    private fun page(font: String, size: Int, dark: Boolean): BufferedImage {
        val page = BufferedImage(2560,2240,BufferedImage.TYPE_INT_RGB)
        val g = page.createGraphics()
        try {
            g.color = if (dark) Color(32,34,38) else Color.WHITE
            g.fillRect(0,0,page.width,page.height)
            g.color = if (dark) Color.WHITE else Color(23,31,42)
            g.font = Font(font,Font.PLAIN,size)
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING,RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            var y = 24
            var i = 0
            while (y < page.height) {
                val words = "Reading this page again, line " + i + "."
                g.drawString(words,55+(i*71)%201,y)
                g.drawString(words,910+(i*37)%201,y)
                g.drawString(words,1750+(i*53)%201,y)
                y += size+13+(i*17)%19
                i++
            }
        } finally { g.dispose() }
        return page
    }

    private fun viewport(page: BufferedImage, top: Int): BufferedImage {
        val image = BufferedImage(page.width,1440,BufferedImage.TYPE_INT_RGB)
        image.raster.setRect(0,-top,page.raster)
        return image
    }

    private data class Diff(val missing: Int,val extra: Int,val drift: Float) {
        val safe get() = missing==0 && extra==0 && drift<=2f
    }

    // Minimum bottleneck matching within each spelling, not a set or independent nearest
    // neighbours: two occurrences cannot both claim the same reference word.
    private fun diff(reference: OcrScanResult, candidate: OcrScanResult, frame: CapturedFrame): Diff {
        fun words(result: OcrScanResult) = result.blocks.flatMap { it.lines.flatten() }.groupBy { it.text }
        val ref = words(reference); val got = words(candidate)
        var missing=0; var extra=0; var drift=0f
        for (text in ref.keys+got.keys) {
            val a=ref[text].orEmpty(); val b=got[text].orEmpty()
            missing += (a.size-b.size).coerceAtLeast(0)
            extra += (b.size-a.size).coerceAtLeast(0)
            if (a.isEmpty() || b.isEmpty()) continue
            val small = if (a.size<=b.size) a else b
            val large = if (a.size<=b.size) b else a
            val costs = small.map { x -> large.map { y ->
                val u=x.bounds; val v=y.bounds
                maxOf(abs(u.left-v.left)/frame.captureToLogicalX,abs(u.right-v.right)/frame.captureToLogicalX,
                    abs(u.top-v.top)/frame.captureToLogicalY,abs(u.bottom-v.bottom)/frame.captureToLogicalY)
            } }
            fun fits(limit: Float): Boolean {
                val owner=IntArray(large.size) { -1 }
                fun match(i: Int, seen: BooleanArray): Boolean {
                    for (j in large.indices) if (!seen[j] && costs[i][j]<=limit) {
                        seen[j]=true
                        if (owner[j]<0 || match(owner[j],seen)) { owner[j]=i; return true }
                    }
                    return false
                }
                return small.indices.all { match(it,BooleanArray(large.size)) }
            }
            val limits=costs.flatten().distinct().sorted()
            var lo=0; var hi=limits.lastIndex
            while (lo<hi) {
                val mid=(lo+hi)/2
                if (fits(limits[mid])) hi=mid else lo=mid+1
            }
            drift=maxOf(drift,limits[lo])
        }
        return Diff(missing,extra,drift)
    }

    @Test fun compareNativeBandToFull() = runBlocking {
        assumeTrue("opt in with CURTAIN_OCR_BENCH=1", System.getenv("CURTAIN_OCR_BENCH") == "1")
        WindowsOcrEngine().use { engine ->
            var cases=0; var unsafe=0; var warmBands=0
            val fullTimes=mutableListOf<Long>()
            val trialTimes=mutableListOf<Long>()
            val warmTimes=mutableListOf<Long>()
            val fullStages=mutableListOf<OcrStageTimings>()
            val bandStages=mutableListOf<OcrStageTimings>()
            for (font in listOf("Segoe UI","Georgia","Consolas")) for (size in listOf(16,28)) for (dark in listOf(false,true)) {
                val paper=page(font,size,dark)
                val old=ocrFixtureFrame(viewport(paper,400),.8f,.8f)
                val before=engine.recognizeFrame(old,"en")
                check(before.blocks.isNotEmpty())
                for (dy in listOf(-40,40,-120,120,-300,300)) {
                    val frame=old.copy(image=viewport(paper,400-dy))
                    val plan=BandOcr.plan(FrameMotion(Probe(old,0),Probe(frame,1)),before)
                    check(plan.reason==BandFallback.NONE) { "Synthetic motion not verified: ${plan.reason}" }
                    val start=System.nanoTime()
                    val (full,stages)=engine.recognizeFrameMeasured(frame,"en")
                    fullStages+=stages
                    check(full.blocks.isNotEmpty())
                    val mid=System.nanoTime()
                    val trial=BandOcr.read(frame,"en",before,plan,null,LineOcrCache()) { crop,language ->
                        val (result,timing)=engine.recognizeFrameMeasured(crop,language)
                        bandStages+=timing
                        result
                    }
                    val end=System.nanoTime()
                    val delta=diff(full,trial.result,frame)
                    cases++
                    if (!delta.safe) unsafe++
                    // Replay measured full results for setup only; the timed return trip
                    // runs the production policy, including real native fallback on misses.
                    var seed=true
                    val incremental=IncrementalOcr { input,lang ->
                        if (!seed) engine.recognizeFrame(input,lang) else when (input) {
                            frame -> full
                            old -> before
                            else -> error("Unvalidated first visit used crop OCR")
                        }
                    }
                    incremental.scan(frame,"en")
                    check(incremental.scan(old,"en").mode=="full")
                    seed=false
                    val warmStart=System.nanoTime()
                    val delivered=incremental.scan(frame,"en")
                    val warmMs=(System.nanoTime()-warmStart)/1_000_000
                    assertTrue(diff(full,delivered,frame).safe)
                    if (delivered.mode=="band") warmBands++
                    assertTrue(delta.safe || !BandWitness.from(frame,full).accepts(frame,trial.result))
                    val fullMs=(mid-start)/1_000_000; val bandMs=(end-mid)/1_000_000
                    fullTimes+=fullMs; trialTimes+=bandMs; warmTimes+=warmMs
                    println("band_bench font=$font size=$size dark=$dark dy=$dy missing=${delta.missing} extra=${delta.extra} " +
                        "driftPx=${delta.drift} fullMs=$fullMs bandMs=$bandMs warmMode=${delivered.mode} warmMs=$warmMs")
                }
            }
            fun p50(times: List<Long>)=times.sorted()[(times.size-1)/2]
            for ((mode,stages) in listOf("full" to fullStages,"trial" to bandStages)) {
                fun stage(f: (OcrStageTimings)->Double)=stages.map(f).sorted()[(stages.size-1)/2]
                println("band_bench mode=$mode packP50Ms=${stage { it.packMs }} receiveP50Ms=${stage { it.receiveMs }} " +
                    "convertP50Ms=${stage { it.convertMs }} scaleP50Ms=${stage { it.scaleMs }} recognizeP50Ms=${stage { it.recognizeMs }}")
            }
            println("band_bench cases=$cases unsafe=$unsafe warmBands=$warmBands fullP50Ms=${p50(fullTimes)} " +
                "trialP50Ms=${p50(trialTimes)} warmP50Ms=${p50(warmTimes)}")
        }
    }
}
