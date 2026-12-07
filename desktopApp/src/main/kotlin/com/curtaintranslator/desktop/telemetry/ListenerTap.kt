package com.curtaintranslator.desktop.telemetry

import java.util.logging.Level
import java.util.logging.Logger

/**
 * Synchronous in-process view of accepted records for listeners attached to the `curtain.reading`
 * java.util.logging logger (tests observe events this way). The logger owns no handler and does not
 * forward to the console handler, so nothing is written or duplicated here.
 */
internal class ListenerTap(name: String = TelemetryTuning.LISTENER_LOGGER) {
    private val logger: Logger = Logger.getLogger(name).apply { useParentHandlers = false }

    fun publish(level: LogLevel, fields: String) {
        if (logger.handlers.isEmpty()) return
        logger.log(julLevel(level), fields)
    }

    private fun julLevel(level: LogLevel): Level = when (level) {
        LogLevel.ERROR -> Level.SEVERE
        LogLevel.WARN -> Level.WARNING
        LogLevel.INFO -> Level.INFO
        LogLevel.DEBUG -> Level.FINE
        LogLevel.TRACE -> Level.FINER
    }
}
