package com.curtaintranslator.desktop.telemetry

import com.curtaintranslator.desktop.util.ReadingLog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LogLevelTest {
    @Test
    fun parsesLevelNamesCaseInsensitively() {
        assertEquals(LogLevel.DEBUG, LogLevel.parse("debug"))
        assertEquals(LogLevel.WARN, LogLevel.parse(" Warn "))
        assertEquals(LogLevel.TRACE, LogLevel.parse("TRACE"))
        assertNull(LogLevel.parse("verbose"))
        assertNull(LogLevel.parse(null))
    }

    @Test
    fun filtersBelowTheActiveLevelAndSwitchesAtRuntime() {
        val sink = MemorySink()
        val engine = LogEngine(testSettings(level = LogLevel.INFO), "lvl1", sink, "event=session_start")
        try {
            engine.log(LogLevel.TRACE, "event=probe_trace")
            engine.log(LogLevel.DEBUG, "event=probe_debug")
            engine.log(LogLevel.INFO, "event=probe_info")
            engine.log(LogLevel.WARN, "event=probe_warn")
            engine.log(LogLevel.ERROR, "event=probe_error")
            engine.setLevel(LogLevel.DEBUG)
            engine.log(LogLevel.DEBUG, "event=probe_debug_after")
            engine.log(LogLevel.TRACE, "event=probe_trace_after")
            assertTrue(engine.flush(5_000))
        } finally {
            engine.close(5_000)
        }

        val events = sink.lines.map { it.substringAfter(" session=lvl1 ") }
        assertEquals(
            listOf(
                "event=session_start",
                "event=probe_info",
                "event=probe_warn",
                "event=probe_error",
                "event=log_level level=DEBUG",
                "event=probe_debug_after",
            ),
            events,
        )
        assertEquals(0, engine.droppedTotal)
        assertTrue(sink.lines.single { "probe_warn" in it }.contains(" WARN thread="))
        assertTrue(sink.lines.single { "probe_debug_after" in it }.contains(" DEBUG thread="))
    }

    @Test
    fun lazyMessagesAreNotBuiltWhenTheirLevelIsDisabled() {
        val previous = Telemetry.level
        var built = 0
        try {
            Telemetry.setLevel(LogLevel.INFO)
            ReadingLog.debug { built++; "event=lazy_probe" }
            ReadingLog.trace { built++; "event=lazy_probe" }
            assertEquals(0, built)

            Telemetry.setLevel(LogLevel.TRACE)
            ReadingLog.debug { built++; "event=lazy_probe" }
            ReadingLog.trace { built++; "event=lazy_probe" }
            assertEquals(2, built)
        } finally {
            Telemetry.setLevel(previous)
        }
    }
}
