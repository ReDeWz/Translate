package com.curtaintranslator.desktop.util

import java.util.concurrent.TimeUnit

/** EDT-owned; emits a completed, nonempty window on the next paint, with no background timer. */
internal class PaintCostMeter(
    private val windowNanos: Long = TimeUnit.SECONDS.toNanos(5),
    private val emit: (Report) -> Unit = { report ->
        ReadingLog.event("event=paint_cost paintMsP50=${report.p50Nanos / 1_000_000.0} " +
            "paintMsMax=${report.maxNanos / 1_000_000.0} areaPx=${report.areaPx} count=${report.count}")
    },
) {
    data class Report(val p50Nanos: Long, val maxNanos: Long, val areaPx: Long, val count: Int)

    private var startNanos = 0L
    private var count = 0
    private var area = 0L
    private var durations = LongArray(64)

    init { require(windowNanos > 0) }

    fun record(endedAtNanos: Long, paintNanos: Long, areaPx: Long) {
        val report = if (count != 0 && endedAtNanos - startNanos >= windowNanos) {
            durations.sort(toIndex = count)
            Report(durations[(count - 1) / 2], durations[count - 1], area, count).also {
                count = 0
                area = 0L
            }
        } else null
        if (count == 0) startNanos = endedAtNanos
        if (count == durations.size) durations = durations.copyOf(count * 2)
        durations[count++] = paintNanos
        area += areaPx
        if (report != null) emit(report)
    }
}
