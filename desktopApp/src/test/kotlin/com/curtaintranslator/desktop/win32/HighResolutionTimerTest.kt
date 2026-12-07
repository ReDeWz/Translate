package com.curtaintranslator.desktop.win32

import com.sun.jna.Native
import com.sun.jna.Platform
import org.junit.Assume
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HighResolutionTimerTest {
    private class FakeWinmm(private val beginResult: Int = 0) : HighResolutionTimer.Winmm {
        val calls = mutableListOf<String>()
        override fun timeBeginPeriod(uPeriod: Int): Int { calls += "begin $uPeriod"; return beginResult }
        override fun timeEndPeriod(uPeriod: Int): Int { calls += "end $uPeriod"; return 0 }
    }

    @Test fun manyHoldersShareOneTimerPeriodThatEndsWithTheLastIdempotentClose() {
        val winmm = FakeWinmm()
        val logs = mutableListOf<String>()
        val timer = HighResolutionTimer(winmm, log = { logs += it })
        val session = timer.acquire()
        val bench = timer.acquire(periodMs = 1)
        assertEquals(listOf("begin 1"), winmm.calls)
        session.close()
        session.close() // A second close must not release the other holder's period.
        assertEquals(listOf("begin 1"), winmm.calls)
        bench.close()
        assertEquals(listOf("begin 1", "end 1"), winmm.calls)
        bench.close()
        assertEquals(listOf("begin 1", "end 1"), winmm.calls)
        assertEquals(listOf(
            "event=timer_resolution periodMs=1 applied=true",
            "event=timer_resolution periodMs=1 applied=false",
        ), logs)

        // A later reading session raises the period again.
        timer.acquire().close()
        assertEquals(listOf("begin 1", "end 1", "begin 1", "end 1"), winmm.calls)
        assertEquals(4, logs.size)
    }

    @Test fun refusedPeriodIsLoggedAndNeverEnded() {
        val winmm = FakeWinmm(beginResult = 97) // TIMERR_NOCANDO
        val logs = mutableListOf<String>()
        val timer = HighResolutionTimer(winmm, log = { logs += it })
        val handle = timer.acquire()
        handle.close()
        assertEquals(listOf("begin 1"), winmm.calls)
        assertEquals(listOf("event=timer_resolution periodMs=1 applied=false result=97"), logs)
    }

    @Test fun windowsBindingRaisesAndRestoresThePeriod() {
        Assume.assumeTrue("winmm exists only on Windows", Platform.isWindows())
        val logs = mutableListOf<String>()
        val timer = HighResolutionTimer(Native.load("winmm", HighResolutionTimer.Winmm::class.java), log = { logs += it })
        timer.acquire().close()
        assertEquals(listOf(
            "event=timer_resolution periodMs=1 applied=true",
            "event=timer_resolution periodMs=1 applied=false",
        ), logs)
    }

    @Test fun withoutWinmmTheHandleIsANoOp() {
        val logs = mutableListOf<String>()
        val timer = HighResolutionTimer(winmm = null, log = { logs += it })
        timer.acquire().close()
        timer.acquire().apply { close(); close() }
        assertTrue(logs.isEmpty(), logs.toString())
    }
}
