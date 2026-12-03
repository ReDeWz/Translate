package com.curtaintranslator.desktop.qa

import com.curtaintranslator.desktop.capture.OcrFrameBuffer
import com.curtaintranslator.desktop.capture.OcrFrameLayout
import com.curtaintranslator.desktop.capture.WindowsOcrEngine
import com.curtaintranslator.desktop.capture.createOcrMapping
import com.curtaintranslator.desktop.capture.ocrFixtureFrame
import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import kotlinx.coroutines.runBlocking
import java.awt.Color
import java.awt.Font
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.file.Files
import java.util.Locale
import kotlin.test.Test

/**
 * Session-start reproduction with the real helper: a fresh process per run, language `es`, and a
 * 2560x1440 first frame. Opt in with CURTAIN_OCR_BENCH=1; no network, no desktop capture.
 */
class OcrColdStartBench {
    @Test
    fun reportFreshHelperStepTimings() {
        if (System.getenv("CURTAIN_OCR_BENCH") != "1" || !Win32OverlayBridge.isWindows()) return
        coldStartReport(runs = 2).forEach(::println)
        val held = heldStartReport(holdMs = 1500, deadlineMs = 1000).onEach(::println)
        // A launch slower than the frame deadline must still yield the first frame, with one helper.
        for (line in held) {
            kotlin.test.assertContains(line, " timeouts=0 launches=1 ")
            kotlin.test.assertFalse(line.endsWith("firstFrameMs=-1.0"), line)
        }
    }
}

fun main(args: Array<String>) {
    check(Win32OverlayBridge.isWindows()) { "Windows OCR only" }
    if (args.firstOrNull() == "held") {
        heldStartReport(holdMs = args.getOrNull(1)?.toLong() ?: 1500, deadlineMs = args.getOrNull(2)?.toLong() ?: 1000)
            .forEach(::emit)
        return
    }
    if (args.firstOrNull() == "hook") {
        // Session start order of the app: the scroll-intent hook is installed, then the first frame.
        val hook = com.curtaintranslator.desktop.win32.ScrollIntentHook()
        hook.start()
        try {
            WindowsOcrEngine().use { engine ->
                repeat(2) { run ->
                    val start = System.nanoTime()
                    val outcome = runCatching { runBlocking { engine.recognizeFrame(ocrFixtureFrame(coldStartFrame()), "es") } }
                    emit(String.format(Locale.ROOT, "cold_start hook run=%d ms=%.1f ok=%s", run,
                        (System.nanoTime() - start) / 1_000_000.0, outcome.exceptionOrNull()?.javaClass?.simpleName ?: "true"))
                }
            }
        } finally { hook.close() }
        return
    }
    coldStartReport(runs = 3).forEach(::emit)
}

/** javaw has no stdout: `-Dcurtain.cold.out=<file>` appends the report lines there instead. */
private fun emit(line: String) {
    val out = System.getProperty("curtain.cold.out")
    if (out == null) println(line) else File(out).appendText(line + "\n")
}

internal fun coldStartFrame(): BufferedImage {
    val image = BufferedImage(2560, 1440, BufferedImage.TYPE_INT_RGB)
    val g = image.createGraphics()
    try {
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        g.color = Color(246, 242, 231)
        g.fillRect(0, 0, image.width, image.height)
        g.color = Color(30, 34, 40)
        g.font = Font("Segoe UI", Font.PLAIN, 18)
        for (y in 60 until image.height - 30 step 30) {
            g.drawString("La cortina de lectura sigue el texto de esta página mientras desplazamos.", 80, y)
            g.drawString("Los resultados aparecen junto al original sin esperar a la traducción.", 1320, y)
        }
        g.font = Font("Segoe UI", Font.PLAIN, 12)
        for (y in 40 until image.height step 240) g.drawString("12:45 · 3 respuestas", 2380, y)
    } finally { g.dispose() }
    return image
}

private fun helperExe(): File = File(System.getProperty("curtain.ocr.helper")
    ?: WindowsOcrEngine().use { checkNotNull(it.resolveHelperExecutable()) }.absolutePath)

