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
import java.awt.image.BufferedImage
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
    val transportProtocol: Int,
    /** Scale of the full-frame pass. */
    val scale: Double = 0.0,
    /** Small-text regions re-read at 2.0x after the full-frame pass, and that pass's wall time. */
    val regions: Int = 0,
    val regionMs: Double = 0.0,
)

private class OcrExchange(val reply: Map<String, Any?>, val mapped: Boolean, val packNs: Long)

internal data class OcrScaleChoice(val scale: Double, val readingPx: Float?)

internal fun defaultOcrScale(width: Int) = if (width <= 1400) 2.0 else 1.5

/** Heights belong to the last nonempty result, before logical/DPI scaling or layout grouping.
 * Reading text decides: the lower quartile of line heights weighted by characters, over lines of at
 * least [READING_MIN_CHARS] characters. Tiny labels (timestamps, counters, buttons) cannot upscale a
 * whole page; they and any smaller reading lines are re-read at 2.0x by [OcrUpscaleRegions]. */
internal class OcrScaleHistory {
    private var monitor: String? = null
    private var language: String? = null
    private var readingPx: Float? = null

    fun clear() { readingPx = null }

    fun choose(monitorId: String, source: String, width: Int): OcrScaleChoice {
        if (monitor != monitorId || language != source) clear()
        monitor = monitorId
        language = source
        val height = readingPx
        return OcrScaleChoice(when {
            height == null -> defaultOcrScale(width)
            height >= 20f -> 1.0
            height >= 14f -> 1.5
            else -> 2.0
        }, height)
    }

    fun record(lines: List<OcrLineSample>) {
        if (lines.isEmpty()) return
        // A screen of short labels only still decides from what it has.
        val reading = lines.filter { it.chars >= READING_MIN_CHARS }.ifEmpty { lines }.sortedBy { it.heightPx }
        val weights = reading.map { it.chars.coerceAtLeast(1).toLong() }
        // Nearest rank over characters: the line holding the ceil(q)-th character, in capture pixels.
        val rank = (weights.sum() * READING_PERCENTILE + 99) / 100
        var seen = 0L
        readingPx = reading[weights.indexOfFirst { seen += it; seen >= rank }].heightPx
    }

    companion object {
        const val READING_MIN_CHARS = 12
        /** Lower quartile: at most a quarter of the reading text, plus the short labels, falls below the base
         * scale's comfort height and is re-read at 2.0x by [OcrUpscaleRegions]. */
        const val READING_PERCENTILE = 25
    }
}

/** One raw OCR line: its height in capture pixels and its number of characters. */
internal data class OcrLineSample(val heightPx: Float, val chars: Int)

/**
 * Persistent stdio bridge to the native `win-ocr-helper.exe` (Windows.Media.Ocr.OcrEngine).
 * Helper startup has its own budget from launch; each request's I/O has its own deadline (see [request]).
 * Shutdown never joins the I/O thread or touches its buffered streams.
 */
