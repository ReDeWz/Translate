package com.curtaintranslator.desktop.telemetry

import java.io.File
import java.time.ZoneId

/**
 * Process-wide session log. The engine starts on first use with [LogSettings.resolve] and is flushed by a
 * shutdown hook with a bounded wait. Metadata only: never OCR text, response bodies, URLs, keys, paths or
 * exception messages.
 */
internal object Telemetry {
    private val tap = ListenerTap()

    /** App shutdown hooks the log waits for before it closes, so their last lines are written. */
    private val appHooks = java.util.concurrent.CopyOnWriteArrayList<Thread>()

    /** Registers the app's own shutdown [hook]: the log's hook waits for it (bounded) before closing. */
    fun closeAfter(hook: Thread) {
        appHooks += hook
    }

    private object Default {
        val engine: LogEngine = create()

        private fun create(): LogEngine {
            val settings = LogSettings.resolve()
            val zone = ZoneId.systemDefault()
            val pid = SessionInfo.pid()
            val sink = SessionFileSink(
                dir = settings.dir,
                startMillis = System.currentTimeMillis(),
                zone = zone,
                pid = pid,
                capBytes = settings.fileCapBytes,
                keepFiles = settings.keepFiles,
                keepTotalBytes = settings.keepTotalBytes,
            )
            val engine = LogEngine(settings, SessionInfo.newSessionId(), sink, SessionInfo.startFields(pid, settings.level), zone = zone)
            runCatching {
                Runtime.getRuntime().addShutdownHook(
                    Thread({
                        closeAfterAppHooks(appHooks, TelemetryTuning.SHUTDOWN_WAIT_MS) {
                            engine.close(TelemetryTuning.SHUTDOWN_WAIT_MS)
                        }
                    }, TelemetryTuning.SHUTDOWN_THREAD),
                )
            }
            return engine
        }
    }

    private val engine: LogEngine get() = Default.engine

    val session: String get() = engine.session
    val level: LogLevel get() = engine.level
    val currentFile: File? get() = engine.currentFile

    /**
     * False once the writer thread ended without being closed: nothing more reaches the log. [StallWatchdog]
     * reports it on stderr.
     */
    val writerAlive: Boolean get() = engine.writerAlive

    fun isEnabled(level: LogLevel): Boolean = engine.isEnabled(level)

    /** Runtime switch (startup value: `-Dcurtain.log.level`); the change itself is always logged. */
    fun setLevel(level: LogLevel) = engine.setLevel(level)

    fun log(level: LogLevel, fields: String) {
        val engine = engine
        if (!engine.isEnabled(level)) return
        tap.publish(level, fields)
        engine.log(level, fields)
    }

    /** `event=error stage=<stage> type=<SimpleName> at=<own frames> cause=<SimpleName|none>`. */
    fun error(stage: String, error: Throwable) {
        if (!isEnabled(LogLevel.ERROR)) return
        log(LogLevel.ERROR, "event=error stage=${token(stage)} ${ErrorFields.describe(error)}")
    }

    /** `event=crash stage=<stage> type=... at=... cause=...` for uncaught exceptions; see [CrashReporter]. */
    fun crash(stage: String, error: Throwable) {
        if (!isEnabled(LogLevel.ERROR)) return
        log(LogLevel.ERROR, "event=crash stage=${token(stage)} ${ErrorFields.describe(error)}")
    }

    /** `event=error stage=<stage> reason=<code>` plus the throwable description when there is one. */
    fun error(stage: String, reason: String, error: Throwable?) = coded(LogLevel.ERROR, "error", stage, reason, error)

    /** `event=warn stage=<stage> reason=<code>` plus the throwable description when there is one. */
    fun warn(stage: String, reason: String, error: Throwable?) = coded(LogLevel.WARN, "warn", stage, reason, error)

    /** Per-series p50/p95/max of `<event>.<key>Ms` fields, per-event counts, queue size and drops. Thread-safe. */
    fun snapshot(): TelemetrySnapshot = engine.snapshot()

    /** The latest ERROR and WARN lines, oldest first. Thread-safe. */
    fun recentErrors(limit: Int = TelemetryTuning.RECENT_ERRORS): List<String> = engine.recentErrors(limit)

    /** Waits until earlier records are written and flushed; for tests, crash paths and shutdown. */
    fun flush(timeoutMs: Long = TelemetryTuning.SHUTDOWN_WAIT_MS): Boolean = engine.flush(timeoutMs)

    private fun coded(level: LogLevel, event: String, stage: String, reason: String, error: Throwable?) {
        if (!isEnabled(level)) return
        val described = error?.let { " " + ErrorFields.describe(it) }.orEmpty()
        log(level, "event=$event stage=${token(stage)} reason=${ErrorFields.reasonCode(reason)}$described")
    }
}

/**
 * JVM shutdown hooks run concurrently: the log's hook first waits for the app's [hooks] (all together at most
 * [waitMs]) so lines they log while closing are still written, then runs [close].
 */
internal fun closeAfterAppHooks(hooks: List<Thread>, waitMs: Long, close: () -> Unit) {
    val deadline = System.nanoTime() + waitMs * 1_000_000
    for (hook in hooks) {
        if (hook === Thread.currentThread()) continue
        try {
            // The JVM starts its hooks one by one in no fixed order, and join() on a thread not started yet
            // returns at once: wait for the start first.
            while (hook.state == Thread.State.NEW && System.nanoTime() < deadline) Thread.sleep(1)
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) break
            hook.join(left)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            break
        }
    }
    close()
}
