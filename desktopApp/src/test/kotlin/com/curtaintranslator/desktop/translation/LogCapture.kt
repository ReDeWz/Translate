package com.curtaintranslator.desktop.translation

import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger

/** Collects the reading log's event lines while open. */
internal class LogCapture : AutoCloseable {
    private val logger = Logger.getLogger("curtain.reading")
    val lines = CopyOnWriteArrayList<String>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) { lines += record.message }
        override fun flush() = Unit
        override fun close() = Unit
    }

    init { logger.addHandler(handler) }

    fun named(event: String) = lines.filter { it.startsWith("event=$event ") || it == "event=$event" }

    override fun close() { logger.removeHandler(handler) }
}