class WindowsOcrEngine internal constructor(
    private val helperOverride: File?,
    private val requestTimeoutMs: Long,
    private val setPriority: (Process, Int) -> Boolean,
    private val startProcess: (() -> Process)?,
    private val mappingFactory: (Int) -> OcrMappedView = ::createOcrMapping,
    private val startupTimeoutMs: Long = DEFAULT_STARTUP_TIMEOUT_MS,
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

    internal suspend fun recognizeFrameMeasured(
        frame: CapturedFrame, source: String, forcePipe: Boolean = false, fixedScale: Double? = null,
    ): Pair<OcrScanResult, OcrStageTimings> =
        withContext(Dispatchers.IO) {
            val (result, timing) = request(source) { recognize(frame, source, forcePipe, fixedScale) }.getOrThrow()
            ReadingLog.event(
                "event=ocr_stages packMs=${timing.packMs} receiveMs=${timing.receiveMs} convertMs=${timing.convertMs} " +
                    "scaleMs=${timing.scaleMs} recognizeMs=${timing.recognizeMs} protocol=${timing.transportProtocol}"
            )
            result to timing
        }

    suspend fun recognizeFile(imageFile: File, scaleX: Float = 1f, scaleY: Float = 1f, source: String? = null): OcrScanResult =
        withContext(Dispatchers.IO) {
            val line = request(source) { recognizePath(imageFile) }
            parseOcrResponse(SimpleJson.parseObject(line), scaleX, scaleY)
        }

    private fun timeout(budgetMs: Long = requestTimeoutMs) =
        SocketTimeoutException("Windows OCR request exceeded $budgetMs ms")

    /**
     * Two budgets. Startup (launch, CLR, greeting, engine and language) is bounded by [startupTimeoutMs]
     * from the helper's launch and is shared by every request that waits for it: a frame deadline never
     * retires a helper that is still starting, which would only make the next request pay the same cold
     * start again. Each request's own I/O is bounded by [requestTimeoutMs] from the moment the helper is
     * ready for it; an I/O retry does not extend that deadline.
     */
    private fun <T> request(source: String?, operation: Worker.() -> T): T {
        check(!closed) { "WindowsOcrEngine is closed" }
        // A request queued behind a starting helper waits for that startup, then for its own deadline.
        if (!requestLock.tryLock(requestTimeoutMs + startupTimeoutMs, TimeUnit.MILLISECONDS)) throw timeout()
        try {
            var deadline: Long? = null
            for (attempt in 0..1) {
                val current = synchronized(stateLock) {
                    check(!closed) { "WindowsOcrEngine is closed" }
                    worker ?: Worker().also { worker = it }
                }
                try {
                    if (!current.started) run(current, current.startupDeadline, startupTimeoutMs) {
                        ensureStarted()
                        selectLanguage(source)
                    }
                    val due = deadline ?: (System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestTimeoutMs))
                    deadline = due
                    return run(current, due, requestTimeoutMs) {
                        ensureStarted() // Only a liveness check once started.
                        selectLanguage(source)
                        operation()
                    }
                } catch (e: HelperIoException) {
                    if (attempt == 1) throw e.cause
                }
            }
            error("Unreachable Windows OCR retry state")
        } finally {
            requestLock.unlock()
        }
    }

    private class HelperIoException(override val cause: IOException) : Exception(cause)

    /** Runs one step on the helper's I/O thread; a step that misses [deadline] retires its helper. */
    private fun <T> run(current: Worker, deadline: Long, budgetMs: Long, step: Worker.() -> T): T {
        if (deadline - System.nanoTime() <= 0) {
            val failure = timeout(budgetMs)
            retire(current)
            ReadingLog.error("ocr_worker_timeout", failure)
            throw failure
        }
        val task = synchronized(stateLock) {
            check(!closed) { "WindowsOcrEngine is closed" }
            if (worker !== current) throw HelperIoException(IOException("Windows OCR helper was retired"))
            FutureTask { current.step() }.also { pending = it }
        }
        io.execute(task)
        try {
            return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            val failure = timeout(budgetMs)
            retire(current)
            ReadingLog.error("ocr_worker_timeout", failure)
            throw failure // The next request starts fresh.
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
            throw HelperIoException(cause)
        } finally {
            synchronized(stateLock) { if (pending === task) pending = null }
        }
    }

    private inner class Worker {
        /** Startup is bounded from this helper's launch, whichever request ends up waiting for it. */
        val startupDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(startupTimeoutMs)
        @Volatile var started = false
            private set
        // Published under stateLock immediately after launch, before the blocking handshake.
        var process: Process? = null
            private set
        private val frameBuffer = OcrFrameBuffer()
        val mapping = OcrSharedMemory(mappingFactory)
        private val scales = OcrScaleHistory()
        private var protocol = 0
        private lateinit var writer: BufferedOutputStream
        private lateinit var reader: BufferedReader
        private var requestedHint: String? = null

        fun ensureStarted() {
            process?.let {
                if (it.isAlive) return
                throw IOException("Windows OCR helper exited unexpectedly")
            }
            val launchStart = System.nanoTime()
            val proc = startProcess?.invoke() ?: launchHelper()
            val spawnNs = System.nanoTime() - launchStart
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
            val number = (version as? Number)?.toDouble()
            check(number == 3.0 || number == 4.0) {
                "Windows OCR helper protocol mismatch: expected 3 or 4, got ${version ?: "missing"}. " +
                    "Rebuild :desktopApp:stageRuntime and relaunch."
            }
            protocol = if (number == 4.0) 4 else 3
            synchronized(stateLock) {
                if (worker === this) {
                    activeLanguage = handshake["active"] as? String ?: ""
                    availableLanguages = (handshake["languages"] as? List<*>)?.filterIsInstance<String>().orEmpty()
                }
            }
            started = true
            val totalNs = System.nanoTime() - launchStart
            ReadingLog.event("event=ocr_helper_start spawnMs=${spawnNs / 1_000_000} " +
                "greetingMs=${(totalNs - spawnNs) / 1_000_000} protocol=$protocol")
        }

        fun selectLanguage(source: String?) {
            if (source == null || source == requestedHint) return
            val start = System.nanoTime()
            val result = SimpleJson.parseObject(send("LANG:$source"))
            check(result["ok"] == true) { "No se pudo configurar OCR" }
            val active = result["active"] as? String ?: ""
            requestedHint = source
            scales.clear()
            synchronized(stateLock) { if (worker === this) activeLanguage = active }
            ReadingLog.event("event=ocr_language requested=$source active=$active ms=${(System.nanoTime() - start) / 1_000_000}")
        }

        fun recognizePath(file: File): String {
            // File/replay inputs have no monitor identity and use the helper's width-based default.
            scales.clear()
            return send(file.absolutePath)
        }

        fun recognize(frame: CapturedFrame, source: String, forcePipe: Boolean, fixedScale: Double?):
            Result<Pair<OcrScanResult, OcrStageTimings>> {
            val image = frame.image
            val choice = scales.choose(frame.monitor.id, source, image.width)
            val default = defaultOcrScale(image.width)
            val scale = if (protocol == 3) default else fixedScale ?: choice.scale
            val reason = when {
                protocol == 3 -> 2
                fixedScale != null -> 3
                choice.readingPx != null -> 1
                else -> 0
            }
            val base = exchange(image, scale, forcePipe)
            val reply = base.reply
            // A helper-declared recognition error is not broken transport; do not retry/retire it.
            val lines = try { parseRawLines(reply) } catch (e: IOException) {
                ReadingLog.event("event=ocr_scale scale=$scale reason=$reason readingPx=${choice.readingPx ?: -1f} regions=0")
                return Result.failure(e)
            }
            // Hybrid: small lines found at the base scale are re-read together at 2.0x. A fixed scale and
            // the old helper (no scale parameter) keep the single pass.
            val comfort = if (protocol == 4 && fixedScale == null) OcrUpscaleRegions.comfortPx(scale) else null
            val tiles = comfort?.let { OcrUpscaleRegions.plan(lines, it, image.width, image.height) }.orEmpty()
            var merged = lines
            var extraMs = 0L
            val regionStart = System.nanoTime()
            if (tiles.isNotEmpty()) {
                val upscaled = ArrayList<OcrRawLine>()
                var complete = true
                for (mosaic in OcrUpscaleRegions.mosaics(image, tiles)) {
                    val read = exchange(mosaic.image, OcrUpscaleRegions.SCALE, forcePipe).reply
                    val found = try { parseRawLines(read) } catch (_: IOException) { complete = false; break }
                    upscaled += mosaic.mapBack(found)
                    extraMs += (read["ms"] as? Number)?.toLong() ?: 0L
                }
                // A failed region read keeps the base words rather than dropping them.
                if (complete) merged = OcrUpscaleRegions.merge(lines, tiles, upscaled)
            }
            val regionMs = if (tiles.isEmpty()) 0.0 else (System.nanoTime() - regionStart) / 1_000_000.0
            ReadingLog.event("event=ocr_scale scale=$scale reason=$reason readingPx=${choice.readingPx ?: -1f} " +
                "regions=${tiles.size} regionMs=${regionMs.toLong()}")
            return runCatching {
                fun ms(key: String) = (reply[key] as? Number)?.toDouble()
                    ?: throw IOException("Windows OCR response is missing $key")
                val timing = OcrStageTimings(base.packNs / 1_000_000.0, ms("receiveMs"), ms("convertMs"),
                    ms("scaleMs"), ms("recognizeMs"), if (base.mapped) 4 else 3, scale, tiles.size, regionMs)
                val result = OcrScanResult(OcrLayoutGrouper.groupLines(merged, frame.captureToLogicalX,
                    frame.captureToLogicalY), ((reply["ms"] as? Number)?.toLong() ?: 0L) + extraMs)
                scales.record(merged.map { line ->
                    OcrLineSample(line.words.maxOf { it.bounds.bottom } - line.words.minOf { it.bounds.top },
                        line.words.sumOf { it.text.length } + line.words.size - 1)
                })
                result to timing
            }
        }

        /** One image through shared memory, or the pipe when the mapping is unavailable (helper-side too). */
        private fun exchange(image: BufferedImage, scale: Double, forcePipe: Boolean): OcrExchange {
            val layout = OcrFrameLayout(image.width, image.height)
            var start = System.nanoTime()
            val header = if (protocol == 4 && !forcePipe) mapping.pack(image, layout, frameBuffer, scale) else null
            var packNs = System.nanoTime() - start
            val root = header?.let { SimpleJson.parseObject(send(it)) }
            if (root != null && (root["mapUnavailable"] as? Number)?.toInt() != 1) return OcrExchange(root, true, packNs)
            if (header != null) mapping.close()
            start = System.nanoTime()
            frameBuffer.packPipe(image, layout, legacyAlpha = protocol == 3)
            packNs += System.nanoTime() - start
            // A v3 binary gets exactly the old header. V4 also accepts a non-default pipe scale.
            val pipeScale = scale.takeIf { it != defaultOcrScale(image.width) }
            return OcrExchange(SimpleJson.parseObject(send(layout.pipeHeader(pipeScale), frameBuffer)), false, packNs)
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
    private fun parseRawLines(root: Map<String, Any?>): List<OcrRawLine> {
        if (root["ok"] != true) {
            val helperType = (root["errorType"] as? String)
                ?.takeIf { it.length in 1..80 && it.all { c -> c.isLetterOrDigit() || c == '_' } }
                ?: "Unknown"
            // Helper messages can include paths or other private data: log only the exception type.
            ReadingLog.event("event=ocr_helper_error type=$helperType")
            throw IOException("El OCR de Windows no pudo leer el fotograma")
        }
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
                val bounds = BoundingBox(l, t, r, b)
                if (bounds.isValid) words.add(OcrWord(bounds, text))
            }
            if (words.isNotEmpty()) {
                parsedLines.add(OcrRawLine(words))
            }
        }

        return parsedLines
    }

    private fun parseOcrResponse(
        root: Map<String, Any?>, scaleX: Float, scaleY: Float, lines: List<OcrRawLine> = parseRawLines(root),
    ) = OcrScanResult(OcrLayoutGrouper.groupLines(lines, scaleX, scaleY), (root["ms"] as? Number)?.toLong() ?: 0L)

    internal fun resolveHelperExecutable(): File? {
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
        val detached = worker
        worker = null
        if (detached != null) io.execute { detached.mapping.close() }
        return detached?.process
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
        const val DEFAULT_STARTUP_TIMEOUT_MS = 20_000L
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
