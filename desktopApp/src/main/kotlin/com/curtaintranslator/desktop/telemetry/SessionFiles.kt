package com.curtaintranslator.desktop.telemetry

import java.io.BufferedWriter
import java.io.File
import java.io.OutputStreamWriter
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** `reading-<yyyyMMdd-HHmmss>-<pid>.log`, continued as `reading-<stamp>-<pid>.<part>.log`. */
internal object SessionFileNames {
    private val STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    private val PATTERN = Regex("""reading-\d{8}-\d{6}-\d+(\.\d+)?\.log""")

    fun name(startMillis: Long, zone: ZoneId, pid: Long, part: Int): String {
        val stamp = STAMP.format(Instant.ofEpochMilli(startMillis).atZone(zone))
        return if (part <= 1) "reading-$stamp-$pid.log" else "reading-$stamp-$pid.$part.log"
    }

    fun matches(fileName: String): Boolean = PATTERN.matches(fileName)
}

/** Keeps the newest session files within a count and a total size; never touches other files. */
internal object SessionRetention {
    fun prune(dir: File, keepFiles: Int, keepTotalBytes: Long, current: File?): Int {
        val sessions = dir.listFiles { file -> file.isFile && SessionFileNames.matches(file.name) }.orEmpty()
        val others = sessions.filter { it != current }
            .map { Triple(it, it.lastModified(), it.length()) }
            .sortedWith(compareByDescending<Triple<File, Long, Long>> { it.second }.thenByDescending { it.first.name })
        var kept = if (current != null) 1 else 0
        var bytes = current?.length() ?: 0L
        var full = false
        var deleted = 0
        for ((file, _, length) in others) {
            if (!full && kept < keepFiles && bytes + length <= keepTotalBytes) {
                kept++
                bytes += length
            } else {
                full = true
                if (file.delete()) deleted++
            }
        }
        return deleted
    }
}

/** One file per session, rolled at [capBytes] and pruned on open and on every roll. */
internal class SessionFileSink(
    private val dir: File,
    private val startMillis: Long,
    private val zone: ZoneId,
    private val pid: Long,
    private val capBytes: Long,
    private val keepFiles: Int,
    private val keepTotalBytes: Long,
) : LogSink {
    private var out: BufferedWriter? = null
    private var bytes = 0L

    @Volatile
    override var currentFile: File? = null
        private set

    var part = 1
        private set

    override fun open() {
        Files.createDirectories(dir.toPath())
        openPart()
    }

    override fun write(line: CharSequence): Boolean {
        val writer = out ?: return false
        writer.append(line).append('\n')
        bytes += utf8Length(line) + 1
        if (bytes < capBytes) return false
        writer.close()
        out = null
        part++
        openPart()
        return true
    }

    override fun flush() {
        out?.flush()
    }

    override fun close() {
        out?.close()
        out = null
    }

    private fun openPart() {
        val file = File(dir, SessionFileNames.name(startMillis, zone, pid, part))
        val stream = Files.newOutputStream(file.toPath(), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        out = BufferedWriter(OutputStreamWriter(stream, Charsets.UTF_8), TelemetryTuning.WRITE_BUFFER_CHARS)
        bytes = file.length()
        currentFile = file
        SessionRetention.prune(dir, keepFiles, keepTotalBytes, file)
    }
}

/** Encoded UTF-8 size without allocating (unpaired surrogates are counted as 3 bytes, an upper bound). */
internal fun utf8Length(text: CharSequence): Int {
    var bytes = 0
    var i = 0
    while (i < text.length) {
        val c = text[i]
        bytes += when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> { i++; 4 }
            else -> 3
        }
        i++
    }
    return bytes
}
