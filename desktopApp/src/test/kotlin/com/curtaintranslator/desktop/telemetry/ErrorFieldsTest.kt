package com.curtaintranslator.desktop.telemetry

import java.io.IOException
import java.util.Optional
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ErrorFieldsTest {
    private fun thrownThroughTheJdk(): Throwable = runCatching {
        Optional.of(1).map<Int> { throw IllegalStateException("secret C:\\Users\\me\\key=abc") }
    }.exceptionOrNull()!!

    private fun deep(n: Int): Nothing = if (n == 0) throw IOException("secret body") else deep(n - 1)

    @Test
    fun describesTypeOwnFramesAndCauseButNeverTheMessage() {
        val wrapped = RuntimeException("secret wrapper", thrownThroughTheJdk())

        val fields = ErrorFields.describe(wrapped)

        assertTrue(fields.startsWith("type=RuntimeException at=ErrorFieldsTest."), fields)
        assertTrue(fields.endsWith(" cause=IllegalStateException"), fields)
        assertFalse("secret" in fields || "C:" in fields || "key=abc" in fields, fields)
        val frames = fields.substringAfter(" at=").substringBefore(" cause=").split('<')
        assertTrue(frames.size in 1..5, fields)
        assertTrue(frames.all { Regex("""[A-Za-z0-9_$]+\.[A-Za-z0-9_$<>-]+:-?\d+""").matches(it) }, fields)
        assertFalse(frames.any { it.startsWith("Optional.") || it.startsWith("Method.") }, fields)
    }

    @Test
    fun keepsAtMostFiveOwnFramesFromTheThrowSite() {
        val error = runCatching { deep(12) }.exceptionOrNull()!!

        val frames = ErrorFields.describe(error).substringAfter(" at=").substringBefore(" cause=").split('<')

        assertEquals(5, frames.size)
        assertTrue(frames.all { it.startsWith("ErrorFieldsTest.deep:") }, frames.toString())
        assertTrue(ErrorFields.describe(error).endsWith(" cause=none"))
    }

    @Test
    fun usesTheCauseFramesWhenTheOuterThrowableHasNoneOfOurs() {
        val inner = thrownThroughTheJdk()
        val outer = RuntimeException("secret").apply { stackTrace = arrayOf(StackTraceElement("java.lang.Thread", "run", null, 1)) }
        outer.initCause(inner)

        val fields = ErrorFields.describe(outer)

        assertTrue(fields.contains(" at=ErrorFieldsTest."), fields)
    }

    @Test
    fun noOwnFramesAnywhereIsReportedAsNone() {
        val bare = IllegalArgumentException("secret").apply { stackTrace = emptyArray() }

        assertEquals("type=IllegalArgumentException at=none cause=none", ErrorFields.describe(bare))
    }
}
