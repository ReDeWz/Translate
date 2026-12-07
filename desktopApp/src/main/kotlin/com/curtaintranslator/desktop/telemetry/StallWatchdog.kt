package com.curtaintranslator.desktop.telemetry

import java.awt.EventQueue
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** A [StallWatchdog.busy] token still open: its component, how long it has been open and whether it was logged. */
internal data class BusyComponent(val component: String, val openMs: Long, val stalled: Boolean)

/**
 * Process-wide stall watchdog, like [Telemetry]. While started, a daemon thread
 * ([TelemetryTuning.WATCHDOG_THREAD]) runs [StallMonitor.tick] every [TelemetryTuning.WATCHDOG_INTERVAL_MS]:
 * - EDT: it posts a no-op probe and logs `event=edt_stall ms=<blocked> at=<own frames>` once when the EDT has
 *   not run it within [TelemetryTuning.EDT_STALL_MS], then `event=edt_stall_end ms=<total>` once it ran;
 * - components: a [busy] token open longer than its limit ([TelemetryTuning.stallLimitMs]) is logged once as
 *   `event=stall component=<name> ms=<open so far>`, and as `event=stall_end component=<name> ms=<total>` when closed;
 * - log writer: once its thread ended ([Telemetry.writerAlive]), one `event=log_writer_dead` line goes to stderr.
 *
 * Not started, [busy] returns one shared no-op token: callers pay one volatile read. [start] and [close] are
 * idempotent; the probe keeps the EDT busy 10 times a second, so close it before relying on AWT auto-shutdown.
 */
internal object StallWatchdog {
    private val lock = Any()

    /** Guarded by [lock]. */
    private var executor: ScheduledExecutorService? = null

    /** Written under [lock], read by any thread. */
    @Volatile
    private var monitor: StallMonitor? = null

    val isRunning: Boolean get() = monitor != null

    fun start() {
        synchronized(lock) {
            if (executor != null) return
            val started = StallMonitor()
            val ticks = Executors.newSingleThreadScheduledExecutor(
                CrashReporter.threadFactory(TelemetryTuning.WATCHDOG_THREAD, daemon = true),
            )
            ticks.scheduleWithFixedDelay(
                started::tickSafely, 0L, TelemetryTuning.WATCHDOG_INTERVAL_MS, TimeUnit.MILLISECONDS,
            )
            monitor = started
            executor = ticks
        }
        Telemetry.log(LogLevel.INFO, "event=stall_watchdog state=started")
    }

    fun close() {
        val stopped = synchronized(lock) {
            val ticks = executor ?: return
            executor = null
            monitor = null
            ticks
        }
        stopped.shutdownNow()
        Telemetry.log(LogLevel.INFO, "event=stall_watchdog state=stopped")
    }

    /**
     * Marks [component] (`ocr`, `coordinator`…) busy until the returned token is closed; use it with `use {}`.
     * Any thread, no constructor wiring; a no-op while the watchdog is not started.
     */
    fun busy(component: String): AutoCloseable = monitor?.busy(component) ?: Idle

    /** Tokens open right now, oldest first; empty while the watchdog is not started. */
    fun openComponents(): List<BusyComponent> = monitor?.open() ?: emptyList()

    private object Idle : AutoCloseable {
        override fun close() = Unit
    }
}

/**
 * State and one [tick] of the stall watchdog; [StallWatchdog] runs [tickSafely] on its thread, tests call [tick]
 * themselves with a fake [clock] (monotonic milliseconds).
 *
 * Threading: [tick] runs on one thread at a time (the watchdog thread), which owns [lastTick],
 * [writerDeadReported] and the probe's `pending`, `reported` and `postedAt`. The EDT writes the probe's `ranAt`
 * and [edtThread]; both are volatile. Tokens are opened and closed on any thread: [tokens] is a concurrent set
 * and each token's `closed`/`reported` change only under that token's own monitor, so a stall line always
 * precedes its end line and a token closed before the watchdog saw it is never logged.
 */
