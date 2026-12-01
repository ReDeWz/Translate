package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.shared.model.BoundingBox
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock

data class OcrScanResult(
    val blocks: List<OcrTextBlock>,
    val ocrLatencyMs: Long,
    val mode: String = "full",
)

internal data class OcrStageTimings(
    val packMs: Double,
    val receiveMs: Double,
    val convertMs: Double,
    val scaleMs: Double,
    val recognizeMs: Double,
)

/**
 * Persistent stdio bridge to the native `win-ocr-helper.exe` (Windows.Media.Ocr.OcrEngine).
 * Requests share one deadline across queueing, startup, language selection and pipe I/O.
 * Shutdown never joins the I/O thread or touches its buffered streams.
 */
class WindowsOcrEngine internal constructor(
    private val helperOverride: File?,
    private val requestTimeoutMs: Long,
    private val setPriority: (Process, Int) -> Boolean,
    private val startProcess: (() -> Process)?,
) : Closeable {
    constructor(helperOverride: File? = null) : this(helperOverride, 5000, ::setWindowsOcrPriority, null)

    internal constructor(helperOverride: File?, requestTimeoutMs: Long, startProcess: (() -> Process)?) :
        this(helperOverride, requestTimeoutMs, if (startProcess == null) ::setWindowsOcrPriority else { _, _ -> true },
            startProcess)

    private val requestLock = ReentrantLock()
    private val stateLock = Any()
    @Volatile
    private var closed = false
    private var worker: Worker? = null
    private var pending: FutureTask<*>? = null

    @Volatile
    var availableLanguages: List<String> = emptyList()
        private set
    @Volatile
    var activeLanguage: String = ""
        private set

    suspend fun recognizeFrame(frame: CapturedFrame, source: String): OcrScanResult =
        recognizeFrameMeasured(frame, source).first

    internal suspend fun recognizeFrameMeasured(frame: CapturedFrame, source: String): Pair<OcrScanResult, OcrStageTimings> =
        withContext(Dispatchers.IO) {
            val (line, packMs) = request(source) {
                val start = System.nanoTime()
                val header = frameBuffer.pack(frame.image)
                val packMs = (System.nanoTime() - start) / 1_000_000.0
                send(header, frameBuffer) to packMs
            }
            val root = SimpleJson.parseObject(line)
            val result = parseOcrResponse(root, frame.captureToLogicalX, frame.captureToLogicalY)
            fun stageMs(key: String) = (root[key] as? Number)?.toDouble()
                ?: throw IOException("Windows OCR response is missing $key")
            val timing = OcrStageTimings(packMs, stageMs("receiveMs"), stageMs("convertMs"), stageMs("scaleMs"), stageMs("recognizeMs"))
            ReadingLog.event(
                "event=ocr_stages packMs=${timing.packMs} receiveMs=${timing.receiveMs} convertMs=${timing.convertMs} " +
                    "scaleMs=${timing.scaleMs} recognizeMs=${timing.recognizeMs}"
            )
            result to timing
        }

    suspend fun recognizeFile(imageFile: File, scaleX: Float = 1f, scaleY: Float = 1f, source: String? = null): OcrScanResult =
        withContext(Dispatchers.IO) {
            val line = request(source) { send(imageFile.absolutePath) }
            parseOcrResponse(SimpleJson.parseObject(line), scaleX, scaleY)
        }

    private fun timeout() = SocketTimeoutException("Windows OCR request exceeded ${requestTimeoutMs} ms")

    private fun <T> request(source: String?, operation: Worker.() -> T): T {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestTimeoutMs)
        check(!closed) { "WindowsOcrEngine is closed" }
        if (!requestLock.tryLock(requestTimeoutMs, TimeUnit.MILLISECONDS)) throw timeout()
        try {
            for (attempt in 0..1) {
                if (deadline - System.nanoTime() <= 0) throw timeout()
                val (current, task) = synchronized(stateLock) {
                    check(!closed) { "WindowsOcrEngine is closed" }
                    val current = worker ?: Worker().also { worker = it }
                    val task = FutureTask {
                        current.ensureStarted()
                        current.selectLanguage(source)
                        current.operation()
                    }
                    pending = task
                    current to task
                }
                io.execute(task)
                try {
                    return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                } catch (_: TimeoutException) {
                    val failure = timeout()
                    retire(current)
                    ReadingLog.error("ocr_worker_timeout", failure)
                    throw failure // The next request starts fresh; retries do not extend the deadline.
                } catch (_: CancellationException) {
                    throw IllegalStateException("WindowsOcrEngine is closed")
                } catch (e: InterruptedException) {
                    retire(current)
                    throw e
                } catch (e: ExecutionException) {
                    retire(current)
                    check(!closed) { "WindowsOcrEngine is closed" }
                    val cause = e.cause ?: e
                    if (cause !is IOException) throw cause
                    ReadingLog.error("ocr_worker_io", cause)
                    if (attempt == 1) throw cause
                } finally {
                    synchronized(stateLock) { if (pending === task) pending = null }
                }
            }
            error("Unreachable Windows OCR retry state")
        } finally {
            requestLock.unlock()
        }
    }

    private inner class Worker {
        // Published under stateLock immediately after launch, before the blocking handshake.
        var process: Process? = null
            private set
        val frameBuffer = OcrFrameBuffer()
        private lateinit var writer: BufferedOutputStream
        private lateinit var reader: BufferedReader
        private var requestedHint: String? = null

        fun ensureStarted() {
            process?.let {
                if (it.isAlive) return
                throw IOException("Windows OCR helper exited unexpectedly")
            }
            val proc = startProcess?.invoke() ?: launchHelper()
            val attached = synchronized(stateLock) {
                if (worker !== this) false
                else {
                    process = proc
                    true
                }
            }
            if (!attached) {
                kill(proc)
                error("Windows OCR request is no longer active")
            }
            // Attach first so close/timeout can retire the helper even during a priority request.
            requestPriority(proc)
            writer = BufferedOutputStream(proc.outputStream, 65536)
            reader = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8))

            val ready = reader.readLine() ?: throw IOException("Windows OCR helper exited before its greeting")
            val handshake = SimpleJson.parseObject(ready)
            check(handshake["ready"] == true) { handshake["error"] as? String ?: "Windows OCR failed to start" }
            val version = handshake["protocol"]
            check((version as? Number)?.toDouble() == PROTOCOL_VERSION.toDouble()) {
                "Windows OCR helper protocol mismatch: expected $PROTOCOL_VERSION, got ${version ?: "missing"}. " +
                    "Rebuild :desktopApp:stageRuntime and relaunch."
            }
            synchronized(stateLock) {
                if (worker === this) {
                    activeLanguage = handshake["active"] as? String ?: ""
                    availableLanguages = (handshake["languages"] as? List<*>)?.filterIsInstance<String>().orEmpty()
                }
            }
        }

        fun selectLanguage(source: String?) {
            if (source == null || source == requestedHint) return
            val result = SimpleJson.parseObject(send("LANG:$source"))
            check(result["ok"] == true) { "No se pudo configurar OCR" }
            val active = result["active"] as? String ?: ""
            requestedHint = source
            synchronized(stateLock) { if (worker === this) activeLanguage = active }
            ReadingLog.event("event=ocr_language requested=$source active=$active")
        }

        fun send(command: String, body: OcrFrameBuffer? = null): String {
            writer.write((command + "\n").toByteArray(StandardCharsets.UTF_8))
            body?.writeTo(writer)
            writer.flush()
            return reader.readLine() ?: throw IOException("Windows OCR helper exited unexpectedly")
        }
    }

    private fun requestPriority(process: Process) {
        val applied = try {
            setPriority(process, ABOVE_NORMAL_PRIORITY_CLASS)
        } catch (_: RuntimeException) {
            false
        } catch (_: LinkageError) {
            false
        }
        if (!applied) ReadingLog.event("event=ocr_priority requested=above_normal applied=false")
    }

    private fun launchHelper(): Process {
        val exe = resolveHelperExecutable()
            ?: error("No se encontró win-ocr-helper.exe. Compila :desktopApp:compileWinOcrHelper.")
        return ProcessBuilder(exe.absolutePath).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseOcrResponse(root: Map<String, Any?>, scaleX: Float, scaleY: Float): OcrScanResult {
        if (root["ok"] != true) {
            val helperType = (root["errorType"] as? String)
                ?.takeIf { it.length in 1..80 && it.all { c -> c.isLetterOrDigit() || c == '_' } }
                ?: "Unknown"
            // Helper messages can include paths or other private data: log only the exception type.
            ReadingLog.event("event=ocr_helper_error type=$helperType")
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

    private fun retire(expected: Worker) {
        val proc = synchronized(stateLock) {
            if (worker !== expected) return
            detachLocked()
        }
        kill(proc)
    }

    private fun detachLocked(): Process? {
        pending?.cancel(true)
        pending = null
        return worker?.process.also { worker = null }
    }

    private fun kill(proc: Process?) {
        if (proc != null) io.execute {
            runCatching {
                proc.destroyForcibly()
                // Raw pipe handles are retired off-thread, after asking the OS to stop the helper.
                runCatching { proc.inputStream.close() }
                runCatching { proc.outputStream.close() }
            }.onFailure { ReadingLog.error("ocr_worker_kill", it) }
        }
    }

    override fun close() {
        val proc = synchronized(stateLock) {
            closed = true
            detachLocked()
        }
        kill(proc)
    }

    private companion object {
        const val ABOVE_NORMAL_PRIORITY_CLASS = 0x00008000
        const val PROTOCOL_VERSION = 3
        val io = Executors.newCachedThreadPool { task ->
            Thread(task, "windows-ocr-io").apply { isDaemon = true }
        }
    }
}

private const val PROCESS_SET_INFORMATION = 0x0200

private fun setWindowsOcrPriority(process: Process, priority: Int): Boolean {
    if (!Platform.isWindows()) return true
    val pid = process.pid()
    if (pid !in 1L..0xffffffffL) return false
    val kernel = OcrKernel32.instance
    val handle = kernel.OpenProcess(PROCESS_SET_INFORMATION, false, pid.toInt()) ?: return false
    return try {
        kernel.SetPriorityClass(handle, priority)
    } finally {
        kernel.CloseHandle(handle)
    }
}

internal interface OcrKernel32 : StdCallLibrary {
    fun OpenProcess(access: Int, inheritHandle: Boolean, pid: Int): Pointer?
    fun SetPriorityClass(process: Pointer, priority: Int): Boolean
    fun CloseHandle(handle: Pointer): Boolean

    companion object {
        val instance by lazy { Native.load("kernel32", OcrKernel32::class.java) }
    }
}
