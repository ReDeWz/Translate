package com.curtaintranslator.desktop.telemetry

import com.curtaintranslator.desktop.capture.ReadingLogCapture
import java.awt.EventQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The test thread plays the watchdog thread: it calls [StallMonitor.tick] itself on a fake clock, so no
 * assertion depends on machine speed. The EDT tests block the real EDT with latches.
 */
class StallWatchdogTest {
    private val now = AtomicLong()
    private val lines = CopyOnWriteArrayList<String>()
    private val printed = CopyOnWriteArrayList<String>()
    private val alive = AtomicBoolean(true)

    private fun monitor(
        postToEdt: (Runnable) -> Unit = { it.run() },
        limits: (String) -> Long = { 3_000L },
    ) = StallMonitor(
        clock = now::get,
        postToEdt = postToEdt,
        log = { level, fields -> lines += "$level $fields" },
        writerAlive = alive::get,
        fallback = { printed += it },
        session = { "test" },
        limitMs = limits,
    )

    /** Runs on the EDT until [release] opens; this frame is ours, so the stall line names it. */
    private fun holdTheEdt(entered: CountDownLatch, release: CountDownLatch) {
        entered.countDown()
        release.await(10, TimeUnit.SECONDS)
    }

    private fun holdEdt(release: CountDownLatch) {
        val entered = CountDownLatch(1)
        EventQueue.invokeLater { holdTheEdt(entered, release) }
        assertTrue(entered.await(5, TimeUnit.SECONDS), "the EDT never ran the hold")
    }

    @Test
    fun anEdtStallIsLoggedOnceWithOurFramesAndOnceMoreWithItsFinalDuration() {
        val watchdog = monitor(postToEdt = EventQueue::invokeLater)
        val release = CountDownLatch(1)
        try {
            watchdog.tick() // t=0: the first probe
            SwingUtilities.invokeAndWait { } // it ran: the EDT is known and idle
            holdEdt(release)
            now.set(10); watchdog.tick() // the first probe ran in time; the next one waits behind the hold
            now.set(109); watchdog.tick() // 99 ms is not a stall
            assertTrue(lines.isEmpty(), lines.toString())
            now.set(150); watchdog.tick()
            now.set(400); watchdog.tick() // still blocked: rate-limited to one line
            now.set(600)
            release.countDown()
            SwingUtilities.invokeAndWait { } // the waiting probe runs at t=600
            now.set(610); watchdog.tick()
            now.set(700); watchdog.tick()
        } finally {
            release.countDown()
        }

        assertEquals(2, lines.size, lines.toString())
        assertTrue(lines[0].startsWith("WARN event=edt_stall ms=140 at=StallWatchdogTest.holdTheEdt:"), lines[0])
        assertEquals("WARN event=edt_stall_end ms=590", lines[1])
        assertTrue(printed.isEmpty(), printed.toString())
    }

    @Test
    fun aPauseOfTheWholeProcessIsNotCountedAsAnEdtStall() {
        val watchdog = monitor(postToEdt = EventQueue::invokeLater)
        val release = CountDownLatch(1)
        try {
            holdEdt(release)
            watchdog.tick() // t=0: the first probe waits behind the hold; the EDT is not known yet
            now.set(5_000); watchdog.tick() // the watchdog itself did not run for 5 s (sleep, debugger)
            now.set(5_050); watchdog.tick()
            assertTrue(lines.isEmpty(), lines.toString())
            now.set(5_150); watchdog.tick()
            release.countDown()
            SwingUtilities.invokeAndWait { }
        } finally {
            release.countDown()
        }

        assertEquals(listOf("WARN event=edt_stall ms=150 at=none"), lines)
    }

