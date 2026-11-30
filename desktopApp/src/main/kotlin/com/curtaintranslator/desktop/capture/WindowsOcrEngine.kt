package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.shared.model.BoundingBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class OcrScanResult(
    val blocks: List<OcrTextBlock>,
    val ocrLatencyMs: Long,
    val mode: String = "full",
)

/**
 * Persistent stdio bridge to the native `win-ocr-helper.exe` (Windows.Media.Ocr.OcrEngine).
 * Keeps the WinRT OCR engine warm in memory across frames (~30-70ms per full-screen scan),
 * recovers automatically once on worker crash, and shuts down cleanly under lock.
 */
class WindowsOcrEngine(
    private val helperOverride: File? = null,
) : Closeable {

    private val processLock = Any()
    private val closed = AtomicBoolean(false)

    @Volatile
    private var process: Process? = null
    @Volatile
    private var writer: BufferedOutputStream? = null
    @Volatile
    private var reader: BufferedReader? = null

    @Volatile
    var availableLanguages: List<String> = emptyList()
        private set
    @Volatile
    var activeLanguage: String = ""
        private set

    private var requestedHint: String? = null

    suspend fun recognizeFrame(frame: CapturedFrame, source: String): OcrScanResult = withContext(Dispatchers.IO) {
        synchronized(processLock) {
            check(!closed.get()) { "WindowsOcrEngine is closed" }
            val responseLine = sendCommandWithRetryLocked("FRAME:${DesktopScreenCapture.bmpSize(frame.image)}", source) {
                DesktopScreenCapture.writeFastBmp(frame.image, it)
            }
            parseOcrResponse(responseLine, frame.captureToLogicalX, frame.captureToLogicalY)
        }
    }

    suspend fun recognizeFile(imageFile: File, scaleX: Float = 1f, scaleY: Float = 1f, source: String? = null): OcrScanResult =
        withContext(Dispatchers.IO) {
            synchronized(processLock) {
                check(!closed.get()) { "WindowsOcrEngine is closed" }
                val responseLine = sendCommandWithRetryLocked(imageFile.absolutePath, source)
                parseOcrResponse(responseLine, scaleX, scaleY)
            }
        }

    private fun sendCommandWithRetryLocked(command: String, source: String? = null, body: ((BufferedOutputStream) -> Unit)? = null): String {
        var lastError: Throwable? = null
        repeat(2) { attempt ->
            try {
                ensureStartedLocked()
                if (source != null && source != requestedHint) {
                    val result = SimpleJson.parseObject(sendSingleCommandLocked("LANG:$source"))
                    check(result["ok"] == true) { "No se pudo configurar OCR" }
                    activeLanguage = result["active"] as? String ?: ""
                    requestedHint = source
                    ReadingLog.event("event=ocr_language requested=$source active=$activeLanguage")
                }
                return sendSingleCommandLocked(command, body)
            } catch (e: IOException) {
                ReadingLog.error("ocr_worker_io", e)
                lastError = e
                shutdownLocked()
                if (closed.get() || attempt == 1) throw e
            }
        }
        throw lastError ?: IOException("Windows OCR worker failed")
    }

    private fun ensureStartedLocked() {
        val current = process
        if (current != null && current.isAlive && writer != null && reader != null) return

        shutdownLocked()
        val exe = resolveHelperExecutable()
            ?: error("No se encontró win-ocr-helper.exe. Compila :desktopApp:compileWinOcrHelper.")

        val proc = ProcessBuilder(exe.absolutePath)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()

        val outWriter = BufferedOutputStream(proc.outputStream, 65536)
        val inReader = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8))

        val readyLine = inReader.readLine()
        if (readyLine == null) {
            proc.destroyForcibly()
            throw IOException("win-ocr-helper.exe terminó sin enviar handshake.")
        }
        val handshake = SimpleJson.parseObject(readyLine)
        if (handshake["ready"] != true) {
            val err = handshake["error"]?.toString() ?: "Error desconocido al iniciar Windows OCR"
            proc.destroyForcibly()
            error(err)
        }

        if ((handshake["protocol"] as? Number)?.toInt() != 2) {
            proc.destroyForcibly()
            error("El ejecutable OCR no coincide con la aplicación. Recompila :desktopApp:stageRuntime y vuelve a abrirla.")
        }
        activeLanguage = handshake["active"] as? String ?: ""
        @Suppress("UNCHECKED_CAST")
        availableLanguages = (handshake["languages"] as? List<Any?>)?.mapNotNull { it as? String } ?: emptyList()

        process = proc
        writer = outWriter
        reader = inReader
    }

    private fun sendSingleCommandLocked(command: String, body: ((BufferedOutputStream) -> Unit)? = null): String {
        val w = writer ?: throw IOException("OCR writer not initialized")
        val r = reader ?: throw IOException("OCR reader not initialized")
        w.write((command + "\n").toByteArray(StandardCharsets.UTF_8))
        body?.invoke(w)
        w.flush()
        return r.readLine() ?: throw IOException("El worker nativo de Windows OCR se cerró inesperadamente.")
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseOcrResponse(jsonLine: String, scaleX: Float, scaleY: Float): OcrScanResult {
        val root = SimpleJson.parseObject(jsonLine)
        if (root["ok"] != true) {
            throw IOException("El OCR de Windows no pudo leer el fotograma")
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
        requestedHint = null
        val proc = process
        runCatching {
            writer?.apply {
                write("QUIT\n".toByteArray(StandardCharsets.UTF_8))
                flush()
                close()
            }
        }
        runCatching { reader?.close() }
        if (proc != null) {
            val exitedCleanly = runCatching { proc.waitFor(200, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!exitedCleanly) {
                runCatching { proc.destroyForcibly() }
            }
        }
        writer = null
        reader = null
        process = null
    }

    override fun close() {
        closed.set(true)
        synchronized(processLock) {
            shutdownLocked()
        }
    }
}