/** Raw protocol steps of one fresh helper; times are wall-clock milliseconds on the caller side. */
internal fun rawColdStart(exe: File, frame: BufferedImage, protocol: Int, scale: Double): String {
    fun ms(start: Long) = (System.nanoTime() - start) / 1_000_000.0
    val steps = linkedMapOf<String, Double>()
    var t = System.nanoTime()
    val process = ProcessBuilder(exe.absolutePath).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    steps["spawn"] = ms(t)
    val writer = BufferedOutputStream(process.outputStream, 65536)
    val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
    fun send(line: String, body: OcrFrameBuffer? = null): Map<String, Any?> {
        writer.write((line + "\n").toByteArray())
        body?.writeTo(writer)
        writer.flush()
        return SimpleJson.parseObject(checkNotNull(reader.readLine()))
    }
    try {
        t = System.nanoTime()
        val hello = SimpleJson.parseObject(checkNotNull(reader.readLine()))
        steps["handshake"] = ms(t)
        t = System.nanoTime()
        val lang = send("LANG:es")
        steps["lang"] = ms(t)
        val layout = OcrFrameLayout(frame.width, frame.height)
        val packer = OcrFrameBuffer()
        val replies = ArrayList<Map<String, Any?>>()
        createOcrMapping(layout.count).use { view ->
            repeat(2) { index ->
                t = System.nanoTime()
                val header = if (protocol == 4) {
                    packer.pack(frame, view.buffer)
                    layout.mappedHeader(scale, view.name)
                } else {
                    packer.packPipe(frame, layout, legacyAlpha = false)
                    layout.pipeHeader(scale)
                }
                steps["pack${index + 1}"] = ms(t)
                t = System.nanoTime()
                val reply = if (protocol == 4) send(header) else send(header, packer)
                steps["frame${index + 1}"] = ms(t)
                check(reply["ok"] == true) { "frame failed: ${reply["errorType"] ?: reply["mapUnavailable"]}" }
                replies += reply
            }
        }
        val first = replies.first()
        fun stage(key: String) = (first[key] as? Number)?.toDouble() ?: -1.0
        val words = (first["lines"] as List<*>).sumOf { ((it as Map<*, *>)["words"] as List<*>).size }
        return String.format(Locale.ROOT,
            "cold_start raw protocol=%d scale=%.1f %s helper1Convert=%.1f helper1Scale=%.1f helper1Recognize=%.1f " +
                "words=%d defaultLang=%s active=%s",
            protocol, scale, steps.entries.joinToString(" ") { (k, v) -> String.format(Locale.ROOT, "%s=%.1f", k, v) },
            stage("convertMs"), stage("scaleMs"), stage("recognizeMs"), words, hello["active"], lang["active"])
    } finally {
        // Wait for the exit, so the copied executable can be deleted afterwards.
        process.destroyForcibly().waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
    }
}

/**
 * The live failure, scaled down: the helper launch is held longer than the frame deadline (an antivirus
 * first-execution check or a cold system at session start). Up to four frames are requested in a row, as
 * the scan loop does; the line says how many attempts timed out before the first recognized frame.
 */
internal fun heldStartReport(holdMs: Long, deadlineMs: Long): List<String> = buildList {
    val exe = helperExe()
    val frame = ocrFixtureFrame(coldStartFrame())
    for (protocol in listOf(4, 3)) for (scale in listOf(1.5, 2.0)) {
        val launches = java.util.concurrent.atomic.AtomicInteger()
        WindowsOcrEngine(null, deadlineMs) {
            launches.incrementAndGet()
            Thread.sleep(holdMs)
            ProcessBuilder(exe.absolutePath).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        }.use { engine ->
            val begin = System.nanoTime()
            var timeouts = 0
            var firstFrameMs = -1.0
            for (attempt in 1..4) {
                val outcome = runCatching {
                    runBlocking { engine.recognizeFrameMeasured(frame, "es", forcePipe = protocol == 3, fixedScale = scale) }
                }
                if (outcome.isSuccess) {
                    firstFrameMs = (System.nanoTime() - begin) / 1_000_000.0
                    break
                }
                if (outcome.exceptionOrNull() is java.net.SocketTimeoutException) timeouts++
            }
            add(String.format(Locale.ROOT,
                "cold_start held holdMs=%d deadlineMs=%d protocol=%d scale=%.1f timeouts=%d launches=%d firstFrameMs=%.1f",
                holdMs, deadlineMs, protocol, scale, timeouts, launches.get(), firstFrameMs))
        }
    }
}

internal fun coldStartReport(runs: Int): List<String> = buildList {
    val exe = helperExe()
    val image = coldStartFrame()
    // A copy at a never-executed path reproduces the launcher, which runs a temp copy of the runtime.
    val dir = Files.createTempDirectory("curtain-ocr-cold").toFile()
    try {
        val copy = File(dir, "win-ocr-helper.exe")
        exe.copyTo(copy)
        add("cold_start note=first-launch-of-fresh-copy " + rawColdStart(copy, image, 4, 1.5).removePrefix("cold_start "))
        for (run in 1..runs) for (protocol in listOf(4, 3)) for (scale in listOf(1.5, 2.0)) {
            add(rawColdStart(exe, image, protocol, scale) + " run=$run")
        }
        // The production path: a new engine, first frame, adaptive scale (no history -> width default).
        for (run in 1..runs) WindowsOcrEngine(exe).use { engine ->
            val start = System.nanoTime()
            val (result, timing) = runBlocking { engine.recognizeFrameMeasured(ocrFixtureFrame(image), "es") }
            val total = (System.nanoTime() - start) / 1_000_000.0
            val second = System.nanoTime()
            runBlocking { engine.recognizeFrameMeasured(ocrFixtureFrame(image), "es") }
            add(String.format(Locale.ROOT,
                "cold_start engine run=%d firstMs=%.1f secondMs=%.1f recognize=%.1f scale=%.1f protocol=%d blocks=%d",
                run, total, (System.nanoTime() - second) / 1_000_000.0, timing.recognizeMs, timing.scaleMs,
                timing.transportProtocol, result.blocks.size))
        }
    } finally {
        dir.deleteRecursively()
    }
}
