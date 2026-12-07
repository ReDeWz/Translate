package com.curtaintranslator.desktop.telemetry

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AsyncLogWriterTest {
    @Test
    fun callersNeverBlockOnAStalledWriterAndDropsAreReportedWhenSpaceReturns() {
        val sink = StallingSink(trigger = "event=stall")
        val engine = LogEngine(testSettings(capacity = 8), "drop", sink, "event=session_start")
        try {
            engine.log(LogLevel.INFO, "event=stall")
            assertTrue(sink.stalled.await(5, TimeUnit.SECONDS), "writer never reached the stalling line")

            val burst = thread(name = "burst") { repeat(100) { engine.log(LogLevel.INFO, "event=burst n=$it") } }
            burst.join(5_000)
            assertFalse(burst.isAlive, "a caller blocked while the writer was stalled")
            assertEquals(92, engine.droppedTotal)

            sink.gate.countDown()
            assertTrue(engine.flush(5_000))
        } finally {
            sink.gate.countDown()
            engine.close(5_000)
        }

        assertEquals(8, sink.lines.count { "event=burst" in it })
        val report = sink.lines.single { "event=log_dropped" in it }
        assertTrue(report.endsWith(" event=log_dropped count=92"), report)
        assertTrue(report.contains(" WARN thread="), report)
        assertTrue(sink.lines.indexOf(report) > sink.lines.indexOfFirst { "event=stall" in it })
    }

    @Test
    fun closeWritesEveryAcceptedRecordAndStopsTheWriter() {
        val sink = MemorySink()
        val engine = LogEngine(testSettings(capacity = 4096), "clos", sink, "event=session_start")
        repeat(1_000) { engine.log(LogLevel.INFO, "event=bulk n=$it") }

        assertTrue(engine.close(5_000))

        assertEquals(1_000, sink.lines.count { "event=bulk" in it })
        assertTrue(sink.lines.last().endsWith("event=bulk n=999"), sink.lines.last())
        val started = System.nanoTime()
        assertFalse(engine.flush(5_000), "a flush after close cannot be honoured")
        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1), "a flush after close waited for its timeout")
    }

    @Test
    fun sessionFileStartsWithSessionStartWithoutPaths() {
        val dir = scratchDir("start")
        val start = System.currentTimeMillis()
        val fileSink = SessionFileSink(dir, start, ZoneOffset.UTC, pid = 4242, capBytes = 1_000_000, keepFiles = 20, keepTotalBytes = 10_000_000)
        val fields = SessionInfo.startFields(pid = 4242, level = LogLevel.DEBUG)
        val engine = LogEngine(testSettings(dir), "file", fileSink, fields)
        try {
            engine.log(LogLevel.INFO, "event=after_start")
            assertTrue(engine.flush(5_000))
        } finally {
            engine.close(5_000)
        }

        val file = dir.listFiles().orEmpty().single()
        val lines = file.readLines(Charsets.UTF_8)
        val first = lines.first().substringAfter(" session=file ")
        assertTrue(first.startsWith("event=session_start pid=4242 java="), first)
        assertTrue(" os=" in first && " osVersion=" in first && first.endsWith(" level=DEBUG"), first)
        assertFalse(dir.absolutePath in first || '\\' in first || '/' in first, first)
        assertTrue(lines[1].endsWith(" event=after_start"), lines[1])
        assertEquals(file, engine.currentFile)
    }

    @Test
    fun fallsBackToStderrAndAMemoryRingWhenTheDirectoryCannotBeOpened() {
        val blocker = File(scratchDir("blocked"), "not-a-directory").apply { writeText("x") }
        val fileSink = SessionFileSink(blocker, System.currentTimeMillis(), ZoneOffset.UTC, pid = 1, capBytes = 1_000_000, keepFiles = 20, keepTotalBytes = 10_000_000)
        val err = ByteArrayOutputStream()
        val engine = LogEngine(
            testSettings(blocker), "fall", fileSink, "event=session_start",
            fallbackSink = { StderrSink(PrintStream(err, true, Charsets.UTF_8), ringLines = 16) },
        )
        try {
            engine.log(LogLevel.INFO, "event=after_fallback")
            assertTrue(engine.flush(5_000))
        } finally {
            engine.close(5_000)
        }

        assertTrue(engine.fallback)
        assertNull(engine.currentFile)
        val ring = engine.recentLines(16)
        assertTrue(ring[0].endsWith(" event=session_start"), ring[0])
        assertTrue(ring[1].contains(" WARN ") && ring[1].endsWith(" event=log_open_failed type=FileAlreadyExistsException"), ring[1])
        assertTrue(ring[2].endsWith(" event=after_fallback"), ring[2])
        val printed = err.toString(Charsets.UTF_8).lines().filter { it.isNotEmpty() }
        assertEquals(ring, printed)
    }

    @Test
    fun aWriteFailureMovesTheSessionToTheFallbackWithoutLosingTheRecord() {
        val failing = object : LogSink {
            override val currentFile: File? = null
            override fun open() = Unit
            override fun write(line: CharSequence): Boolean {
                if ("event=boom" in line) throw IOException("secret disk detail")
                return false
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val err = ByteArrayOutputStream()
        val engine = LogEngine(
            testSettings(), "fail", failing, "event=session_start",
            fallbackSink = { StderrSink(PrintStream(err, true, Charsets.UTF_8), ringLines = 16) },
        )
        try {
            engine.log(LogLevel.INFO, "event=boom")
            engine.log(LogLevel.INFO, "event=after")
            assertTrue(engine.flush(5_000))
        } finally {
            engine.close(5_000)
        }

        assertTrue(engine.fallback)
        val ring = engine.recentLines(16)
        assertEquals(3, ring.size, ring.toString())
        assertTrue(ring[0].contains(" WARN ") && ring[0].endsWith(" event=log_write_failed type=IOException"), ring[0])
        assertTrue(ring[1].endsWith(" event=boom") && ring[2].endsWith(" event=after"), ring.toString())
        assertFalse("secret" in err.toString(Charsets.UTF_8))
        assertEquals(listOf(ring[0]), engine.recentErrors(5))
    }
}
