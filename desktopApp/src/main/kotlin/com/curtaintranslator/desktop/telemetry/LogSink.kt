package com.curtaintranslator.desktop.telemetry

import java.io.File
import java.io.PrintStream

/** Destination of formatted lines. Every method is called on the writer thread only. */
internal interface LogSink {
    /** The file being written, or null when the sink is not file based. */
    val currentFile: File?

    /** Opens the destination; throws when it cannot be used. */
    fun open()

    /** Writes one line without its terminator; returns true when the sink rolled to a new part after it. */
    fun write(line: CharSequence): Boolean

    fun flush()

    fun close()
}

/** Fallback when the log directory is unusable: stderr plus an in-memory ring of the latest lines. */
internal class StderrSink(
    private val stream: PrintStream = System.err,
    ringLines: Int = TelemetryTuning.FALLBACK_RING_LINES,
) : LogSink {
    private val ring = arrayOfNulls<String>(ringLines.coerceAtLeast(1))
    private var next = 0
    private var filled = 0

    override val currentFile: File? = null

    override fun open() = Unit

    override fun write(line: CharSequence): Boolean {
        val text = line.toString()
        synchronized(ring) {
            ring[next] = text
            next = (next + 1) % ring.size
            if (filled < ring.size) filled++
        }
        stream.println(text)
        return false
    }

    override fun flush() = stream.flush()

    override fun close() = stream.flush()

    /** Oldest first; safe to call from any thread. */
    fun recent(limit: Int): List<String> = synchronized(ring) {
        val count = minOf(limit, filled)
        List(count) { i -> ring[(next - count + i + ring.size) % ring.size]!! }
    }
}
