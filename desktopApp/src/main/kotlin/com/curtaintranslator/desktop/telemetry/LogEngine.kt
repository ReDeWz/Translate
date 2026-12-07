package com.curtaintranslator.desktop.telemetry

import java.io.File
import java.time.ZoneId
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Asynchronous session log. Callers only filter, capture a [LogRecord] and offer it to a bounded queue:
 * they never block and never do IO. One daemon thread owns the [LogSink]: it writes in batches, flushes
 * when the queue drains (or at least every [LogSettings.flushIntervalMs]) and reports dropped records.
 */
internal class LogEngine(
    private val settings: LogSettings,
    val session: String,
    private val primary: LogSink,
    private val startFields: String,
    private val fallbackSink: () -> LogSink = { StderrSink() },
    zone: ZoneId = ZoneId.systemDefault(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    var level: LogLevel = settings.level
        private set

    private val queue = ArrayBlockingQueue<LogRecord>(settings.queueCapacity)
    private val dropped = AtomicLong()
    private val droppedSum = AtomicLong()
    private val closed = AtomicBoolean()
    private val formatter = LogLineFormatter(zone, session)
    private val stats = LogStats(settings.statsWindow, settings.recentErrors)
    private val startedAt = clock()

    @Volatile
    private var sink: LogSink = primary

    /** True once the primary sink failed and lines go to stderr and the memory ring. */
    @Volatile
    var fallback = false
        private set

    val droppedTotal: Long get() = droppedSum.get()
    val queued: Int get() = queue.size
    val currentFile: File? get() = sink.currentFile

    private val writer = Thread(::runWriter, TelemetryTuning.WRITER_THREAD).apply {
        isDaemon = true
        start()
    }

    fun isEnabled(record: LogLevel): Boolean = level.allows(record)

    fun log(record: LogLevel, fields: String) {
        if (level.allows(record)) offer(record, fields)
    }

    /** Bypasses the level filter, for lines that must always be visible (level changes). */
    fun logAlways(record: LogLevel, fields: String) = offer(record, fields)

    fun setLevel(newLevel: LogLevel) {
        level = newLevel
        logAlways(LogLevel.INFO, "event=log_level level=${newLevel.name}")
    }

    /** Waits until every record accepted before this call is written and flushed, at most [timeoutMs]. */
    fun flush(timeoutMs: Long): Boolean = control(stop = false, timeoutMs)

    /** Drains the queue, flushes and closes the sink, waiting at most [timeoutMs]. Idempotent. */
    fun close(timeoutMs: Long): Boolean {
        if (!closed.compareAndSet(false, true)) return !writer.isAlive
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        if (!control(stop = true, timeoutMs)) return false
        writer.join(TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).coerceAtLeast(1L))
        return !writer.isAlive
    }

    /** Oldest first; only populated while [fallback] is true. */
    fun recentLines(limit: Int): List<String> = (sink as? StderrSink)?.recent(limit).orEmpty()

    /** Thread-safe view of the written records' timings and counts plus the writer's state. */
    fun snapshot(): TelemetrySnapshot {
        val written = stats.snapshot()
        return TelemetrySnapshot(session, level, queue.size, droppedTotal, fallback, written.series, written.eventCounts)
    }

    /** The latest written ERROR and WARN lines, oldest first. */
    fun recentErrors(limit: Int): List<String> = stats.recentErrors(limit)

    private fun offer(record: LogLevel, fields: String) {
        val accepted = queue.offer(LogRecord(clock(), record, Thread.currentThread().name, TraceContext.current(), fields))
        if (!accepted) {
            dropped.incrementAndGet()
            droppedSum.incrementAndGet()
        }
    }

    private fun control(stop: Boolean, timeoutMs: Long): Boolean {
        if (Thread.currentThread() === writer || !writer.isAlive) return false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val request = LogControl(stop)
        val record = LogRecord(0L, LogLevel.INFO, "", null, "", request)
        return try {
            queue.offer(record, timeoutMs, TimeUnit.MILLISECONDS) &&
                request.done.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    // ---- writer thread only ----

    private fun runWriter() {
        openSink()
        val batch = ArrayList<LogRecord>(settings.batchMax)
        var dirty = false
        var lastFlushNs = System.nanoTime()
        val flushIntervalNs = TimeUnit.MILLISECONDS.toNanos(settings.flushIntervalMs)
        var stop: LogControl? = null
        while (stop == null || queue.isNotEmpty()) {
            val first = try {
                queue.poll(settings.flushIntervalMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                null
            }
            if (first == null) {
                if (dirty) {
                    flushSink()
                    dirty = false
                    lastFlushNs = System.nanoTime()
                }
                continue
            }
            batch.add(first)
            queue.drainTo(batch, settings.batchMax - 1)
            for (record in batch) {
                val request = record.control
                when {
                    request == null -> {
                        writeGuarded(record)
                        dirty = true
                    }
                    request.stop -> stop = request
                    else -> {
                        dirty = reportDrops() || dirty
                        flushSink()
                        dirty = false
                        lastFlushNs = System.nanoTime()
                        request.done.countDown()
                    }
                }
            }
            batch.clear()
            dirty = reportDrops() || dirty
            if (dirty && (queue.isEmpty() || System.nanoTime() - lastFlushNs >= flushIntervalNs)) {
                flushSink()
                dirty = false
                lastFlushNs = System.nanoTime()
            }
        }
        reportDrops()
        flushSink()
        runCatching { sink.close() }
        stop?.done?.countDown()
    }

    private fun openSink() {
        val failure = try {
            primary.open()
            null
        } catch (e: Exception) {
            e
        }
        if (failure != null) useFallback()
        writeRecord(LogRecord(startedAt, LogLevel.INFO, TelemetryTuning.WRITER_THREAD, null, startFields))
        if (failure != null) writeLine(LogLevel.WARN, "event=log_open_failed type=${ErrorFields.typeName(failure)}")
    }

    private fun useFallback() {
        runCatching { sink.close() }
        sink = fallbackSink()
        runCatching { sink.open() }
        fallback = true
    }

    private fun reportDrops(): Boolean {
        val count = dropped.getAndSet(0L)
        if (count == 0L) return false
        writeLine(LogLevel.WARN, "event=log_dropped count=$count")
        return true
    }

    private fun writeLine(record: LogLevel, fields: String) =
        writeRecord(LogRecord(clock(), record, TelemetryTuning.WRITER_THREAD, null, fields))

    /** An unexpected failure costs one record, never the writer thread (which would silence the log). */
    private fun writeGuarded(record: LogRecord) {
        try {
            writeRecord(record)
        } catch (e: Exception) {
            runCatching { writeLine(LogLevel.WARN, "event=log_writer_error type=${ErrorFields.typeName(e)}") }
        }
    }

    /** Formats, writes and feeds the stats; a failing primary sink is replaced by the fallback once. */
    private fun writeRecord(record: LogRecord) {
        val line = formatter.format(record)
        val kept = if (record.level.ordinal <= LogLevel.WARN.ordinal) line.toString() else null
        val rolled = try {
            sink.write(line)
        } catch (e: Exception) {
            if (fallback) return
            useFallback()
            writeLine(LogLevel.WARN, "event=log_write_failed type=${ErrorFields.typeName(e)}")
            writeRecord(record)
            return
        }
        stats.record(record.level, record.fields, kept)
        if (rolled) writeLine(LogLevel.INFO, "event=log_continued part=${(sink as? SessionFileSink)?.part ?: 0}")
    }

    private fun flushSink() {
        try {
            sink.flush()
        } catch (e: Exception) {
            if (fallback) return
            useFallback()
            writeLine(LogLevel.WARN, "event=log_write_failed type=${ErrorFields.typeName(e)}")
        }
    }
}
