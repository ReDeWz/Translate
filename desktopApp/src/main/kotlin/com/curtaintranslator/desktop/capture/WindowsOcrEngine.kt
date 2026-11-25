package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.shared.model.BoundingBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets

data class OcrScanResult(
    val blocks: List<OcrTextBlock>,
    val ocrLatencyMs: Long,
)

/**
 * Persistent stdio bridge to the native `win-ocr-helper.exe` (Windows.Media.Ocr.OcrEngine).
 * Keeps the WinRT OCR engine warm in memory across frames (~30-70ms per full-screen scan).
 */
class WindowsOcrEngine(
    private val helperOverride: File? = null,
) : Closeable {

    private val mutex = Mutex()
    private var process: Process? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private var tempBmpFile: File? = null
    var availableLanguages: List<String> = emptyList()
        private set
    var activeLanguage: String = ""
        private set

    suspend fun recognizeFrame(frame: CapturedFrame): OcrScanResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            ensureStarted()
            val bmp = ensureTempBmpFile()
            DesktopScreenCapture.writeFastBmp(frame.image, bmp)
            val responseLine = sendCommandLocked(bmp.absolutePath)
            parseOcrResponse(responseLine, frame.captureToLogicalX, frame.captureToLogicalY)
        }
    }

    suspend fun recognizeFile(imageFile: File, scaleX: Float = 1f, scaleY: Float = 1f): OcrScanResult =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                ensureStarted()
                val responseLine = sendCommandLocked(imageFile.absolutePath)
                parseOcrResponse(responseLine, scaleX, scaleY)
            }
        }

    suspend fun setLanguageHint(langCode: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            runCatching {
                ensureStarted()
                val resp = sendCommandLocked("LANG:$langCode")
                val obj = SimpleJson.parseObject(resp)
                (obj["active"] as? String)?.let { activeLanguage = it }
            }
        }
    }

    private fun ensureStarted() {
        val current = process
        if (current != null && current.isAlive && writer != null && reader != null) return

        shutdownLocked()
        val exe = resolveHelperExecutable()
            ?: error("No se encontró win-ocr-helper.exe. Compila :desktopApp:compileWinOcrHelper.")

        val proc = ProcessBuilder(exe.absolutePath)
            .redirectErrorStream(false)
            .start()

        val outWriter = BufferedWriter(OutputStreamWriter(proc.outputStream, StandardCharsets.UTF_8))
        val inReader = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8))

        val readyLine = inReader.readLine()
            ?: error("win-ocr-helper.exe terminó sin enviar handshake.")
        val handshake = SimpleJson.parseObject(readyLine)
        if (handshake["ready"] != true) {
            val err = handshake["error"]?.toString() ?: "Error desconocido al iniciar Windows OCR"
            proc.destroyForcibly()
            error(err)
        }

        activeLanguage = handshake["active"] as? String ?: ""
        @Suppress("UNCHECKED_CAST")
        availableLanguages = (handshake["languages"] as? List<Any?>)?.mapNotNull { it as? String } ?: emptyList()

        process = proc
        writer = outWriter
        reader = inReader
    }

    private fun sendCommandLocked(command: String): String {
        val w = writer ?: error("OCR writer not initialized")
        val r = reader ?: error("OCR reader not initialized")
        w.write(command)
        w.newLine()
        w.flush()
        val line = r.readLine()
        if (line == null) {
            shutdownLocked()
            error("El worker nativo de Windows OCR se cerró inesperadamente.")
        }
        return line
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseOcrResponse(jsonLine: String, scaleX: Float, scaleY: Float): OcrScanResult {
        val root = SimpleJson.parseObject(jsonLine)
        if (root["ok"] != true) {
            return OcrScanResult(emptyList(), 0L)
        }
        val latencyMs = (root["ms"] as? Number)?.toLong() ?: 0L
        val rawLinesList = root["lines"] as? List<Any?> ?: emptyList()
        val parsedLines = ArrayList<OcrRawLine>(rawLinesList.size)

        for (lineObj in rawLinesList) {
            val lineMap = lineObj as? Map<String, Any?> ?: continue
            val wordObjs = lineMap["words"] as? List<Any?> ?: continue
            val words = ArrayList<OcrWord>(wordObjs.size)
            for (wordObj in wordObjs) {
                val wm = wordObj as? Map<String, Any?> ?: continue
                val text = (wm["text"] as? String)?.trim() ?: continue
                if (text.isEmpty()) continue
                val l = (wm["l"] as? Number)?.toFloat() ?: continue
                val t = (wm["t"] as? Number)?.toFloat() ?: continue
                val r = (wm["r"] as? Number)?.toFloat() ?: continue
                val b = (wm["b"] as? Number)?.toFloat() ?: continue
                words.add(OcrWord(BoundingBox(l, t, r, b), text))
            }
            if (words.isNotEmpty()) {
                parsedLines.add(OcrRawLine(words))
            }
        }

        val blocks = OcrLayoutGrouper.groupLines(parsedLines, scaleX = scaleX, scaleY = scaleY)
        return OcrScanResult(blocks = blocks, ocrLatencyMs = latencyMs)
    }

    private fun ensureTempBmpFile(): File {
        val existing = tempBmpFile
        if (existing != null && existing.parentFile?.exists() == true) return existing
        val dir = File(System.getProperty("java.io.tmpdir"), "curtain-translator")
        dir.mkdirs()
        return File(dir, "capture-frame-${ProcessHandle.current().pid()}.bmp").also {
            it.deleteOnExit()
            tempBmpFile = it
        }
    }

    private fun resolveHelperExecutable(): File? {
        helperOverride?.takeIf { it.isFile }?.let { return it }

        System.getProperty("curtain.ocr.helper")?.let { prop ->
            File(prop).takeIf { it.isFile }?.let { return it }
        }

        val codeLocation = runCatching {
            File(WindowsOcrEngine::class.java.protectionDomain.codeSource.location.toURI())
        }.getOrNull()

        val candidates = buildList {
            if (codeLocation != null) {
                val parent = if (codeLocation.isFile) codeLocation.parentFile else codeLocation
                add(File(parent, "win-ocr-helper.exe"))
                add(File(parent?.parentFile, "bin/win-ocr-helper.exe"))
                add(File(parent?.parentFile, "native/win-ocr-helper.exe"))
            }
            add(File("bin/win-ocr-helper.exe"))
            add(File("desktopApp/build/native/win-ocr-helper.exe"))
            add(File("build/native/win-ocr-helper.exe"))
        }
        return candidates.firstOrNull { it.isFile }
    }

    private fun shutdownLocked() {
        runCatching {
            writer?.apply {
                write("QUIT")
                newLine()
                flush()
                close()
            }
        }
        runCatching { reader?.close() }
        runCatching { process?.destroyForcibly() }
        writer = null
        reader = null
        process = null
    }

    override fun close() {
        shutdownLocked()
        runCatching { tempBmpFile?.delete() }
    }
}
