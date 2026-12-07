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
}
