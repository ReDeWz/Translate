package com.curtaintranslator.desktop.telemetry

import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * Logs every uncaught exception as `event=crash stage=<stage> type=<SimpleName> at=<own frames> cause=<...>`,
 * never its message. Threads report `stage=thread:<name>`; the EDT reaches the default handler too.
 */
internal object CrashReporter {
    private class Handler(private val previous: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(thread: Thread, error: Throwable) {
            report("thread:${thread.name}", error)
            if (previous != null) previous.uncaughtException(thread, error) else printLikeTheJvm(thread, error)
        }
    }

    /**
     * Installs the default uncaught-exception handler; call it first in `main`. The handler that was
     * installed before keeps running after the log line, otherwise the JVM's usual stderr report follows.
     * Calling it again keeps the installed handler.
     */
    @Synchronized
    fun install() {
        val current = Thread.getDefaultUncaughtExceptionHandler()
        if (current is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(current))
    }

    /** For coroutine scopes: failures of their jobs are logged under [stage] instead of reaching the thread. */
    fun coroutineHandler(stage: String): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, error -> report(stage, error) }

    /** Threads named [name], then `<name>-2`, `<name>-3`…, each with its own crash handler. */
    fun threadFactory(name: String, daemon: Boolean): ThreadFactory {
        val created = AtomicInteger()
        val handler = Handler(previous = null)
        return ThreadFactory { task ->
            val index = created.incrementAndGet()
            Thread(task, if (index == 1) name else "$name-$index").apply {
                isDaemon = daemon
                uncaughtExceptionHandler = handler
            }
        }
    }

    fun report(stage: String, error: Throwable) {
        runCatching { Telemetry.crash(stage, error) }
    }

    private fun printLikeTheJvm(thread: Thread, error: Throwable) {
        System.err.print("Exception in thread \"${thread.name}\" ")
        error.printStackTrace(System.err)
    }
}