    @Test
    fun aBusyTokenOverItsLimitIsLoggedOnceAndOnceMoreWhenItCloses() {
        val watchdog = monitor(limits = { if (it == "ocr") 3_000L else 500L })
        val quick = watchdog.busy("coordinator")
        now.set(400)
        quick.close() // closed under its limit: never logged
        val ocr = watchdog.busy("ocr") // opened at t=400
        assertEquals(listOf(BusyComponent("ocr", 0, stalled = false)), watchdog.open())

        now.set(3_399); watchdog.tick() // open 2999 ms
        assertTrue(lines.isEmpty(), lines.toString())
        now.set(3_400); watchdog.tick()
        now.set(9_000); watchdog.tick()
        assertEquals(listOf(BusyComponent("ocr", 8_600, stalled = true)), watchdog.open())
        now.set(9_100)
        ocr.close()
        ocr.close()
        now.set(9_200); watchdog.tick()

        assertEquals(listOf("WARN event=stall component=ocr ms=3000", "WARN event=stall_end component=ocr ms=8700"), lines)
        assertTrue(watchdog.open().isEmpty())
    }

    @Test
    fun aDeadLogWriterIsReportedOnceOnStderrAndNeverThroughTheDeadLog() {
        val watchdog = monitor()
        watchdog.tick()
        assertTrue(printed.isEmpty())
        alive.set(false)
        now.set(100); watchdog.tick()
        now.set(200); watchdog.tick()

        assertEquals(1, printed.size, printed.toString())
        assertTrue(printed[0].contains(" ERROR thread=${token(Thread.currentThread().name)} session=test "), printed[0])
        assertTrue(printed[0].endsWith(" event=log_writer_dead"), printed[0])
        assertTrue(lines.isEmpty(), lines.toString())
    }

    @Test
    fun tokensAreSharedNoOpsUntilTheWatchdogStartsAndAgainAfterItCloses() {
        assertFalse(StallWatchdog.isRunning)
        val idle = StallWatchdog.busy("ocr")
        assertSame(idle, StallWatchdog.busy("coordinator"))
        idle.close()
        assertTrue(StallWatchdog.openComponents().isEmpty())

        ReadingLogCapture().use { log ->
            try {
                StallWatchdog.start()
                val token = StallWatchdog.busy("ocr")
                StallWatchdog.start() // idempotent: the same monitor still holds the token
                assertTrue(StallWatchdog.isRunning)
                assertNotSame(idle, token)
                assertEquals(listOf("ocr"), StallWatchdog.openComponents().map { it.component })
                token.close()
                assertTrue(StallWatchdog.openComponents().isEmpty())
            } finally {
                StallWatchdog.close()
                StallWatchdog.close()
            }
            assertEquals(1, log.events.count { it == "event=stall_watchdog state=started" })
            assertEquals(1, log.events.count { it == "event=stall_watchdog state=stopped" })
        }

        assertFalse(StallWatchdog.isRunning)
        assertSame(idle, StallWatchdog.busy("ocr"))
        assertTrue(StallWatchdog.openComponents().isEmpty())
    }


    /** EDT time: the probe the watchdog posted runs at the first millisecond the EDT is free. */
    private fun runEdtWhenFree(queue: ArrayDeque<Runnable>, blocked: LongRange, until: Long, watchdog: StallMonitor) {
        for (t in 0L..until) {
            now.set(t)
            if (t !in blocked) while (queue.isNotEmpty()) queue.removeFirst().run()
            if (t % TelemetryTuning.WATCHDOG_INTERVAL_MS == 0L) watchdog.tick()
        }
    }

    /** A 150 ms stall that starts just after a probe ran is caught: one probe per 100 ms tick missed it. */
    @Test
    fun anEdtStallOfOneHundredFiftyMsIsCaughtWhereverItStarts() {
        val queue = ArrayDeque<Runnable>()
        val watchdog = monitor(postToEdt = { queue.addLast(it) })
        runEdtWhenFree(queue, blocked = 110L until 260L, until = 400L, watchdog)
        assertEquals(1, lines.count { "event=edt_stall " in it }, "$lines")
        assertEquals(1, lines.count { "event=edt_stall_end " in it }, "$lines")
    }

