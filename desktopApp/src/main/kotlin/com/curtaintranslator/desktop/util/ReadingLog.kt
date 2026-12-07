package com.curtaintranslator.desktop.util

import com.curtaintranslator.desktop.telemetry.LogLevel
import com.curtaintranslator.desktop.telemetry.Telemetry

/**
 * Facade of the session log ([Telemetry]). Callers pass `key=value` fields, normally starting with `event=`.
 * Metadata only: never pass OCR text, response bodies, URLs, keys, paths or exception messages.
 */
internal object ReadingLog {
    fun event(fields: String) = Telemetry.log(LogLevel.INFO, fields)

    fun warn(fields: String) = Telemetry.log(LogLevel.WARN, fields)

    /** `reason` is a code `[a-z0-9_]+`; other characters are replaced by `_`. */
    fun warn(stage: String, reason: String, e: Throwable? = null) = Telemetry.warn(stage, reason, e)

    fun error(stage: String, e: Throwable) = Telemetry.error(stage, e)

    /** `reason` is a code `[a-z0-9_]+`; other characters are replaced by `_`. */
    fun error(stage: String, reason: String, e: Throwable? = null) = Telemetry.error(stage, reason, e)

    /** The message is built only when DEBUG is enabled. */
    inline fun debug(fields: () -> String) {
        if (Telemetry.isEnabled(LogLevel.DEBUG)) Telemetry.log(LogLevel.DEBUG, fields())
    }

    /** The message is built only when TRACE is enabled. */
    inline fun trace(fields: () -> String) {
        if (Telemetry.isEnabled(LogLevel.TRACE)) Telemetry.log(LogLevel.TRACE, fields())
    }
}
