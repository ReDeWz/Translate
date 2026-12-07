package com.curtaintranslator.desktop.telemetry

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One accepted record, captured on the caller thread; formatting happens later on the writer thread. */
internal class LogRecord(
    @JvmField val timeMillis: Long,
    @JvmField val level: LogLevel,
    @JvmField val thread: String,
    @JvmField val trace: String?,
    @JvmField val fields: String,
    @JvmField val control: LogControl? = null,
)

/** Flush or stop request travelling through the queue so it is ordered after earlier records. */
internal class LogControl(val stop: Boolean) {
    val done = java.util.concurrent.CountDownLatch(1)
}

/**
 * Builds `<ISO-8601 local time with ms and offset> <LEVEL> thread=<name> session=<id> [trace] <fields>`.
 * Writer-thread confined: it reuses one builder and caches the formatted second.
 */
internal class LogLineFormatter(private val zone: ZoneId, private val session: String) {
    private val builder = StringBuilder(256)
    private var cachedSecond = Long.MIN_VALUE
    private var secondText = ""
    private var offsetText = ""

    fun format(record: LogRecord): StringBuilder =
        format(record.timeMillis, record.level, record.thread, record.trace, record.fields)

    fun format(timeMillis: Long, level: LogLevel, thread: String, trace: String?, fields: String): StringBuilder {
        val out = builder
        out.setLength(0)
        appendTimestamp(out, timeMillis)
        out.append(' ').append(level.name).append(" thread=")
        appendToken(out, thread)
        out.append(" session=").append(session)
        if (trace != null) out.append(' ').append(trace)
        if (fields.isNotEmpty()) {
            out.append(' ')
            appendSingleLine(out, fields)
        }
        return out
    }

    private fun appendTimestamp(out: StringBuilder, timeMillis: Long) {
        val second = Math.floorDiv(timeMillis, 1_000L)
        if (second != cachedSecond) {
            val time = OffsetDateTime.ofInstant(Instant.ofEpochSecond(second), zone)
            secondText = SECOND.format(time)
            offsetText = OFFSET.format(time)
            cachedSecond = second
        }
        val millis = Math.floorMod(timeMillis, 1_000L).toInt()
        out.append(secondText).append('.')
        if (millis < 100) out.append('0')
        if (millis < 10) out.append('0')
        out.append(millis).append(offsetText)
    }

    private companion object {
        val SECOND: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss")
        val OFFSET: DateTimeFormatter = DateTimeFormatter.ofPattern("xxx")
    }
}

/** Appends [text] with CR and LF replaced by spaces, so one record is always one line. */
internal fun appendSingleLine(out: StringBuilder, text: String) {
    if (text.indexOf('\n') < 0 && text.indexOf('\r') < 0) {
        out.append(text)
        return
    }
    for (c in text) out.append(if (c == '\n' || c == '\r') ' ' else c)
}

/** Appends [text] as one `key=value` token: whitespace becomes `_`. */
internal fun appendToken(out: StringBuilder, text: String) {
    for (c in text) out.append(if (c.isWhitespace()) '_' else c)
}

internal fun token(text: String): String = StringBuilder(text.length).also { appendToken(it, text) }.toString()
