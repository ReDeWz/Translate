package com.curtaintranslator.desktop.recording

import com.curtaintranslator.desktop.util.ReadingLog
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.Closeable
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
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

internal enum class RecordingStatus(val value: String) {
    COMPLETED("completed"),
    AUTO_STOPPED("auto_stopped"),
    STOPPED_BY_USER("stopped_by_user"),
    CAPTURE_FAILED("capture_failed"),
    WRITE_FAILED("write_failed"),
}

internal data class RecordingResult(
    val folder: Path,
    val framesWritten: Int,
    val framesDropped: Int,
    val skippedStale: Int,
    val status: RecordingStatus,
) {
    val failed: Boolean get() = status == RecordingStatus.CAPTURE_FAILED || status == RecordingStatus.WRITE_FAILED
}

/** One producer and one encoder. stop() only closes admission; close() waits for files to be finalized. */
internal class RecordingSession(
    root: Path,
    private val metadata: RecordingMetadata,
    private val capture: () -> BufferedImage,
    private val compose: (BufferedImage) -> RecordingComposition,
    private val fps: Int = 5,
    private val maxSeconds: Int = 90,
    queueCapacity: Int = 8,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val startTime: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    freeBytes: (Path) -> Long = { Files.getFileStore(it).usableSpace },
    private val encode: (BufferedImage, Path) -> Unit = ::encodeRecordingJpeg,
    private val logEvent: (String) -> Unit = { ReadingLog.event(it) },
    private val flushCsv: (FileChannel) -> Unit = { it.force(false) },
    private val writeSummary: (Path, String) -> Unit = { file, json -> Files.writeString(file, json) },
) : Closeable {
    private data class Frame(val image: BufferedImage, val epochMs: Long, val captureMs: Long, val composeMs: Long)

    private val gate = Any()
    private val pending = ArrayBlockingQueue<Frame>(queueCapacity)
    private val dropped = AtomicInteger()
    private val skippedStale = AtomicInteger()
    private val folder: Path
    @Volatile private var startedNs: Long
    private var encoder: Thread? = null
    private var sampler: ScheduledThreadPoolExecutor? = null
    @Volatile private var stopStatus: RecordingStatus? = null

    val isRecording: Boolean get() = stopStatus == null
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
    }

    /** Rejected reservations normally have no encoder or files. Also clean up a failed activation. */
    fun discardRejected() {
        if (synchronized(gate) { encoder == null }) {
            runCatching { Files.deleteIfExists(folder) }
        } else {
            stopWith(RecordingStatus.WRITE_FAILED)
            close()
        }
    }

    private fun startEncoderLocked(): Thread = encoder ?: Thread(::encodeFrames, "curtain-recording-encoder").also {
        it.isDaemon = true
        it.start()
        encoder = it
    }

    /** Production sampling; tests can drive the same single-producer path with sample(). */
    fun startSampling() = synchronized<Unit>(gate) {
        if (!isRecording || sampler != null) return@synchronized
        if (encoder == null) startedNs = monotonicNanos()
        startEncoderLocked()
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
        synchronized<Unit>(gate) {
            if (!isRecording) return
            startEncoderLocked()
        }
        val before = monotonicNanos()
        if (expired(before)) {
            stopWith(RecordingStatus.AUTO_STOPPED)
            return
        }
        try {
            val raw = capture()
            val captured = monotonicNanos()
            if (!isRecording) return
            val composition = compose(raw)
            val finished = monotonicNanos()
            synchronized<Unit>(gate) {
                if (!isRecording) return
                if (expired(finished)) {
                    stopWith(RecordingStatus.AUTO_STOPPED)
                    return
                }
                when (composition) {
                    RecordingComposition.Stale -> { skippedStale.incrementAndGet() }
                    RecordingComposition.Unavailable -> Unit
                    is RecordingComposition.Ready -> {
                        val frame = Frame(composition.image, elapsedMillis(before),
                            (captured - before) / 1_000_000, (finished - captured) / 1_000_000)
                        if (!pending.offer(frame)) dropped.incrementAndGet()
                    }
                }
                Unit
            }
        } catch (_: Exception) {
            stopWith(RecordingStatus.CAPTURE_FAILED)
        }
    }

    // The UI can enforce the cutoff even while a native capture is still in flight.
    fun stopIfExpired() {
        if (isRecording && expired(monotonicNanos())) stopWith(RecordingStatus.AUTO_STOPPED)
    }

    fun stop() = stopWith(RecordingStatus.STOPPED_BY_USER)

    private fun stopWith(status: RecordingStatus) {
        synchronized<Unit>(gate) {
            if (isRecording || status == RecordingStatus.WRITE_FAILED) stopStatus = status
            // Do not wait for a capture or its EDT snapshot: stop() is also called on the EDT.
            sampler?.shutdown()
            sampler = null
        }
    }

    override fun close() {
        val worker = synchronized(gate) {
            stopWith(RecordingStatus.COMPLETED)
            startEncoderLocked()
        }
        worker.join()
    }

    private fun elapsedMillis(now: Long): Long = (now - startedNs) / 1_000_000
    private fun expired(now: Long): Boolean = now - startedNs >= maxSeconds * 1_000_000_000L

    private fun encodeFrames() {
        var written = 0
        runCatching { logEvent("event=recording phase=start framesWritten=0 framesDropped=0 skippedStale=0") }
        try {
            RandomAccessFile(folder.resolve("frames.csv").toFile(), "rw").use { csv ->
                csv.appendFlushed("index,epochMs,captureMs,composeMs,dropped,skippedStale")
                var lastReportedStale = 0
                while (isRecording || pending.isNotEmpty()) {
                    val frame = pending.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    val index = written + 1
                    val file = folder.resolve(String.format(Locale.ROOT, "frame-%06d.jpg", index))
                    val stale = skippedStale.get()
                    try {
                        encode(frame.image, file)
                        csv.appendFlushed("$index,${frame.epochMs},${frame.captureMs},${frame.composeMs},${dropped.get()},$stale")
                    } catch (e: Exception) {
                        runCatching { Files.deleteIfExists(file) }
                        throw e
                    }
                    written = index
                    lastReportedStale = stale
                }
                // A trailing skip has no JPEG or timing row. Preserve its total without inventing a frame.
                val stale = skippedStale.get()
                if (stale != lastReportedStale) csv.appendFlushed(",,,,${dropped.get()},$stale")
            }
        } catch (_: Exception) {
            stopWith(RecordingStatus.WRITE_FAILED)
        } finally {
            stopWith(RecordingStatus.COMPLETED)
            pending.clear()
            val droppedCount = dropped.get()
            val staleCount = skippedStale.get()
            var status = checkNotNull(stopStatus)
            try {
                publishSummary(sessionJson(written, droppedCount, staleCount, status))
            } catch (_: Exception) {
                status = RecordingStatus.WRITE_FAILED
                // A transient failure may allow a complete error summary; never publish partial JSON.
                runCatching { publishSummary(sessionJson(written, droppedCount, staleCount, status)) }
            }
            runCatching {
                logEvent("event=recording phase=stop framesWritten=$written framesDropped=$droppedCount skippedStale=$staleCount")
            }
            result = RecordingResult(folder, written, droppedCount, staleCount, status)
        }
    }

    private fun RandomAccessFile.appendFlushed(row: String) {
        val offset = filePointer
        try {
            write((row + "\n").toByteArray(Charsets.UTF_8))
            flushCsv(channel)
        } catch (e: Exception) {
            runCatching { setLength(offset) }
            throw e
        }
    }

    private fun publishSummary(json: String) {
        val target = folder.resolve("session.json")
        val temp = Files.createTempFile(folder, "session-", ".tmp")
        try {
            writeSummary(temp, json)
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { Files.deleteIfExists(temp) }
        }
    }

    private fun sessionJson(written: Int, droppedCount: Int, staleCount: Int, status: RecordingStatus) = with(metadata) {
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
          "framesDropped": $droppedCount,
          "skippedStale": $staleCount,
          "status": ${jsonString(status.value)}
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
