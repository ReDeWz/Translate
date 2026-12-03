package com.curtaintranslator.desktop.qa

import com.curtaintranslator.desktop.capture.WindowsOcrEngine
import com.curtaintranslator.desktop.capture.ocrFixtureFrame
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import kotlinx.coroutines.runBlocking
import java.util.Locale
import kotlin.math.ceil

/**
 * Paired timing of the adaptive OCR scale (with upscaled regions) against a fixed scale, frame by frame
 * on the benchReading corpus: both engines read the same frame back to back, so machine load hits both.
 * Arguments: [fixed-scale, default 1.5 = the pre-v3 policy] [seed]. Timing only; benchReading scores recall.
 */
fun main(args: Array<String>) {
    check(Win32OverlayBridge.isWindows()) { "Windows OCR only" }
    val fixed = args.getOrNull(0)?.toDouble() ?: 1.5
    val seed = args.getOrNull(1)?.toLong() ?: BenchCorpus.DEFAULT_SEED
    val families = BenchCorpus.installedFamilies
    val times = linkedMapOf<String, Pair<MutableList<Double>, MutableList<Double>>>()
    WindowsOcrEngine().use { adaptive ->
        WindowsOcrEngine().use { reference ->
            for ((index, page) in BenchCorpus.pages.withIndex()) {
                val document = BenchCorpus.render(page, seed + index, families)
                var offset = 0
                for ((step, dy) in BenchCorpus.scrollSteps.withIndex()) {
                    offset += dy
                    val frame = ocrFixtureFrame(document.viewport(offset, dy).image, 1f / page.dpi, 1f / page.dpi)
                    if (index == 0 && step == 0) repeat(5) {
                        runBlocking { adaptive.recognizeFrame(frame, page.language) }
                        runBlocking { reference.recognizeFrameMeasured(frame, page.language, fixedScale = fixed) }
                    }
                    // Alternate the order so neither engine always runs second.
                    fun timed(block: () -> Unit): Double {
                        val start = System.nanoTime()
                        block()
                        return (System.nanoTime() - start) / 1_000_000.0
                    }
                    val a = { runBlocking { adaptive.recognizeFrame(frame, page.language) }; Unit }
                    val r = { runBlocking { reference.recognizeFrameMeasured(frame, page.language, fixedScale = fixed) }; Unit }
                    val (adaptiveMs, referenceMs) = if ((index + step) % 2 == 0) timed(a) to timed(r)
                        else timed(r).let { ref -> timed(a) to ref }
                    for (key in listOf("all", page.layout.name.lowercase(Locale.ROOT))) {
                        val (x, y) = times.getOrPut(key) { mutableListOf<Double>() to mutableListOf() }
                        x += adaptiveMs
                        y += referenceMs
                    }
                }
            }
        }
    }
    fun p(values: List<Double>, q: Double) = values.sorted()[ceil(values.size * q).toInt() - 1]
    for ((key, pair) in times) {
        val (a, r) = pair
        val ratios = a.indices.map { a[it] / r[it] }
        println(String.format(Locale.ROOT,
            "scale_policy layout=%s frames=%d adaptiveP50=%.1f adaptiveP95=%.1f fixed%.1fP50=%.1f fixed%.1fP95=%.1f ratioP50=%.3f",
            key, a.size, p(a, 0.5), p(a, 0.95), fixed, p(r, 0.5), fixed, p(r, 0.95), p(ratios, 0.5)))
    }
}
