package com.curtaintranslator.desktop.win32

import com.curtaintranslator.desktop.util.ReadingLog
import com.sun.jna.LastErrorException
import com.sun.jna.Native
import java.util.concurrent.ConcurrentHashMap

/**
 * Win32 calls report failure through their result plus GetLastError. JNA keeps each thread's last
 * error from its most recent native call, so it must be read right after the call, before any other
 * native call replaces it. Failures are logged as `event=win32_error call=<name> code=<n>`: metadata
 * only, at most once per call name per [intervalMs], so a call repeated on every repaint or message
 * cannot flood the log.
 */
internal open class Win32ErrorLog(
    private val log: (String) -> Unit = { ReadingLog.event(it) },
    private val error: (String, Throwable) -> Unit = { stage, e -> ReadingLog.error(stage, e) },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val lastError: () -> Int = Native::getLastError,
    private val clearLastError: () -> Unit = { Native.setLastError(0) },
    private val intervalMs: Long = 60_000,
) {
    private val lastLogged = ConcurrentHashMap<String, Long>()

    /** Log [code] for [call] unless that call already logged within the interval. */
    fun report(call: String, code: Int): Boolean {
        if (!due(call)) return false
        log("event=win32_error call=$call code=$code")
        return true
    }

    /** Capture and log this thread's last error right after [call] reported failure through its
     * result. Allocation-free, for hot paths such as strip blits. */
    fun failed(call: String): Int = lastError().also { report(call, it) }

    /** A binding failure (missing export, linkage) is logged by stage under the same rate limit. */
    fun exception(stage: String, e: Throwable) {
        if (due("exception:$stage")) error(stage, e)
    }

    /**
     * Run one Win32 call. When [failed] accepts its result, the thread's last error is captured,
     * logged and handed to [onFailure] (even when the log line itself is rate-limited). A
     * [LastErrorException] from a binding declared to throw it is logged with its code and rethrown.
     */
    fun <T> call(name: String, failed: (T) -> Boolean, onFailure: (Int) -> Unit = {}, block: () -> T): T {
        val result = try {
            block()
        } catch (e: LastErrorException) {
            report(name, e.errorCode)
            throw e
        }
        if (failed(result)) onFailure(this.failed(name))
        return result
    }

    /** For calls such as SetWindowLong whose zero result is also a valid value: the last error is
     * cleared first, and zero counts as a failure only when the call then set an error code. */
    fun callZeroAmbiguous(name: String, block: () -> Int): Int {
        clearLastError()
        return call(name, { it == 0 && lastError() != 0 }, block = block)
    }

    private fun due(key: String): Boolean {
        val now = nowMs()
        var due = false
        lastLogged.compute(key) { _, previous ->
            if (previous == null || now - previous >= intervalMs) now.also { due = true } else previous
        }
        return due
    }
}

/** The process-wide Win32 error log. */
internal object Win32Errors : Win32ErrorLog()
