package com.curtaintranslator.desktop.qa

import com.curtaintranslator.desktop.capture.*
import java.awt.Color
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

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
        native.recognizeFrame(a, lang)
        val optimized = IncrementalOcr(native::recognizeFrame)
        var refTotal = 0L
        var optTotal = 0L
        var drift = 0
        for ((i, frame) in frames.withIndex()) {
            val start = System.nanoTime()
            val reference = native.recognizeFrame(frame, lang)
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
