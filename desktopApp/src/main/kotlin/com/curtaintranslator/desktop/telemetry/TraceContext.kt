package com.curtaintranslator.desktop.telemetry

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ThreadContextElement

/** Thread-local trace token (`scan=<id>`) added by the log to every record emitted while it is set. */
internal object TraceContext {
    private val current = ThreadLocal<String?>()

    fun current(): String? = current.get()

    /** Installs [token] (null clears) and returns the previous one, for restoring. */
    fun swap(token: String?): String? {
        val previous = current.get()
        if (token == null) current.remove() else current.set(token)
        return previous
    }

    fun scanToken(id: Long): String = "scan=$id"
}

/**
 * Coroutine context element: while a coroutine carrying it runs on any thread, every log record emitted
 * there gets `scan=<id>`; the thread's previous trace is restored when the coroutine suspends or ends.
 */
internal class ScanTrace(val id: Long) : ThreadContextElement<String?>, AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ScanTrace>

    private val token = TraceContext.scanToken(id)

    override fun updateThreadContext(context: CoroutineContext): String? = TraceContext.swap(token)

    override fun restoreThreadContext(context: CoroutineContext, oldState: String?) {
        TraceContext.swap(oldState)
    }

    override fun toString(): String = "ScanTrace($id)"
}

/** Runs [block] on the current thread with `scan=<id>` on every record it emits, then restores the outer trace. */
internal inline fun <T> withTrace(id: Long, block: () -> T): T {
    val previous = TraceContext.swap(TraceContext.scanToken(id))
    try {
        return block()
    } finally {
        TraceContext.swap(previous)
    }
}
