package com.curtaintranslator.desktop.telemetry

import java.util.concurrent.CopyOnWriteArrayList
import javax.swing.SwingUtilities
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class CrashReporterTest {
    private fun crashLines(stagePrefix: String): List<String> {
        assertTrue(Telemetry.flush(5_000))
        return Telemetry.recentErrors(50).filter { "event=crash stage=$stagePrefix" in it }
    }

    @Test
    fun threadsFromTheFactoryLogTheirCrashWithOwnFramesAndNoMessage() {
        val factory = CrashReporter.threadFactory("crash-probe", daemon = true)
        val first = factory.newThread { throw IllegalStateException("secret-crash-message") }
        val second = factory.newThread { }

        assertEquals("crash-probe", first.name)
        assertEquals("crash-probe-2", second.name)
        assertTrue(first.isDaemon)
        first.start()
        first.join(5_000)

        val line = crashLines("thread:crash-probe ").single()
        assertTrue(" ERROR thread=crash-probe " in line, line)
        assertTrue("type=IllegalStateException at=CrashReporterTest." in line && line.endsWith(" cause=none"), line)
        assertFalse("secret" in line, line)
    }

    @Test
    fun installedDefaultHandlerLogsThreadAndEdtCrashesAndKeepsThePreviousHandler() {
        val original = Thread.getDefaultUncaughtExceptionHandler()
        val previous = CopyOnWriteArrayList<String>()
        Thread.setDefaultUncaughtExceptionHandler { t, e -> previous += "${t.name}:${e.javaClass.simpleName}" }
        try {
            CrashReporter.install()
            val installed = Thread.getDefaultUncaughtExceptionHandler()
            CrashReporter.install()
            assertSame(installed, Thread.getDefaultUncaughtExceptionHandler(), "install wrapped itself twice")

            Thread({ throw UnsupportedOperationException("secret") }, "plain crash").apply { start() }.join(5_000)
            SwingUtilities.invokeLater { throw ArithmeticException("secret") }
            SwingUtilities.invokeAndWait { }

            assertEquals(1, crashLines("thread:plain_crash ").count { "type=UnsupportedOperationException" in it })
            assertTrue(crashLines("thread:AWT-EventQueue-").any { "type=ArithmeticException at=CrashReporterTest." in it })
            assertTrue("plain crash:UnsupportedOperationException" in previous, previous.toString())
            assertTrue(previous.any { it.startsWith("AWT-EventQueue") && it.endsWith(":ArithmeticException") }, previous.toString())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(original)
        }
    }

    @Test
    fun coroutineHandlerLogsUnderItsStage() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CrashReporter.coroutineHandler("probe_scope"))
        scope.launch { throw IllegalArgumentException("secret") }.join()
        scope.cancel()

        val line = crashLines("probe_scope ").single()
        assertTrue("type=IllegalArgumentException at=CrashReporterTest" in line, line)
        assertFalse("secret" in line, line)
    }
}
