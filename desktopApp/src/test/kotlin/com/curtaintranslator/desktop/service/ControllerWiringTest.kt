package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.shutdownHook
import com.curtaintranslator.desktop.ui.controlWindowScope
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Waits for lines on the `curtain.reading` listener logger, which the logging thread publishes synchronously
 * when the record is accepted: no flush and no sleep.
 */
internal class LogWatch : AutoCloseable {
    private val logger = Logger.getLogger("curtain.reading")
    private val pending = LinkedBlockingQueue<String>()
    val lines = CopyOnWriteArrayList<String>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) {
            lines += record.message
            pending.put(record.message)
        }
        override fun flush() = Unit
        override fun close() = Unit
    }

    init { logger.addHandler(handler) }

    /** The first line from now on that matches [predicate], waiting at most [timeoutMs]. */
    fun await(timeoutMs: Long = 5_000, predicate: (String) -> Boolean): String {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val line = pending.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                ?: fail("no matching log line within $timeoutMs ms; saw $lines")
            if (predicate(line)) return line
        }
    }

    override fun close() = logger.removeHandler(handler)
}

class ControllerWiringTest {
    @Test
    fun everyScopeTheAppCreatesLogsAnEscapedFailureUnderItsStageAndKeepsRunning() = runBlocking {
        val controller = controllerScope()
        val scopes = listOf(
            "controller" to controller,
            "curtain_epoch" to curtainEpochScope(controller, EmptyCoroutineContext),
            "control_window" to controlWindowScope(),
        )
        try {
            for ((stage, scope) in scopes) {
                LogWatch().use { log ->
                    scope.launch { throw IllegalStateException("secret-$stage") }.join()
                    val line = log.await { it.startsWith("event=crash stage=$stage ") }
                    assertTrue("type=IllegalStateException at=ControllerWiringTest" in line, line)
                    assertFalse("secret" in line, line)
                    // The scope survives the failure: a later coroutine still runs.
                    var ran = false
                    scope.launch { ran = true }.join()
                    assertTrue(ran && scope.isActive, stage)
                    assertEquals(1, log.lines.count { it.startsWith("event=crash ") }, log.lines.toString())
                }
            }
        } finally {
            scopes.forEach { (_, scope) -> scope.cancel() }
        }
    }

    @Test
    fun theShutdownHookClosesTheControllerBeforeFlushingTheLog() {
        val order = CopyOnWriteArrayList<String>()
        val hook = shutdownHook(close = { order += "close" }, flush = { order += "flush" })
        assertEquals("curtain-shutdown-hook", hook.name)
        assertFalse(hook.isDaemon, "the JVM waits for a shutdown hook either way; a daemon hook would read as optional")
        hook.start()
        hook.join(5_000)
        assertEquals(listOf("close", "flush"), order)
    }

    @Test
    fun aControllerThatFailsToCloseIsLoggedAndTheLogIsStillFlushed() {
        val order = CopyOnWriteArrayList<String>()
        LogWatch().use { log ->
            val hook = shutdownHook(close = { order += "close"; throw IllegalStateException("secret") }, flush = { order += "flush" })
            hook.start()
            hook.join(5_000)
            val line = log.await { it.startsWith("event=error stage=shutdown ") }
            assertTrue("type=IllegalStateException" in line && "secret" !in line, line)
            assertTrue(log.lines.none { it.startsWith("event=crash ") }, log.lines.toString())
        }
        assertEquals(listOf("close", "flush"), order)
    }
}
