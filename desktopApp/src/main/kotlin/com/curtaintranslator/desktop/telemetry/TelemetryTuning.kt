package com.curtaintranslator.desktop.telemetry

/** Every tuning constant of the telemetry package, so cost, retention and names change in one place. */
internal object TelemetryTuning {
    const val LEVEL_PROPERTY = "curtain.log.level"
    const val DIR_PROPERTY = "curtain.log.dir"
    const val APP_LOG_DIR = "CurtainTranslator/logs"

    /** Records waiting for the writer; beyond this, records are dropped and counted. */
    const val QUEUE_CAPACITY = 8_192
    const val BATCH_MAX = 512
    const val FLUSH_INTERVAL_MS = 250L
    const val SHUTDOWN_WAIT_MS = 1_000L
    const val WRITE_BUFFER_CHARS = 64 * 1024
    const val WRITER_THREAD = "curtain-log-writer"
    const val SHUTDOWN_THREAD = "curtain-log-shutdown"

    const val FILE_CAP_BYTES = 20L * 1024 * 1024
    const val KEEP_FILES = 20
    const val KEEP_TOTAL_BYTES = 100L * 1024 * 1024

    /** Lines kept in memory while the log falls back to stderr. */
    const val FALLBACK_RING_LINES = 256

    const val STATS_WINDOW = 512
    const val STATS_MAX_NAMES = 1_024
    const val RECENT_ERRORS = 50

    const val ERROR_FRAMES = 5
    const val ERROR_CAUSE_DEPTH = 4
    const val OWN_PACKAGE = "com.curtaintranslator."

    const val SESSION_ID_CHARS = 4

    /** In-process listeners (tests) attach to this java.util.logging logger; it never writes anywhere itself. */
    const val LISTENER_LOGGER = "curtain.reading"

    // ---- stall watchdog ----

    const val WATCHDOG_THREAD = "curtain-stall-watchdog"

    /**
     * Period of the watchdog: one look at the EDT probe and the busy components per tick. An EDT stall is caught
     * for sure once it lasts [EDT_STALL_MS] plus one period (a tick posts the probe, a later tick judges it), so
     * the period is short; Windows may stretch it to its 15.6 ms timer tick.
     */
    const val WATCHDOG_INTERVAL_MS = 20L

    /** An EDT that has not run a probe this long after it was posted is stalled. */
    const val EDT_STALL_MS = 100L

    /**
     * A watchdog tick that comes this late after the previous one means the whole process was paused (sleep,
     * debugger); a probe waiting through that pause is timed again from that tick instead of reported.
     */
    const val WATCHDOG_PAUSE_MS = 1_000L

    /** Component names for [StallWatchdog.busy]. */
    const val COMPONENT_OCR = "ocr"
    const val COMPONENT_COORDINATOR = "coordinator"

    /** How long a [StallWatchdog.busy] token may stay open before it is logged as a stall, per component. */
    const val STALL_OCR_MS = 3_000L
    const val STALL_COORDINATOR_MS = 3_000L
    const val STALL_DEFAULT_MS = 3_000L

    fun stallLimitMs(component: String): Long = when (component) {
        COMPONENT_OCR -> STALL_OCR_MS
        COMPONENT_COORDINATOR -> STALL_COORDINATOR_MS
        else -> STALL_DEFAULT_MS
    }

    // ---- debug panel (Alt+Shift+D) ----

    const val DEBUG_PANEL_REFRESH_MS = 250
    const val DEBUG_PANEL_ERRORS = 12
    const val DEBUG_PANEL_THREAD = "curtain-debug-panel"

    /** The panel's reader thread ends after this long without a refresh (the panel is hidden). */
    const val DEBUG_PANEL_IDLE_MS = 2_000L
}
