package com.curtaintranslator.desktop.telemetry

import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** The log closes only after the app's own shutdown hook finished, or after a bounded wait for it. */
class TelemetryShutdownTest {
    @Test fun closesAfterTheAppHookFinished() {
        val order = mutableListOf<String>()
        val release = CountDownLatch(1)
        val app = Thread {
            release.await(5, TimeUnit.SECONDS)
            synchronized(order) { order += "app" }
        }.apply { start() }
        val log = Thread { closeAfterAppHooks(listOf(app), waitMs = 5_000) { synchronized(order) { order += "log" } } }
            .apply { start() }
        Thread.sleep(50) // the log hook must still be waiting for the app hook
        assertEquals(emptyList(), synchronized(order) { order.toList() })
        release.countDown()
        log.join(5_000)
        assertEquals(listOf("app", "log"), order)
    }

    @Test fun aHangingAppHookOnlyDelaysTheCloseByTheBoundedWait() {
        val hang = CountDownLatch(1)
        val app = Thread { hang.await() }.apply { isDaemon = true; start() }
        var closed = false
        val start = System.nanoTime()
        closeAfterAppHooks(listOf(app), waitMs = 100) { closed = true }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue(closed)
        assertTrue(elapsedMs in 90..2_000, "waited $elapsedMs ms") // join() may return a tick early
        hang.countDown()
    }

    @Test fun noAppHookClosesAtOnce() {
        var closed = false
        closeAfterAppHooks(emptyList(), waitMs = 5_000) { closed = true }
        assertTrue(closed)
    }


    /** The JVM starts its hooks one by one in no fixed order: the log hook may run before the app hook started. */
    @Test fun waitsForAnAppHookTheJvmHasNotStartedYet() {
        val order = Collections.synchronizedList(mutableListOf<String>())
        val app = Thread { order += "app" }
        val log = Thread { closeAfterAppHooks(listOf(app), waitMs = 2_000) { order += "log" } }.apply { start() }
        Thread.sleep(50) // the log hook is already waiting; only now is the app hook started
        app.start()
        log.join(5_000)
        app.join(5_000)
        assertEquals(listOf("app", "log"), order.toList(), "the log closed before the app hook logged its last line")
    }

    @Test fun anAppHookThatNeverStartsOnlyDelaysTheCloseByTheBoundedWait() {
        var closed = false
        val started = System.nanoTime()
        closeAfterAppHooks(listOf(Thread { }), waitMs = 100) { closed = true }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(closed)
        assertTrue(elapsedMs in 90..2_000, "waited $elapsedMs ms")
    }
}
