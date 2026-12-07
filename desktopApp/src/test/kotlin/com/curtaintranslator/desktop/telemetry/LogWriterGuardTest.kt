package com.curtaintranslator.desktop.telemetry

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The writer thread is the only way lines reach the session log: an unexpected failure anywhere in its loop
 * costs at most the batch in hand, and an `Error` that ends it is reported once on the fallback stderr path.
 */
class LogWriterGuardTest {
    private class InjectedError : Error()

    /** Fails the way each test scripts; written and read like [MemorySink]. */
    private class ScriptedSink(
        private val failWrite: (String) -> Throwable? = { null },
        private val rollAfter: (String) -> Boolean = { false },
        flushFailures: Int = 0,
        private val beforeWrite: (String) -> Unit = {},
    ) : LogSink {
        val lines = CopyOnWriteArrayList<String>()
        private val flushFailuresLeft = AtomicInteger(flushFailures)
        override val currentFile: File? = null
        override fun open() = Unit
        override fun write(line: CharSequence): Boolean {
            val text = line.toString()
            beforeWrite(text)
            failWrite(text)?.let { throw it }
            lines += text
            return rollAfter(text)
        }
        override fun flush() {
            if (flushFailuresLeft.getAndDecrement() > 0) throw IOException("secret flush detail")
        }
        override fun close() = Unit
    }

    /** The switch to the stderr fallback fails too, so the failure escapes the sink's own recovery. */
    private val noFallback: () -> LogSink = { throw IllegalStateException("secret fallback detail") }

    @Test
    fun aFailureWhileReportingDropsCostsOnlyThatBatchAndTheWriterKeepsWriting() {
        val stalled = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val failed = AtomicBoolean()
        val sink = ScriptedSink(
            beforeWrite = { line ->
                if ("event=stall" in line && stalled.count > 0) {
                    stalled.countDown()
                    gate.await(30, TimeUnit.SECONDS)
                }
            },
            failWrite = { line ->
                if ("event=log_dropped" in line && failed.compareAndSet(false, true)) IllegalStateException("secret") else null
            },
        )
        val engine = LogEngine(testSettings(capacity = 4), "drop", sink, "event=session_start", fallbackSink = noFallback)
        try {
            engine.log(LogLevel.INFO, "event=stall")
            assertTrue(stalled.await(5, TimeUnit.SECONDS), "writer never reached the stalling line")
            repeat(10) { engine.log(LogLevel.INFO, "event=burst n=$it") }
            assertEquals(6, engine.droppedTotal)
            gate.countDown()

            assertTrue(engine.flush(2_000), "the writer did not survive the failed drop report")
            engine.log(LogLevel.INFO, "event=after")
            assertTrue(engine.flush(2_000))
            assertTrue(engine.writerAlive)
        } finally {
            gate.countDown()
            engine.close(2_000)
        }

        val error = sink.lines.single { "event=log_writer_error" in it }
        assertTrue(error.contains(" WARN thread=curtain-log-writer ") && error.endsWith(" event=log_writer_error type=IllegalStateException"), error)
        assertEquals(4, sink.lines.count { "event=burst" in it })
        assertTrue(sink.lines.last().endsWith(" event=after"), sink.lines.toString())
        assertFalse(sink.lines.any { "secret" in it })
    }

    @Test
    fun aFailureWhileFlushingCostsNothingWrittenAndTheWriterKeepsWriting() {
        val sink = ScriptedSink(flushFailures = 1)
        val engine = LogEngine(testSettings(), "flsh", sink, "event=session_start", fallbackSink = noFallback)
        try {
            engine.log(LogLevel.INFO, "event=a")
            assertTrue(engine.flush(2_000), "the writer did not survive the failed flush")
            engine.log(LogLevel.INFO, "event=b")
            assertTrue(engine.flush(2_000))
            assertTrue(engine.writerAlive)
        } finally {
            engine.close(2_000)
        }

        val a = sink.lines.indexOfFirst { it.endsWith(" event=a") }
        val error = sink.lines.indexOfFirst { it.endsWith(" event=log_writer_error type=IllegalStateException") }
        val b = sink.lines.indexOfFirst { it.endsWith(" event=b") }
        assertTrue(a in 0 until error && error < b, sink.lines.toString())
    }

    @Test
    fun aFailureWhileRollingToTheNextPartAtStartupDoesNotEndTheWriter() {
        val failed = AtomicBoolean()
        val sink = ScriptedSink(
            rollAfter = { line -> "event=session_start" in line },
            failWrite = { line ->
                if ("event=log_continued" in line && failed.compareAndSet(false, true)) IllegalStateException("secret") else null
            },
        )
        val engine = LogEngine(testSettings(), "roll", sink, "event=session_start", fallbackSink = noFallback)
        try {
            engine.log(LogLevel.INFO, "event=after")
            assertTrue(engine.flush(2_000), "the writer did not survive the failed roll")
            assertTrue(engine.writerAlive)
        } finally {
            engine.close(2_000)
        }

        assertTrue(sink.lines.first().endsWith(" event=session_start"), sink.lines.toString())
        assertEquals(1, sink.lines.count { it.endsWith(" event=log_writer_error type=IllegalStateException") }, sink.lines.toString())
        assertTrue(sink.lines.last().endsWith(" event=after"), sink.lines.toString())
    }

    @Test
    fun anErrorEndsTheWriterAfterOneLineOnTheFallbackStderrPath() {
        val sink = ScriptedSink(failWrite = { line -> if ("event=fatal" in line) InjectedError() else null })
        val err = ByteArrayOutputStream()
        val engine = LogEngine(
            testSettings(), "dies", sink, "event=session_start",
            fallbackSink = { StderrSink(PrintStream(err, true, Charsets.UTF_8), ringLines = 16) },
        )
        engine.log(LogLevel.INFO, "event=before")
        assertTrue(engine.flush(2_000))
        engine.log(LogLevel.INFO, "event=fatal")

        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (engine.writerAlive) {
            check(System.nanoTime() < end) { "writer still reported alive" }
            Thread.sleep(5)
        }

        val printed = err.toString(Charsets.UTF_8).lines().filter { it.isNotEmpty() }
        assertEquals(1, printed.size, printed.toString())
        assertTrue(printed[0].contains(" ERROR thread=curtain-log-writer session=dies "), printed[0])
        assertTrue(printed[0].endsWith(" event=log_writer_died type=InjectedError"), printed[0])
        assertTrue(sink.lines.any { it.endsWith(" event=before") })

        val started = System.nanoTime()
        assertFalse(engine.flush(2_000), "a dead writer cannot flush")
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1), "a flush on a dead writer waited for its timeout")
        assertFalse(engine.close(2_000))
        assertFalse(engine.writerAlive, "close() does not bring a dead writer back")
    }

    @Test
    fun aClosedWriterIsNotADeadOne() {
        val engine = LogEngine(testSettings(), "clos", MemorySink(), "event=session_start")
        assertTrue(engine.writerAlive)
        assertTrue(engine.close(2_000))
        assertTrue(engine.writerAlive, "the watchdog must not report a writer stopped on purpose")
        assertTrue(Telemetry.writerAlive)
    }
}
