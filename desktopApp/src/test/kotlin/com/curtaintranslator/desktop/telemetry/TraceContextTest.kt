package com.curtaintranslator.desktop.telemetry

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraceContextTest {
    @Test
    fun scanTraceFollowsItsCoroutineAcrossDispatcherSwitchesAndIsAbsentOutside() {
        val sink = MemorySink()
        val engine = LogEngine(testSettings(), "trce", sink, "event=session_start")
        try {
            runBlocking(ScanTrace(42)) {
                engine.log(LogLevel.INFO, "event=traced step=start")
                withContext(Dispatchers.Default) {
                    yield()
                    engine.log(LogLevel.INFO, "event=traced step=default")
                    withContext(Dispatchers.IO) { engine.log(LogLevel.INFO, "event=traced step=io") }
                }
                engine.log(LogLevel.INFO, "event=traced step=back")
            }
            engine.log(LogLevel.INFO, "event=untraced step=after")
            assertTrue(engine.flush(5_000))
        } finally {
            engine.close(5_000)
        }

        val traced = sink.lines.filter { "event=traced" in it }
        assertEquals(4, traced.size)
        assertTrue(traced.all { " session=trce scan=42 event=traced " in it }, traced.joinToString("\n"))
        assertTrue(traced.any { "thread=DefaultDispatcher-worker-" in it }, traced.joinToString("\n"))
        val untraced = sink.lines.single { "event=untraced" in it }
        assertTrue(" session=trce event=untraced" in untraced && "scan=" !in untraced, untraced)
    }

    @Test
    fun pooledThreadsDoNotKeepAFinishedTrace() = runBlocking {
        coroutineScope {
            (1..32).map { id -> async(Dispatchers.Default + ScanTrace(id.toLong())) { yield(); TraceContext.current() } }.awaitAll()
        }.forEachIndexed { index, token -> assertEquals("scan=${index + 1}", token) }

        val leftovers = coroutineScope {
            (1..64).map { async(Dispatchers.Default) { yield(); TraceContext.current() } }.awaitAll()
        }
        assertTrue(leftovers.all { it == null }, leftovers.toString())
        assertNull(TraceContext.current())
    }

    @Test
    fun withTraceTagsAPlainThreadAndRestoresTheOuterTrace() {
        var inner: String? = "unset"
        var nested: String? = "unset"
        var outer: String? = "unset"
        thread(name = "plain") {
            withTrace(7) {
                inner = TraceContext.current()
                withTrace(8) { nested = TraceContext.current() }
                outer = TraceContext.current()
            }
        }.join()

        assertEquals("scan=7", inner)
        assertEquals("scan=8", nested)
        assertEquals("scan=7", outer)
        assertNull(TraceContext.current())
    }
}
