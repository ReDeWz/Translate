package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.util.ReadingLog
import com.sun.jna.Native
import com.sun.jna.Platform
import com.sun.jna.win32.StdCallLibrary
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The default Windows timer ticks every ~15.6 ms, so a 1-10 ms coroutine delay lands on the next
 * tick. Holding a handle raises the process timer resolution with `timeBeginPeriod`; the period is
 * reference-counted (one begin for many holders) and ended when the last handle closes.
 *
 * Nothing is raised at class load: a reading session holds a handle only while it runs.
 */
internal class HighResolutionTimer(
    private val winmm: Winmm?,
    private val log: (String) -> Unit = { ReadingLog.event(it) },
) {
    /** The two winmm calls used here. Both return TIMERR_NOERROR (0) or TIMERR_NOCANDO (97). */
    @Suppress("FunctionName")
    interface Winmm : StdCallLibrary {
        fun timeBeginPeriod(uPeriod: Int): Int
        fun timeEndPeriod(uPeriod: Int): Int
    }

    private class Hold(var holders: Int, val applied: Boolean)
    private val holds = HashMap<Int, Hold>()

    /** Raise the resolution to [periodMs] until the returned handle closes. Closing is idempotent.
     * Without winmm (not Windows) the handle does nothing. */
    fun acquire(periodMs: Int = 1): AutoCloseable {
        require(periodMs > 0) { "periodMs must be positive" }
        val api = winmm ?: return NO_OP
        synchronized(holds) {
            val hold = holds[periodMs]
            if (hold != null) {
                hold.holders++
            } else {
                val result = api.timeBeginPeriod(periodMs)
                val applied = result == TIMERR_NOERROR
                holds[periodMs] = Hold(1, applied)
                log("event=timer_resolution periodMs=$periodMs applied=$applied" + if (applied) "" else " result=$result")
            }
        }
        return Handle(api, periodMs)
    }

    private fun release(api: Winmm, periodMs: Int) {
        synchronized(holds) {
            val hold = holds[periodMs] ?: return
            if (--hold.holders > 0) return
            holds.remove(periodMs)
            // A refused period was never raised, so there is nothing to end and no transition.
            if (!hold.applied) return
            val result = api.timeEndPeriod(periodMs)
            log("event=timer_resolution periodMs=$periodMs applied=false" + if (result == TIMERR_NOERROR) "" else " result=$result")
        }
    }

    private inner class Handle(private val api: Winmm, private val periodMs: Int) : AutoCloseable {
        private val closed = AtomicBoolean()
        override fun close() {
            if (closed.compareAndSet(false, true)) release(api, periodMs)
        }
    }

    companion object {
        private const val TIMERR_NOERROR = 0
        private val NO_OP = AutoCloseable {}

        /** The process-wide instance; winmm is loaded on the first [acquire], not at class load. */
        private val shared by lazy { HighResolutionTimer(loadWinmm()) }

        fun acquire(periodMs: Int = 1): AutoCloseable = shared.acquire(periodMs)

        private fun loadWinmm(): Winmm? {
            if (!Platform.isWindows()) return null
            return try {
                Native.load("winmm", Winmm::class.java)
            } catch (e: UnsatisfiedLinkError) {
                ReadingLog.error("timer_resolution", e)
                null
            }
        }
    }
}
