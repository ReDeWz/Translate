package com.curtaintranslator.desktop.recording

import com.curtaintranslator.desktop.util.ReadingLog
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.Closeable
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.FileImageOutputStream

internal class RecordingSpaceException : IOException("Recording needs at least 1 GB of usable disk space")

internal data class RecordingMetadata(
    val monitorId: String,
    val bounds: Rectangle,
    val scaleX: Double,
    val scaleY: Double,
    val sourceLanguage: String,
    val targetLanguage: String,
    val engine: String,
    val direction: String,
)

internal data class RecordingResult(val folder: Path, val framesWritten: Int, val framesDropped: Int, val failed: Boolean)

/** One producer and one encoder. stop() only closes admission; close() waits for files to be finalized. */
internal class RecordingSession(
    root: Path,
    private val metadata: RecordingMetadata,
    private val capture: () -> BufferedImage,
    private val compose: (BufferedImage) -> BufferedImage?,
    private val fps: Int = 5,
    private val maxSeconds: Int = 90,
    queueCapacity: Int = 8,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val startTime: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    freeBytes: (Path) -> Long = { Files.getFileStore(it).usableSpace },
    private val encode: (BufferedImage, Path) -> Unit = ::encodeRecordingJpeg,
    private val logEvent: (String) -> Unit = { ReadingLog.event(it) },
) : Closeable {
    private data class Frame(val image: BufferedImage, val epochMs: Long, val captureMs: Long, val composeMs: Long)

    private val gate = Any()
    private val pending = ArrayBlockingQueue<Frame>(queueCapacity)
    private val dropped = AtomicInteger()
    private val folder: Path
    private val startedNs: Long
    private val encoder: Thread
    private var sampler: ScheduledThreadPoolExecutor? = null
    @Volatile private var captureFailed = false

    @Volatile var isRecording: Boolean = true
        private set
    @Volatile var result: RecordingResult? = null
        private set

    val elapsedSeconds: Int
        get() = (elapsedMillis(monotonicNanos()) / 1_000).coerceIn(0, maxSeconds.toLong()).toInt()

    init {
        require(fps in 1..1_000 && maxSeconds > 0)
        val drive = generateSequence(root.toAbsolutePath()) { it.parent }.firstOrNull { Files.exists(it) }
            ?: throw IOException("Recording drive unavailable")
        if (freeBytes(drive) < MIN_FREE_BYTES) throw RecordingSpaceException()
        Files.createDirectories(root)
        val timestamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT).withZone(zone).format(startTime)
        folder = createSessionFolder(root, timestamp)
        startedNs = monotonicNanos()
        runCatching { logEvent("event=recording phase=start framesWritten=0 framesDropped=0") }
        encoder = Thread(::encodeFrames, "curtain-recording-encoder").apply {
            isDaemon = true
            start()
        }
    }

    /** Production sampling; tests can drive the same single-producer path with sample(). */
    fun startSampling() = synchronized<Unit>(gate) {
        if (!isRecording || sampler != null) return@synchronized
        sampler = ScheduledThreadPoolExecutor(1, ThreadFactory { task ->
            Thread(task, "curtain-recording-sampler").apply { isDaemon = true }
        }).apply {
            setExecuteExistingDelayedTasksAfterShutdownPolicy(false)
        }
        scheduleSample(0)
    }

    private fun scheduleSample(delayNs: Long) {
        sampler?.schedule(Runnable {
            val before = monotonicNanos()
            sample()
            synchronized<Unit>(gate) {
                if (isRecording) {
                    val intervalNs = 1_000_000_000L / fps
                    val now = monotonicNanos()
                    val remainingNs = maxSeconds * 1_000_000_000L - (now - startedNs)
                    val untilNextNs = intervalNs - (now - before)
                    scheduleSample(minOf(remainingNs, untilNextNs).coerceAtLeast(0))
                }
            }
        }, delayNs, TimeUnit.NANOSECONDS)
    }

    fun sample() {
        if (!isRecording) return
        val before = monotonicNanos()
        if (expired(before)) {
            stop()
            return
        }
        try {
            val raw = capture()
            val captured = monotonicNanos()
            if (!isRecording) return
            val composed = compose(raw) ?: return
            val finished = monotonicNanos()
            synchronized<Unit>(gate) {
                if (!isRecording) return
                if (expired(finished)) {
                    stop()
                } else if (!pending.offer(Frame(composed, elapsedMillis(before),
                        (captured - before) / 1_000_000, (finished - captured) / 1_000_000))) {
                    dropped.incrementAndGet()
                }
            }
        } catch (_: Exception) {
            synchronized<Unit>(gate) {
                if (isRecording) {
                    captureFailed = true
                    stop()
                }
            }
        }
    }

    // The UI can enforce the cutoff even while a native capture is still in flight.
    fun stopIfExpired() {
        if (isRecording && expired(monotonicNanos())) stop()
    }

    fun stop() {
        synchronized<Unit>(gate) {
            isRecording = false
            // Do not wait for a capture or its EDT snapshot: stop() is also called on the EDT.
            sampler?.shutdown()
            sampler = null
        }
    }

    override fun close() {
        stop()
        encoder.join()
    }

    private fun elapsedMillis(now: Long): Long = (now - startedNs) / 1_000_000
    private fun expired(now: Long): Boolean = now - startedNs >= maxSeconds * 1_000_000_000L

    private fun encodeFrames() {
        var written = 0
        var failed = false
        try {
            Files.newBufferedWriter(folder.resolve("frames.csv")).use { csv ->
                csv.appendLine("index,epochMs,captureMs,composeMs,dropped")
                while (isRecording || pending.isNotEmpty()) {
                    val frame = pending.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val index = written + 1
                    val file = folder.resolve(String.format(Locale.ROOT, "frame-%06d.jpg", index))
                    try {
                        encode(frame.image, file)
                    } catch (e: Exception) {
                        runCatching { Files.deleteIfExists(file) }
                        throw e
                    }
                    written = index
                    csv.appendLine("$index,${frame.epochMs},${frame.captureMs},${frame.composeMs},${dropped.get()}")
                }
            }
        } catch (_: Exception) {
            failed = true
        } finally {
            stop()
            pending.clear()
            val droppedCount = dropped.get()
            val summaryWritten = runCatching {
                Files.writeString(folder.resolve("session.json"), sessionJson(written, droppedCount))
            }.isSuccess
            runCatching { logEvent("event=recording phase=stop framesWritten=$written framesDropped=$droppedCount") }
            result = RecordingResult(folder, written, droppedCount, failed || captureFailed || !summaryWritten)
        }
    }

    private fun sessionJson(written: Int, droppedCount: Int) = with(metadata) {
        """
        {
          "startTime": ${jsonString(startTime.toString())},
          "monitor": {
            "id": ${jsonString(monitorId)},
            "bounds": {"x": ${bounds.x}, "y": ${bounds.y}, "width": ${bounds.width}, "height": ${bounds.height}},
            "scaleX": $scaleX,
            "scaleY": $scaleY
          },
          "sourceLanguage": ${jsonString(sourceLanguage)},
          "targetLanguage": ${jsonString(targetLanguage)},
          "engine": ${jsonString(engine)},
          "direction": ${jsonString(direction)},
          "fps": $fps,
          "maxSeconds": $maxSeconds,
          "framesWritten": $written,
          "framesDropped": $droppedCount
        }
        """.trimIndent() + "\n"
    }

    private companion object {
        const val MIN_FREE_BYTES = 1_000_000_000L

        fun createSessionFolder(root: Path, timestamp: String): Path {
            // Never overwrite a recording started within the same second.
            for (suffix in 0..99) {
                val name = if (suffix == 0) timestamp else "$timestamp-$suffix"
                try {
                    return Files.createDirectory(root.resolve(name))
                } catch (_: FileAlreadyExistsException) {
                    continue
                }
            }
            throw IOException("Could not allocate a unique recording folder")
        }

        fun jsonString(value: String) = buildString {
            append('"')
            for (c in value) {
                when {
                    c == '"' || c == '\\' -> { append('\\'); append(c) }
                    c < ' ' -> { append("\\u"); append(c.code.toString(16).padStart(4, '0')) }
                    else -> append(c)
                }
            }
            append('"')
        }
    }
}

internal fun encodeRecordingJpeg(image: BufferedImage, file: Path) {
    val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
    try {
        FileImageOutputStream(file.toFile()).use { output ->
            writer.output = output
            val param = writer.defaultWriteParam.apply {
                compressionMode = ImageWriteParam.MODE_EXPLICIT
                compressionQuality = 0.9f
            }
            writer.write(null, IIOImage(image, null, null), param)
        }
    } finally {
        writer.dispose()
    }
}
