package com.curtaintranslator.desktop.telemetry

import java.io.File

/** Where and how the session log is written; defaults come from [TelemetryTuning]. */
internal data class LogSettings(
    val dir: File,
    val level: LogLevel = LogLevel.DEFAULT,
    val queueCapacity: Int = TelemetryTuning.QUEUE_CAPACITY,
    val batchMax: Int = TelemetryTuning.BATCH_MAX,
    val flushIntervalMs: Long = TelemetryTuning.FLUSH_INTERVAL_MS,
    val fileCapBytes: Long = TelemetryTuning.FILE_CAP_BYTES,
    val keepFiles: Int = TelemetryTuning.KEEP_FILES,
    val keepTotalBytes: Long = TelemetryTuning.KEEP_TOTAL_BYTES,
    val statsWindow: Int = TelemetryTuning.STATS_WINDOW,
    val recentErrors: Int = TelemetryTuning.RECENT_ERRORS,
) {
    init {
        require(queueCapacity > 0 && batchMax > 0 && flushIntervalMs > 0)
    }

    companion object {
        /** `-Dcurtain.log.dir` wins; otherwise `%LOCALAPPDATA%\CurtainTranslator\logs`, then java.io.tmpdir. */
        fun resolve(
            property: (String) -> String? = System::getProperty,
            env: (String) -> String? = System::getenv,
        ): LogSettings {
            val dir = property(TelemetryTuning.DIR_PROPERTY)?.takeIf { it.isNotBlank() }?.let(::File)
                ?: File(
                    env("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: property("java.io.tmpdir") ?: ".",
                    TelemetryTuning.APP_LOG_DIR,
                )
            val level = LogLevel.parse(property(TelemetryTuning.LEVEL_PROPERTY)) ?: LogLevel.DEFAULT
            return LogSettings(dir = dir, level = level)
        }
    }
}
