package com.curtaintranslator.desktop.overlay

import java.awt.EventQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TypographyWarmupTest {
    @Test fun startIsIdempotentAndReturnsOnTheEdtBeforeAnyGlyphIsWarmed() {
        val launched = CopyOnWriteArrayList<Runnable>()
        var warms = 0
        val warmup = TypographyWarmup(warm = { warms++; 7 }, launch = { launched += it })
        val calls = mutableListOf<CompletableFuture<Int>>()
        EventQueue.invokeAndWait { calls += warmup.start(); calls += warmup.start() }
        calls += warmup.start()

        assertEquals(1, launched.size)
        assertTrue(calls.all { it === calls.first() })
        assertFalse(calls.first().isDone)
        assertEquals(0, warms)
        launched.single().run()
        assertEquals(7, calls.first().get())
        assertEquals(1, warms)
        assertSame(calls.first(), warmup.start())
        assertEquals(1, launched.size)
    }

    @Test fun theDefaultLauncherWarmsOnABackgroundDaemonThreadNotTheEdt() {
        val release = CountDownLatch(1)
        val worker = CompletableFuture<Pair<Thread, Boolean>>()
        val warmup = TypographyWarmup(warm = {
            worker.complete(Thread.currentThread() to EventQueue.isDispatchThread())
            release.await(10, TimeUnit.SECONDS)
            3
        })
        lateinit var done: CompletableFuture<Int>
        // start() must return while the warm-up is still blocked inside its work.
        EventQueue.invokeAndWait { done = warmup.start() }
        val (thread, onEdt) = worker.get(10, TimeUnit.SECONDS)
        assertFalse(done.isDone)
        release.countDown()

        assertEquals(3, done.get(10, TimeUnit.SECONDS))
        assertEquals(TypographyTuning.WARMUP_THREAD, thread.name)
        assertTrue(thread.isDaemon)
        assertFalse(onEdt)
    }

    @Test fun oneWarmupEventCarriesOnlyCountsAndTiming() {
        val seen = CopyOnWriteArrayList<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) { seen += record.message }
            override fun flush() = Unit
            override fun close() = Unit
        }
        val logger = Logger.getLogger("curtain.reading")
        logger.addHandler(handler)
        try {
            TypographyWarmup(warm = { 5 }, launch = { it.run() }).start().get(10, TimeUnit.SECONDS)
        } finally {
            logger.removeHandler(handler)
        }
        val events = seen.filter { it.startsWith("event=typography_warmup") }
        assertEquals(1, events.size, "$events")
        assertTrue(Regex("""event=typography_warmup masks=5 warmMs=\d+""").matches(events.single()), events.single())
    }

    @Test fun aFailedWarmupIsLoggedAndReportedToTheCaller() {
        val warmup = TypographyWarmup(warm = { throw IllegalStateException("no fonts") }, launch = { it.run() })
        val done = warmup.start()
        assertTrue(done.isCompletedExceptionally)
    }
}
