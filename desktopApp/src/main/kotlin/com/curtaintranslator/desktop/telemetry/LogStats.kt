package com.curtaintranslator.desktop.telemetry

import kotlin.math.ceil

/** Window statistics of one `<event>.<key>Ms` series; percentiles are nearest-rank over the last [window] samples. */
internal data class SeriesStats(
    val name: String,
    val count: Long,
    val window: Int,
    val p50: Double,
    val p95: Double,
    val max: Double,
)

internal data class StatsSnapshot(val series: List<SeriesStats>, val eventCounts: Map<String, Long>)

/** What the debug panel reads: per-series timings, per-event counts and the writer's state. */
internal data class TelemetrySnapshot(
    val session: String,
    val level: LogLevel,
    val queued: Int,
    val droppedTotal: Long,
    val fallback: Boolean,
    val series: List<SeriesStats>,
    val eventCounts: Map<String, Long>,
)

/**
 * Aggregates written records: every numeric field whose key ends in `Ms` goes to a rolling window named
 * `<event>.<key>`, every `event=` is counted, and the latest ERROR/WARN lines are kept. Fed by the writer
 * thread; names are matched in place, so a known series costs no allocation. Thread-safe.
 */
internal class LogStats(
    private val window: Int = TelemetryTuning.STATS_WINDOW,
    errorCapacity: Int = TelemetryTuning.RECENT_ERRORS,
    maxNames: Int = TelemetryTuning.STATS_MAX_NAMES,
) {
    private class Series(val samples: DoubleArray) {
        var next = 0
        var filled = 0
        var count = 0L

        fun add(value: Double) {
            samples[next] = value
            next = (next + 1) % samples.size
            if (filled < samples.size) filled++
            count++
        }
    }

    private class Counter {
        var value = 0L
    }

    private val lock = Any()
    private val series = NameTable(maxNames) { Series(DoubleArray(window)) }
    private val counters = NameTable(maxNames) { Counter() }
    private val errors = arrayOfNulls<String>(errorCapacity.coerceAtLeast(1))
    private var errorNext = 0
    private var errorFilled = 0

    init {
        require(window > 0)
    }

    /** [line] is the formatted record; it is kept only for ERROR and WARN. */
    fun record(level: LogLevel, fields: String, line: String?) {
        val eventStart = valueStart(fields, "event")
        synchronized(lock) {
            if (eventStart >= 0) {
                val eventEnd = tokenEnd(fields, eventStart)
                if (eventEnd > eventStart) {
                    counters.get(fields, eventStart, eventEnd, 0, 0)?.let { it.value++ }
                    addMillisFields(fields, eventStart, eventEnd)
                }
            }
            if (line != null && (level == LogLevel.ERROR || level == LogLevel.WARN)) {
                errors[errorNext] = line
                errorNext = (errorNext + 1) % errors.size
                if (errorFilled < errors.size) errorFilled++
            }
        }
    }

    fun snapshot(): StatsSnapshot = synchronized(lock) {
        val all = ArrayList<SeriesStats>(series.size)
        series.forEach { name, s -> all += summarize(name, s) }
        all.sortBy { it.name }
        val counts = LinkedHashMap<String, Long>()
        counters.forEach { name, c -> counts[name] = c.value }
        StatsSnapshot(all, counts)
    }

    /** Oldest first. */
    fun recentErrors(limit: Int): List<String> = synchronized(lock) {
        val count = minOf(limit, errorFilled)
        List(count) { i -> errors[(errorNext - count + i + errors.size) % errors.size]!! }
    }

    private fun addMillisFields(fields: String, eventStart: Int, eventEnd: Int) {
        var start = 0
        while (start < fields.length) {
            val end = tokenEnd(fields, start)
            val eq = fields.indexOf('=', start).let { if (it < 0 || it >= end) -1 else it }
            if (eq > start + 2 && fields[eq - 2] == 'M' && fields[eq - 1] == 's') {
                val value = parseDecimal(fields, eq + 1, end)
                if (!value.isNaN()) series.get(fields, eventStart, eventEnd, start, eq)?.add(value)
            }
            start = end + 1
        }
    }

    private fun summarize(name: String, s: Series): SeriesStats {
        val sorted = s.samples.copyOf(s.filled).also { it.sort() }
        fun rank(p: Double) = sorted[(ceil(p * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)]
        return SeriesStats(name, s.count, s.filled, rank(0.50), rank(0.95), sorted.last())
    }

    private companion object {
        /** Index where the value of [key] starts, or -1; keys are matched at token starts only. */
        fun valueStart(fields: String, key: String): Int {
            var start = 0
            while (start < fields.length) {
                if (fields.startsWith(key, start) && start + key.length < fields.length && fields[start + key.length] == '=') {
                    return start + key.length + 1
                }
                start = tokenEnd(fields, start) + 1
            }
            return -1
        }

        fun tokenEnd(fields: String, from: Int): Int = fields.indexOf(' ', from).let { if (it < 0) fields.length else it }

        private const val MAX_DIGITS = 15

        /** `-?digits[.digits]` with at most 15 digits, anything else is NaN; no allocation. */
        fun parseDecimal(text: String, from: Int, to: Int): Double {
            var i = from
            val negative = i < to && text[i] == '-'
            if (negative) i++
            var mantissa = 0L
            var digits = 0
            var decimals = 0
            var point = false
            while (i < to) {
                val c = text[i]
                when {
                    c in '0'..'9' -> {
                        mantissa = mantissa * 10 + (c - '0')
                        digits++
                        if (point) decimals++
                    }
                    c == '.' && !point -> point = true
                    else -> return Double.NaN
                }
                i++
            }
            if (digits == 0 || digits > MAX_DIGITS) return Double.NaN
            val value = mantissa / POWERS_OF_TEN[decimals]
            return if (negative) -value else value
        }

        private val POWERS_OF_TEN = DoubleArray(MAX_DIGITS + 1).also { p ->
            p[0] = 1.0
            for (k in 1 until p.size) p[k] = p[k - 1] * 10
        }
    }
}

/**
 * Open-addressing table keyed by `<a>` or `<a>.<b>` where a and b are ranges of a source string, so a lookup
 * of a known name allocates nothing. The hash equals [String.hashCode] of the joined name. Not thread-safe.
 */
private class NameTable<T : Any>(private val maxNames: Int, private val create: () -> T) {
    private var names = arrayOfNulls<String>(64)
    private var values = arrayOfNulls<Any>(64)
    var size = 0
        private set

    fun get(src: String, aStart: Int, aEnd: Int, bStart: Int, bEnd: Int): T? {
        val hasB = bEnd > bStart
        var hash = 0
        for (i in aStart until aEnd) hash = 31 * hash + src[i].code
        if (hasB) {
            hash = 31 * hash + '.'.code
            for (i in bStart until bEnd) hash = 31 * hash + src[i].code
        }
        val length = (aEnd - aStart) + if (hasB) 1 + (bEnd - bStart) else 0
        var slot = spread(hash) and (names.size - 1)
        while (true) {
            val name = names[slot] ?: break
            if (name.length == length && matches(name, src, aStart, aEnd, bStart, bEnd, hasB)) {
                @Suppress("UNCHECKED_CAST")
                return values[slot] as T
            }
            slot = (slot + 1) and (names.size - 1)
        }
        if (size >= maxNames) return null
        val name = if (hasB) src.substring(aStart, aEnd) + "." + src.substring(bStart, bEnd) else src.substring(aStart, aEnd)
        val value = create()
        names[slot] = name
        values[slot] = value
        size++
        if (size * 2 > names.size) grow()
        return value
    }

    fun forEach(action: (String, T) -> Unit) {
        for (i in names.indices) {
            val name = names[i] ?: continue
            @Suppress("UNCHECKED_CAST")
            action(name, values[i] as T)
        }
    }

    private fun matches(name: String, src: String, aStart: Int, aEnd: Int, bStart: Int, bEnd: Int, hasB: Boolean): Boolean {
        val aLength = aEnd - aStart
        if (!name.regionMatches(0, src, aStart, aLength)) return false
        if (!hasB) return true
        return name[aLength] == '.' && name.regionMatches(aLength + 1, src, bStart, bEnd - bStart)
    }

    private fun grow() {
        val oldNames = names
        val oldValues = values
        names = arrayOfNulls(oldNames.size * 2)
        values = arrayOfNulls(oldNames.size * 2)
        for (i in oldNames.indices) {
            val name = oldNames[i] ?: continue
            var slot = spread(name.hashCode()) and (names.size - 1)
            while (names[slot] != null) slot = (slot + 1) and (names.size - 1)
            names[slot] = name
            values[slot] = oldValues[i]
        }
    }

    private fun spread(hash: Int): Int = hash xor (hash ushr 16)
}
