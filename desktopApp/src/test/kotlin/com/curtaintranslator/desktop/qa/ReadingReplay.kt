package com.curtaintranslator.desktop.qa

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.overlay.PatchReuse
import com.curtaintranslator.desktop.overlay.ReadingPatchBuilder
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO

/** Developer replay: local image files only. No Robot, provider, network or recognized text in stdout. */
fun main(args: Array<String>) = runBlocking {
    // Native OCR geometry on an attached image; deterministic replacement, no translation service.
    if (args.firstOrNull() == "--probe-ink") {
        require(args.size >= 5) { "--probe-ink <language> <image> <replacement> <x,y> [...]" }
        val img = ImageIO.read(File(args[2]))
        val frame = CapturedFrame(img, MonitorEnumerator.listMonitors().first(), 1f, 1f)
        val raw = WindowsOcrEngine().use { it.recognizeFrame(frame,args[1]).blocks }
        val parts = raw.flatMap { ReadingPatchBuilder.separateInks(img,it,1f,1f) }
        for (point in args.drop(4)) {
            val (x,y) = point.split(",").map(String::toInt)
            val block = parts.first { b -> b.lines.flatten().any { w -> x >= w.bounds.left && x <= w.bounds.right && y >= w.bounds.top && y <= w.bounds.bottom } }
            val patch = checkNotNull(ReadingPatchBuilder.build(img,block,args[3],1f,1f))
            println("probe=$point paintedInk=" + patch.lineInks.joinToString { "#%06X".format(it and 0xffffff) })
        }
        return@runBlocking
    }
    if (args.firstOrNull() == "--bench-ocr") {
        require(args.size == 4) { "--bench-ocr <source> <page.bmp> <different-page.bmp>" }
        benchmarkOcr(args[1], File(args[2]), File(args[3]))
        return@runBlocking
    }
    val formMode = args.firstOrNull() == "--form-preview"
    if (formMode) require(args.size == 5) { "--form-preview <origen> <destino> <entrada.bmp> <salida.png>" }
    require(args.size >= 2) { "Uso: <idioma OCR> <fotograma de origen.bmp> [otros fotogramas.bmp ...]" }
    val monitor = MonitorEnumerator.listMonitors().first()
    fun read(path: String): Probe {
        val image = requireNotNull(ImageIO.read(File(path))) { "Formato de imagen no reconocido" }
        return Probe(CapturedFrame(image, monitor, 1f, 1f), System.nanoTime())
    }
    val source = if (formMode) args[1] else args[0]
    val anchor = read(if (formMode) args[3] else args[1])
    val blocks = WindowsOcrEngine().use { engine ->
        // Exercise the same framed worker transport as a live scan, not a file-only shortcut.
        val scan = engine.recognizeFrame(anchor.frame, source)
        println("requested=$source active=${engine.activeLanguage} ocrMs=${scan.ocrLatencyMs} blocks=${scan.blocks.size}")
        scan.blocks
    }
    if (formMode) {
        val target = File(args[4])
        require(!target.exists()) { "Elige un PNG de salida que no exista" }
        val image = anchor.frame.image
        val out = java.awt.image.BufferedImage(image.width, image.height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val labels = com.curtaintranslator.desktop.translation.FormLabels.resolve(blocks, source, args[2])
        val g = out.createGraphics()
        var prepared = 0
        try {
            g.drawImage(image, 0, 0, null)
            for ((block, text) in labels) {
                if (text.equals(block.text, ignoreCase = true)) continue
                val patch = ReadingPatchBuilder.build(image, block, text, 1f, 1f, controlLabel = true) ?: continue
                g.drawImage(patch.pixels, patch.box.x, patch.box.y, null)
                prepared++
            }
        } finally { g.dispose() }
        check(ImageIO.write(out, "png", target))
        println("localLabels=${labels.size} painted=$prepared providerRequests=0")
        return@runBlocking
    }
    val cache = PatchReuse()
    fun layout() = blocks.mapNotNull {
        ReadingPatchBuilder.build(anchor.frame.image, it, "This is a reading sample.", 1f, 1f, cache)
    }
    val start = System.nanoTime()
    val scene = ReadingScene(anchor, layout())
    val warm = System.nanoTime()
    layout()
    println("prepared=${scene.patches.size} protected=${blocks.size-scene.patches.size} coldMs=${(warm-start)/1_000_000} " +
        "repeatMs=${(System.nanoTime()-warm)/1_000_000} renderHits=${cache.hits.get()}")
    args.drop(2).forEachIndexed { i, path ->
        val now = read(path)
        val t = System.nanoTime()
        val offsets = scene.positions(now)
        println("frame=${i+1} trackMs=${(System.nanoTime()-t)/1_000_000} " +
            "offsetsPx=${offsets.filterNotNull().distinct()} fixed=${offsets.count { it == 0 }} " +
            "moved=${offsets.count { it != null && it != 0 }} hidden=${offsets.count { it == null }}")
    }
}