internal class StallMonitor(
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    private val postToEdt: (Runnable) -> Unit = EventQueue::invokeLater,
    private val log: (LogLevel, String) -> Unit = Telemetry::log,
    private val writerAlive: () -> Boolean = { Telemetry.writerAlive },
    /** Receives one formatted line when the log itself is gone; stderr by default. */
    private val fallback: (String) -> Unit = { System.err.println(it) },
    private val session: () -> String = { Telemetry.session },
    private val limitMs: (String) -> Long = TelemetryTuning::stallLimitMs,
    private val edtStallMs: Long = TelemetryTuning.EDT_STALL_MS,
    private val pauseMs: Long = TelemetryTuning.WATCHDOG_PAUSE_MS,
) {
    /** One probe, reused: at most one is waiting on the EDT at a time. */
    private inner class EdtProbe : Runnable {
        var pending = false
        var reported = false
        var postedAt = 0L

        @Volatile
        var ranAt = NEVER

        override fun run() {
            edtThread = Thread.currentThread()
            ranAt = clock()
        }
    }

    private inner class Token(val component: String, val openedAt: Long, private val limit: Long) : AutoCloseable {
        /** Written under this token's monitor; read by [open] on any thread. */
        @Volatile
        var reported = false

        /** Guarded by this token's monitor. */
        private var closed = false

        fun inspect(now: Long) {
            synchronized(this) {
                if (closed || reported || now - openedAt < limit) return
                reported = true
                log(LogLevel.WARN, "event=stall component=${token(component)} ms=${now - openedAt}")
            }
        }

        override fun close() {
            val end = clock()
            synchronized(this) {
                if (closed) return
                closed = true
                tokens.remove(this)
                if (reported) log(LogLevel.WARN, "event=stall_end component=${token(component)} ms=${end - openedAt}")
            }
        }
    }

    private val probe = EdtProbe()
    private val tokens: MutableSet<Token> = ConcurrentHashMap.newKeySet()

    /** The thread that ran the latest probe; its stack is read when a stall is detected. */
    @Volatile
    private var edtThread: Thread? = null
    private var lastTick = NEVER
    private var writerDeadReported = false

    fun busy(component: String): AutoCloseable = Token(component, clock(), limitMs(component)).also { tokens.add(it) }

    fun open(): List<BusyComponent> {
        val now = clock()
        return tokens.sortedBy { it.openedAt }.map { BusyComponent(it.component, now - it.openedAt, it.reported) }
    }

    /** One look at the log writer, the busy components and the EDT; watchdog thread only. */
    fun tick() {
        val now = clock()
        val paused = lastTick != NEVER && now - lastTick > pauseMs
        lastTick = now
        checkWriter()
        for (token in tokens) token.inspect(now)
        checkEdt(now, paused)
    }

    /** [tick] for a scheduled executor, which would silently stop repeating after an exception. */
    fun tickSafely() {
        try {
            tick()
        } catch (e: Exception) {
            log(LogLevel.ERROR, "event=error stage=stall_watchdog ${ErrorFields.describe(e)}")
        }
    }

    private fun checkEdt(now: Long, paused: Boolean) {
        val p = probe
        if (p.pending) {
            val ranAt = p.ranAt
            if (ranAt == NEVER) {
                if (p.reported) return
                if (paused) {
                    // The watchdog did not run either: time the probe again from here.
                    p.postedAt = now
                    return
                }
                val blocked = now - p.postedAt
                if (blocked >= edtStallMs) {
                    p.reported = true
                    log(LogLevel.WARN, "event=edt_stall ms=$blocked at=${edtFrames()}")
                }
                return
            }
            if (p.reported) log(LogLevel.WARN, "event=edt_stall_end ms=${ranAt - p.postedAt}")
        }
        p.pending = true
        p.reported = false
        p.ranAt = NEVER
        p.postedAt = now
        try {
            postToEdt(p)
        } catch (e: Exception) {
            p.pending = false
            throw e
        }
    }

    /** Up to [TelemetryTuning.ERROR_FRAMES] of our own frames of the EDT right now, in the `at=` format. */
    private fun edtFrames(): String {
        val edt = edtThread ?: return "none"
        val carrier = Throwable()
        carrier.stackTrace = edt.stackTrace
        return ErrorFields.ownFrames(carrier)
    }

    private fun checkWriter() {
        if (writerDeadReported || writerAlive()) return
        writerDeadReported = true
        val line = LogLineFormatter(ZoneId.systemDefault(), session())
            .format(System.currentTimeMillis(), LogLevel.ERROR, Thread.currentThread().name, null, "event=log_writer_dead")
        fallback(line.toString())
    }

    private companion object {
        const val NEVER = Long.MIN_VALUE
    }
}
