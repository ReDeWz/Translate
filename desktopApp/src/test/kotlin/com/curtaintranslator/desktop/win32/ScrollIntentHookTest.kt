package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.capture.ScrollIntentSignal
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScrollIntentHookTest {
    /** Models a hook thread that reaches GetMessage (and so WM_QUIT) only 400 ms after the request. */
    private class SlowQuitLoop : HookLoop {
        private val quit = CountDownLatch(1)
        override val thread = Thread { quit.await(); Thread.sleep(400) }.apply { isDaemon = true }
        override fun requestQuit() = quit.countDown()
    }

    private inline fun elapsedMs(block: () -> Unit): Long {
        val start = System.nanoTime()
        block()
        return (System.nanoTime() - start) / 1_000_000
    }

    @Test fun rescanReusesTheHookAndClosingTheCurtainNeverWaitsForItsThread() {
        val loops = mutableListOf<SlowQuitLoop>()
        val hook = ScrollIntentHook { SlowQuitLoop().also { loops += it } }
        val signal = hook.start() // Curtain activation.
        var again: ScrollIntentSignal? = null
        val rescan = elapsedMs { again = hook.start() } // What triggerScan does on every rescan.
        assertTrue(rescan < 50, "Rescan blocked for $rescan ms")
        assertSame(signal, again)
        assertEquals(1, loops.size)
        val stop = elapsedMs { hook.stop() } // Curtain closed.
        assertTrue(stop < 50, "Stopping blocked for $stop ms")
        assertTrue(loops.single().thread.isAlive, "The hook thread finishes on its own")
        hook.close()
    }

    @Test fun inputWithoutHookCallbacksMarksTheHookDeadOnceAndACallbackRevivesIt() {
        val signal = ScrollIntentSignal().apply { installed = true }
        val logs = mutableListOf<String>()
        val liveness = HookLiveness(signal, deadAfterMs = 5_000, log = { logs += it })
        liveness.callback(1_000)
        signal.record()
        liveness.check(6_000)
        assertTrue(signal.installed)
        liveness.check(6_001) // The system saw input 5,001 ms after the last callback.
        assertFalse(signal.installed)
        assertFalse(signal.recent(System.nanoTime()), "A dead hook must not keep the probes fast")
        liveness.check(9_000)
        liveness.callback(9_500)
        assertTrue(signal.installed)
        liveness.check(20_000)
        assertFalse(signal.installed)
        assertEquals(listOf("event=scroll_hook alive=false silentMs=5001"), logs)
        // GetTickCount wraps after 49.7 days; 201 ms across the wrap is still alive.
        val wrapped = ScrollIntentSignal().apply { installed = true }
        HookLiveness(wrapped, log = { error("unexpected") }).apply {
            callback(Int.MAX_VALUE - 100)
            check(Int.MIN_VALUE + 100)
        }
        assertTrue(wrapped.installed)
        // After the curtain stops, a late callback cannot reinstall the signal.
        val stopped = ScrollIntentSignal().apply { installed = true }
        HookLiveness(stopped, active = { false }, log = {}).apply {
            callback(0); check(10_000); callback(10_001)
        }
        assertFalse(stopped.installed)
    }

    @Test fun classifiesVerticalAndHorizontalWheelButNotOtherMouseMessages() {
        assertTrue(isWheelIntent(0x020A))
        assertTrue(isWheelIntent(0x020E))
        assertFalse(isWheelIntent(0x0200)) // Move
        assertFalse(isWheelIntent(0x0201)) // Button down
    }

    @Test fun classifiesOnlyNavigationKeyDowns() {
        val navigation = intArrayOf(0x21, 0x22, 0x26, 0x28, 0x20, 0x24, 0x23)
        for (vk in navigation) {
            assertTrue(isNavigationIntent(0x0100) { vk }, "WM_KEYDOWN: $vk")
            assertTrue(isNavigationIntent(0x0104) { vk }, "WM_SYSKEYDOWN: $vk")
            assertFalse(isNavigationIntent(0x0101) { error("Key-up data must not be read") })
            assertFalse(isNavigationIntent(0x0105) { error("Key-up data must not be read") })
        }
        for (vk in intArrayOf(0x41, 0x0D, 0x10, 0x25, 0x27)) {
            assertFalse(isNavigationIntent(0x0100) { vk })
        }
    }
}
