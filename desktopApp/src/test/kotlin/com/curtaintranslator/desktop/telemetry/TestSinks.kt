package com.curtaintranslator.desktop.telemetry

import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Collects lines in memory; written only by the writer thread, read by the test after a flush. */
internal class MemorySink : LogSink {
    val lines = CopyOnWriteArrayList<String>()
    override val currentFile: File? = null
    override fun open() = Unit
    override fun write(line: CharSequence): Boolean {
        lines += line.toString()
        return false
    }
    override fun flush() = Unit
    override fun close() = Unit
}

/** Blocks the writer thread inside the first line that contains [trigger] until [gate] opens. */
internal class StallingSink(private val trigger: String) : LogSink {
    val lines = CopyOnWriteArrayList<String>()
    val stalled = CountDownLatch(1)
    val gate = CountDownLatch(1)
    override val currentFile: File? = null
    override fun open() = Unit
    override fun write(line: CharSequence): Boolean {
        val text = line.toString()
        if (trigger in text && stalled.count > 0) {
            stalled.countDown()
            gate.await(30, TimeUnit.SECONDS)
        }
        lines += text
        return false
    }
    override fun flush() = Unit
    override fun close() = Unit
}

internal fun testSettings(dir: File = File("unused"), level: LogLevel = LogLevel.INFO, capacity: Int = 1024) =
    LogSettings(dir = dir, level = level, queueCapacity = capacity, batchMax = 4)

/** Every scratch directory made in this test JVM; a shutdown hook removes them, open log files are closed by then. */
private val scratchDirs = ConcurrentLinkedQueue<File>().also { dirs ->
    Runtime.getRuntime().addShutdownHook(Thread { dirs.forEach { it.deleteRecursively() } })
}

/** Scratch directories live in java.io.tmpdir, outside the worktree, and are removed when the test JVM exits. */
internal fun scratchDir(prefix: String): File =
    Files.createTempDirectory("curtain-telemetry-$prefix-").toFile().also(scratchDirs::add)
