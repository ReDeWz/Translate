package com.curtaintranslator.desktop.translation

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.concurrent.thread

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

/** A loopback port that accepts every connection and closes it at once: a fast, local network failure
 * (a closed port can take seconds to refuse on Windows). */
internal suspend fun <T> droppingServer(block: suspend (port: Int) -> T): T {
    val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    val acceptor = thread(isDaemon = true) {
        try {
            while (true) socket.accept().close()
        } catch (_: IOException) {
        }
    }
    try {
        return block(socket.localPort)
    } finally {
        socket.close()
        acceptor.join(1_000)
    }
}