    /** The watchdog's own tick came late: the probe already ran, late, so the stall is logged as over. */
    @Test
    fun aProbeThatRanLateBetweenTwoTicksIsLoggedAsAStallThatEnded() {
        val queue = ArrayDeque<Runnable>()
        val watchdog = monitor(postToEdt = { queue.addLast(it) })
        watchdog.tick() // t=0: posted
        now.set(105); queue.removeFirst().run()
        now.set(110); watchdog.tick()
        assertEquals(listOf("WARN event=edt_stall ms=105 at=none", "WARN event=edt_stall_end ms=105"), lines.toList())

        lines.clear()
        now.set(170); queue.removeFirst().run() // 60 ms late: not a stall
        now.set(180); watchdog.tick()
        assertTrue(lines.isEmpty(), "$lines")
    }

    /** A probe that waited through a process pause (sleep, debugger) is not a stall, even when it ran first. */
    @Test
    fun aProbeThatRanLateAcrossAProcessPauseIsNotAStall() {
        val queue = ArrayDeque<Runnable>()
        val watchdog = monitor(postToEdt = { queue.addLast(it) })
        watchdog.tick()
        now.set(5_000); queue.removeFirst().run()
        now.set(5_010); watchdog.tick() // the first tick after a 5 s pause
        assertTrue(lines.isEmpty(), "$lines")
    }

    /** A token open across a process pause is timed again from the pause, like the EDT probe. */
    @Test
    fun aTokenOpenAcrossAProcessPauseIsTimedAgainFromThePause() {
        val watchdog = monitor()
        watchdog.tick()
        val token = watchdog.busy(TelemetryTuning.COMPONENT_OCR)
        now.set(100); watchdog.tick()
        now.set(10_100); watchdog.tick() // the machine slept 10 s with the OCR request in flight
        now.set(10_150); watchdog.tick()
        assertTrue(lines.isEmpty(), "a pause reported as a stuck OCR request: $lines")

        for (t in 10_600L..13_100L step 500L) {
            now.set(t)
            watchdog.tick()
        }
        now.set(13_200); token.close()
        assertEquals(
            listOf("WARN event=stall component=ocr ms=3000", "WARN event=stall_end component=ocr ms=3100"),
            lines.toList(),
        )
    }

    /** Nested steps (tracking, then show) open tokens of the same component: one busy component, one stall. */
    @Test
    fun nestedTokensOfOneComponentAreOneBusyComponentAndOneStall() {
        val watchdog = monitor()
        val outer = watchdog.busy(TelemetryTuning.COMPONENT_COORDINATOR)
        now.set(10)
        val inner = watchdog.busy(TelemetryTuning.COMPONENT_COORDINATOR)
        val ocr = watchdog.busy(TelemetryTuning.COMPONENT_OCR)
        now.set(3_500); watchdog.tick()
        assertEquals(
            listOf(BusyComponent("coordinator", 3_500, stalled = true), BusyComponent("ocr", 3_490, stalled = true)),
            watchdog.open(),
        )
        inner.close(); outer.close(); ocr.close()
        assertEquals(
            listOf(
                "WARN event=stall component=coordinator ms=3500", "WARN event=stall component=ocr ms=3490",
                "WARN event=stall_end component=coordinator ms=3500", "WARN event=stall_end component=ocr ms=3490",
            ),
            lines.toList(),
        )
    }

    /** Nested steps opened in the same millisecond: the outer one is still the watched one, in every trial. */
    @Test
    fun nestedTokensOpenedInTheSameMillisecondLogOneStall() {
        repeat(200) { trial ->
            lines.clear()
            now.set(0)
            val watchdog = monitor()
            val outer = watchdog.busy(TelemetryTuning.COMPONENT_COORDINATOR)
            val inner = watchdog.busy(TelemetryTuning.COMPONENT_COORDINATOR)
            now.set(3_000); watchdog.tick()
            now.set(3_400); inner.close()
            now.set(3_420); watchdog.tick()
            now.set(3_430); outer.close()
            assertEquals(
                listOf("WARN event=stall component=coordinator ms=3000", "WARN event=stall_end component=coordinator ms=3430"),
                lines.toList(),
                "trial $trial",
            )
        }
    }
}
