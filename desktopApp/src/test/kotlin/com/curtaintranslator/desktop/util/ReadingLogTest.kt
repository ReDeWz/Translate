package com.curtaintranslator.desktop.util

import com.curtaintranslator.desktop.telemetry.Telemetry
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ReadingLogTest {
    @Test
    fun oldCallsStillCompileAndLandInTheSessionFileUnderTheConfiguredDirectory() {
        val marker = UUID.randomUUID().toString().replace("-", "").take(12)
        val reference: (String) -> Unit = ReadingLog::event

        ReadingLog.event("event=compat marker=$marker")
        reference("event=compat_ref marker=$marker")
        ReadingLog.error("compat_stage", IllegalStateException("secret-$marker"))
        ReadingLog.error("compat_reason", "Bad Reason!")
        ReadingLog.warn("compat_warn", "slow_path")
        assertTrue(Telemetry.flush(5_000))

        val file = assertNotNull(Telemetry.currentFile)
        val dir = File(System.getProperty("curtain.log.dir")).canonicalFile
        assertEquals(dir, file.canonicalFile.parentFile)
        val text = file.readText(Charsets.UTF_8)
        assertTrue(" INFO " in text.lines().single { "event=compat marker=$marker" in it })
        assertTrue(text.lines().any { it.endsWith("event=compat_ref marker=$marker") })
        val error = text.lines().single { "stage=compat_stage" in it }
        assertTrue(" ERROR " in error && "event=error stage=compat_stage type=IllegalStateException at=ReadingLogTest." in error, error)
        assertTrue(error.endsWith(" cause=none"), error)
        assertFalse("secret" in text, "an exception message reached the log")
        assertTrue(text.lines().any { it.endsWith("event=error stage=compat_reason reason=bad_reason_") })
        assertTrue(text.lines().any { " WARN " in it && it.endsWith("event=warn stage=compat_warn reason=slow_path") })
    }

    @Test
    fun listenersOnTheReadingLoggerStillSeeTheRawFieldsSynchronously() {
        val seen = CopyOnWriteArrayList<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { seen += record.message }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger("curtain.reading")
        logger.addHandler(handler)
        try {
            ReadingLog.event("event=tap_probe value=1")
        } finally {
            logger.removeHandler(handler)
        }

        assertEquals(listOf("event=tap_probe value=1"), seen.filter { it.startsWith("event=tap_probe") })
        assertFalse(logger.useParentHandlers, "records must not be duplicated to the console handler")
    }
}
