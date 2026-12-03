package com.curtaintranslator.desktop.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PaintCostMeterTest {
    @Test
    fun closesWindowsWithNearestRankMedianMaximumAndAreaSum() {
        val reports = mutableListOf<PaintCostMeter.Report>()
        val meter = PaintCostMeter(windowNanos = 100) { reports += it }

        meter.record(endedAtNanos = 1000, paintNanos = 7, areaPx = 10)
        meter.record(endedAtNanos = 1030, paintNanos = 1, areaPx = 20)
        meter.record(endedAtNanos = 1099, paintNanos = 4, areaPx = 30)
        assertTrue(reports.isEmpty())
        meter.record(endedAtNanos = 1100, paintNanos = 2, areaPx = 50)
        assertEquals(listOf(PaintCostMeter.Report(4, 7, 60, 3)), reports)

        meter.record(endedAtNanos = 1101, paintNanos = 3, areaPx = 60)
        meter.record(endedAtNanos = 1500, paintNanos = 0, areaPx = 70)
        assertEquals(listOf(PaintCostMeter.Report(4, 7, 60, 3), PaintCostMeter.Report(2, 3, 110, 2)), reports)
        meter.record(endedAtNanos = 1600, paintNanos = 9, areaPx = 80)
        assertEquals(PaintCostMeter.Report(0, 0, 70, 1), reports.last())
    }
}
