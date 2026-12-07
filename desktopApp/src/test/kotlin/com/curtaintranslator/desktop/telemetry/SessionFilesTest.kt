package com.curtaintranslator.desktop.telemetry

import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SessionFilesTest {
    private val start = Instant.parse("2026-12-07T19:15:03Z").toEpochMilli()

    @Test
    fun namesOneFilePerSessionWithStampPidAndNumberedContinuations() {
        assertEquals("reading-20261207-191503-4242.log", SessionFileNames.name(start, ZoneOffset.UTC, 4242, part = 1))
        assertEquals("reading-20261207-191503-4242.3.log", SessionFileNames.name(start, ZoneOffset.UTC, 4242, part = 3))
        assertTrue(SessionFileNames.matches("reading-20261207-191503-4242.3.log"))
        assertTrue(!SessionFileNames.matches("reading-0.log") && !SessionFileNames.matches("notes.txt"))
    }

    @Test
    fun rollsToANumberedContinuationAtTheCap() {
        val dir = scratchDir("roll")
        val sink = SessionFileSink(dir, start, ZoneOffset.UTC, pid = 7, capBytes = 200, keepFiles = 20, keepTotalBytes = 1_000_000)
        sink.open()
        var rolls = 0
        repeat(10) { if (sink.write("x".repeat(49))) rolls++ }
        sink.close()

        val names = dir.list().orEmpty().sorted()
        assertEquals(listOf("reading-20261207-191503-7.2.log", "reading-20261207-191503-7.3.log", "reading-20261207-191503-7.log"), names)
        assertEquals(2, rolls)
        assertEquals(4, File(dir, "reading-20261207-191503-7.log").readLines().size)
        assertEquals(2, File(dir, "reading-20261207-191503-7.3.log").readLines().size)
    }

    @Test
    fun keepsOnlyTheNewestSessionsByCountAndLeavesOtherFilesAlone() {
        val dir = scratchDir("count")
        val old = (1..6).map { i -> oldSession(dir, i, bytes = 10) }
        val unrelated = listOf(File(dir, "reading-0.log"), File(dir, "notes.txt")).onEach { it.writeText("keep") }

        val sink = SessionFileSink(dir, start, ZoneOffset.UTC, pid = 99, capBytes = 1_000_000, keepFiles = 3, keepTotalBytes = 1_000_000)
        sink.open()
        sink.close()

        val left = dir.list().orEmpty().toSet()
        assertEquals(setOf(old[5].name, old[4].name, "reading-20261207-191503-99.log") + unrelated.map { it.name }, left)
    }

    @Test
    fun keepsOnlyTheNewestSessionsWithinTheTotalSize() {
        val dir = scratchDir("bytes")
        val old = (1..5).map { i -> oldSession(dir, i, bytes = 400) }

        val sink = SessionFileSink(dir, start, ZoneOffset.UTC, pid = 99, capBytes = 1_000_000, keepFiles = 20, keepTotalBytes = 1_000)
        sink.open()
        sink.close()

        assertEquals(setOf(old[4].name, old[3].name, "reading-20261207-191503-99.log"), dir.list().orEmpty().toSet())
    }

    private fun oldSession(dir: File, index: Int, bytes: Int): File =
        File(dir, "reading-2026110${index}-120000-${1000 + index}.log").apply {
            writeText("y".repeat(bytes))
            setLastModified(start - (10 - index) * 60_000L)
        }
}
