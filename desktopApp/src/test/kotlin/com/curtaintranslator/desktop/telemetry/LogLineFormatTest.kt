package com.curtaintranslator.desktop.telemetry

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class LogLineFormatTest {
    private val line = Regex(
        """^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}[+-]\d{2}:\d{2} (ERROR|WARN|INFO|DEBUG|TRACE) thread=\S+ session=[a-z0-9]+ (.*)$""",
    )
    private val at = Instant.parse("2026-12-07T19:15:03.123Z").toEpochMilli()

    private fun record(zone: ZoneId, fields: String, threadName: String = "probe thread"): String {
        val sink = MemorySink()
        val engine = LogEngine(testSettings(), "k3f9", sink, "event=session_start", zone = zone, clock = { at })
        try {
            thread(name = threadName) { engine.log(LogLevel.INFO, fields) }.join()
            assertTrue(engine.flush(5_000))
        } finally {
            engine.close(5_000)
        }
        assertTrue(sink.lines.first().contains(" event=session_start"), sink.lines.first())
        return sink.lines.single { "event=probe" in it }
    }

    @Test
    fun writesOneIsoLineWithMillisOffsetLevelThreadSessionAndFieldsVerbatim() {
        val text = record(ZoneId.of("+01:00"), "event=probe recognizeMs=301.2 blocks=4")

        val match = assertNotNull(line.matchEntire(text), text)
        assertEquals("INFO", match.groupValues[1])
        assertEquals(
            "2026-12-07T20:15:03.123+01:00 INFO thread=probe_thread session=k3f9 event=probe recognizeMs=301.2 blocks=4",
            text,
        )
    }

    @Test
    fun utcKeepsANumericOffset() {
        val text = record(ZoneOffset.UTC, "event=probe")

        assertTrue(text.startsWith("2026-12-07T19:15:03.123+00:00 INFO "), text)
    }

    @Test
    fun newlinesInsideFieldsNeverSplitTheRecord() {
        val text = record(ZoneOffset.UTC, "event=probe note=a\nb\r\nc")

        assertFalse('\n' in text || '\r' in text, text)
        assertTrue(text.endsWith("event=probe note=a b  c"), text)
        assertNotNull(line.matchEntire(text))
    }
}
