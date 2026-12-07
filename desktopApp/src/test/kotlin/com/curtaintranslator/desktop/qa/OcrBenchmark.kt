package com.curtaintranslator.desktop.qa

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.ceil
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.Assume.assumeTrue

class OcrBenchmarkPercentileTest {
    @Test
    fun usesNearestRankForP50AndP95WithUnsortedSamples() {
        val samples = (20 downTo 1).map(Int::toDouble)
        assertEquals(10.0, nearestRank(samples, 0.50))
        assertEquals(19.0, nearestRank(samples, 0.95))
    }
}

/** Opt in with CURTAIN_OCR_BENCH=1 and run this test with Gradle --info to see stdout. */
class OcrBenchmark {
    @Test
    fun reportSynthetic1440pStagePercentiles() = runBlocking {
        assumeTrue("opt in with CURTAIN_OCR_BENCH=1 on Windows", System.getenv("CURTAIN_OCR_BENCH") == "1" && Win32OverlayBridge.isWindows())
        val image = BufferedImage(2560, 1440, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g.color = Color.WHITE
            g.fillRect(0, 0, image.width, image.height)
            g.color = Color(22, 35, 54)
            g.font = Font("Segoe UI", Font.PLAIN, 24)
            for (y in 76 until image.height - 40 step 44) {
                for (x in listOf(64, 896, 1728)) {
                    g.drawString("The reading curtain follows the text on this page.", x, y)
                }
            }
        } finally { g.dispose() }
        val frame = ocrFixtureFrame(image)
        for (protocol in listOf(3, 4)) for (scale in listOf(1.0, 1.5)) WindowsOcrEngine().use { engine ->
            val samples = linkedMapOf<String, MutableList<Double>>()
            val wordCounts = sortedSetOf<Int>()
            suspend fun sample() = engine.recognizeFrameMeasured(frame, "en", forcePipe = protocol == 3, fixedScale = scale)
            repeat(5) { sample() }
            repeat(30) {
                val start = System.nanoTime()
                val (result, timing) = sample()
                val total = (System.nanoTime() - start) / 1_000_000.0
                check(result.blocks.isNotEmpty()) { "Synthetic OCR frame returned no words" }
                check(timing.transportProtocol == protocol) { "Requested OCR transport was unavailable" }
                check(scale != 1.0 || timing.scaleMs == 0.0) { "Helper did not skip scaling" }
                wordCounts += result.blocks.sumOf { block -> block.lines.sumOf { it.size } }
                for ((stage, ms) in listOf(
                    "pack" to timing.packMs,
                    "receive" to timing.receiveMs,
                    "convert" to timing.convertMs,
                    "scale" to timing.scaleMs,
                    "recognize" to timing.recognizeMs,
                    "total" to total,
                )) samples.getOrPut(stage) { ArrayList() }.add(ms)
            }
            val label = "ocr_bench protocol=$protocol scale=$scale"
            println("$label width=2560 height=1440 wordCounts=${wordCounts.joinToString(",")}")
            for ((stage, values) in samples) {
                println(String.format(Locale.ROOT, "$label stage=%s n=%d p50Ms=%.3f p95Ms=%.3f",
                    stage, values.size, nearestRank(values, 0.50), nearestRank(values, 0.95)))
            }
        }
    }
}

private fun nearestRank(values: List<Double>, percentile: Double): Double =
    values.sorted()[ceil(values.size * percentile).toInt() - 1]

/** Reference: same pixels and warm native worker; no network or rendered/recognized text in the log. */
internal suspend fun benchmarkOcr(lang: String, page: File, other: File) {
    val monitor = MonitorEnumerator.listMonitors().first()
    fun frame(image: BufferedImage, label: String): CapturedFrame {
        val rgb = BufferedImage(image.width, image.height+100, BufferedImage.TYPE_INT_RGB)
        val g = rgb.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0,0,rgb.width,rgb.height)
            g.drawImage(image,0,0,null)
            g.color = Color.BLACK
            g.font = Font("Segoe UI", Font.PLAIN, 24)
            g.drawString(label, 64, image.height+65)
        } finally { g.dispose() }
        return CapturedFrame(rgb, monitor, 1f, 1f)
    }
    val img = ImageIO.read(page)
    val a = frame(img, "Morning reader")
    val b = frame(img, "Evening reader")
    val c = frame(ImageIO.read(other), "Next page")
    val frames = listOf(a, frame(img, "Morning reader"), b, frame(img, "Evening reader"), a, c)
    fun words(r: OcrScanResult) = r.blocks.flatMap { it.lines.flatten() }.groupingBy { it }.eachCount()
    WindowsOcrEngine().use { native ->
        // Isolate incremental reuse from adaptive history: both paths need the same reference scale.
        suspend fun referenceFrame(frame: CapturedFrame, language: String) =
            native.recognizeFrameMeasured(frame, language, fixedScale = defaultOcrScale(frame.image.width)).first
        referenceFrame(a, lang)
        val optimized = IncrementalOcr(::referenceFrame)
        var refTotal = 0L
        var optTotal = 0L
        var drift = 0
        for ((i, frame) in frames.withIndex()) {
            val start = System.nanoTime()
            val reference = referenceFrame(frame, lang)
            val mid = System.nanoTime()
            val result = optimized.scan(frame, lang)
            val end = System.nanoTime()
            val ref = words(reference); val got = words(result)
            val missing = ref.entries.sumOf { (word,n) -> (n - (got[word] ?: 0)).coerceAtLeast(0) }
            val extra = got.entries.sumOf { (word,n) -> (n - (ref[word] ?: 0)).coerceAtLeast(0) }
            if (missing + extra > 0) {
                for (word in ref.keys.filter { it !in got }.take(6)) {
                    val nearest = got.keys.filter { it.text == word.text }.minByOrNull { kotlin.math.abs(it.bounds.top-word.bounds.top) + kotlin.math.abs(it.bounds.left-word.bounds.left) }
                    println("geometry frame=$i reference=${word.bounds} sameWordNearest=${nearest?.bounds} inTestStrip=${word.bounds.top >= img.height}")
                }
            }
            drift += missing + extra
            refTotal += mid-start; optTotal += end-mid
            println("bench frame=$i mode=${result.mode} refMs=${(mid-start)/1_000_000} optMs=${(end-mid)/1_000_000} refWords=${ref.values.sum()} missing=$missing extra=$extra")
        }
        println("bench frames=${frames.size} fullTotalMs=${refTotal/1_000_000} incrementalTotalMs=${optTotal/1_000_000} drift=$drift active=${native.activeLanguage} network=off")
        check(drift == 0) { "OCR differences from full reference; inspect before accepting performance result." }
    }
}
