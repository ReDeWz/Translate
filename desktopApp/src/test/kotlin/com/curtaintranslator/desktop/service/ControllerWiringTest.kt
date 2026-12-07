package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.shutdownHook
import com.curtaintranslator.desktop.translation.ProviderErrorKind
import com.curtaintranslator.desktop.translation.ProviderHealth
import com.curtaintranslator.desktop.translation.ProviderReply
import com.curtaintranslator.desktop.translation.ReportingTranslationProvider
import com.curtaintranslator.desktop.translation.TranslationEngineType.DEEPL_API
import com.curtaintranslator.desktop.translation.TranslationEngineType.FAST_WEB
import com.curtaintranslator.desktop.ui.controlWindowScope
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Waits for lines on the `curtain.reading` listener logger, which the logging thread publishes synchronously
 * when the record is accepted: no flush and no sleep.
 */
internal class LogWatch : AutoCloseable {
    private val logger = Logger.getLogger("curtain.reading")
    private val pending = LinkedBlockingQueue<String>()
    val lines = CopyOnWriteArrayList<String>()
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) {
            lines += record.message
            pending.put(record.message)
        }
        override fun flush() = Unit
        override fun close() = Unit
    }

    init { logger.addHandler(handler) }

    /** The first line from now on that matches [predicate], waiting at most [timeoutMs]. */
    fun await(timeoutMs: Long = 5_000, predicate: (String) -> Boolean): String {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            val line = pending.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                ?: fail("no matching log line within $timeoutMs ms; saw $lines")
            if (predicate(line)) return line
        }
    }

    override fun close() = logger.removeHandler(handler)
}

/** Stands in for the one Fast Web instance the app keeps: refuses with [refusing] until it is cleared. */
private class LifetimeProvider : ReportingTranslationProvider {
    @Volatile var refusing: ProviderErrorKind? = ProviderErrorKind.AUTH
    val calls = CopyOnWriteArrayList<List<String>>()
    val warmUps = CopyOnWriteArrayList<String>()

    override suspend fun translateReporting(texts: List<String>, sourceLang: String, targetLang: String): ProviderReply {
        calls += texts
        return refusing?.let { refusal(it, 403) } ?: ProviderReply(texts.associateWith { "en:$it" })
    }

    override suspend fun warmUp() { warmUps += Thread.currentThread().name }
}

@OptIn(ExperimentalCoroutinesApi::class)
class ControllerWiringTest {
    private val route = TranslationRoute("es", "en", FAST_WEB)

    /** A queue whose Fast Web provider stopped on a final failure, with the demand it keeps queued. */
    private fun TestScope.stoppedFastWeb(): Triple<TranslationQueue, LifetimeProvider, MutableMap<String, String>> {
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0)
        val fastWeb = LifetimeProvider()
        val values = mutableMapOf<String, String>()
        backgroundScope.launch { queue.resolve(route, fastWeb, listOf("hola")) { values += it } }
        runCurrent()
        assertEquals(ProviderHealth.Failed(ProviderErrorKind.AUTH), queue.health.value[FAST_WEB])
        fastWeb.refusing = null
        return Triple(queue, fastWeb, values)
    }

    @Test
    fun aCurtainStartLetsTheLifetimeFastWebProviderRecoverAndWarmsTheFirstSessionOnly() = runTest {
        val (queue, fastWeb, values) = stoppedFastWeb()
        val providers = SessionProviders(backgroundScope, queue, fastWeb, warmContext = EmptyCoroutineContext)

        providers.curtainStarted()
        runCurrent()
        assertEquals(ProviderHealth.Ok, queue.health.value[FAST_WEB])
        assertEquals(mapOf("hola" to "en:hola"), values, "the stopped demand was not retried")

        val first = providers.forSession(DesktopCurtainState())
        assertSame(fastWeb, first)
        assertTrue(fastWeb.warmUps.isEmpty(), "the warm-up ran on the caller (the EDT)")
        runCurrent()
        assertEquals(1, fastWeb.warmUps.size)
        assertSame(fastWeb, providers.forSession(DesktopCurtainState()))
        runCurrent()
        assertEquals(1, fastWeb.warmUps.size, "a rescan warmed the provider again")
    }

    @Test
    fun aForcedRescanOrANewKeyOrModelLetsAStoppedProviderTryAgainWithoutAWarmUp() = runTest {
        val (queue, fastWeb, values) = stoppedFastWeb()
        val providers = SessionProviders(backgroundScope, queue, fastWeb, warmContext = EmptyCoroutineContext)

        providers.retryStopped()
        runCurrent()
        assertEquals(ProviderHealth.Ok, queue.health.value[FAST_WEB])
        assertEquals(mapOf("hola" to "en:hola"), values)
        assertSame(fastWeb, providers.forSession(DesktopCurtainState()))
        runCurrent()
        assertTrue(fastWeb.warmUps.isEmpty())
        // Keyed engines still get a new instance per session, as before.
        val deepL = DesktopCurtainState(engineType = DEEPL_API, deepLApiKey = "k")
        assertNotSame(providers.forSession(deepL), providers.forSession(deepL))
    }

    @Test
    fun warmStartsRunOffTheCallerAndEachStepRunsEvenWhenAnotherFails() = runTest {
        val ran = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob() +
            CoroutineExceptionHandler { _, _ -> ran += "failure logged" })
        launchWarmStarts(scope, EmptyCoroutineContext,
            { ran += "cache" },
            { throw IllegalStateException("typography") },
            { ran += "ocr" },
        )
        assertTrue(ran.isEmpty(), "a warm start ran on the caller (the EDT)")
        runCurrent()
        assertEquals(setOf("cache", "failure logged", "ocr"), ran.toSet())
    }

    @Test
    fun everyScopeTheAppCreatesLogsAnEscapedFailureUnderItsStageAndKeepsRunning() = runBlocking {
        val controller = controllerScope()
        val scopes = listOf(
            "controller" to controller,
            "curtain_epoch" to curtainEpochScope(controller, EmptyCoroutineContext),
            "control_window" to controlWindowScope(),
        )
        try {
            for ((stage, scope) in scopes) {
                LogWatch().use { log ->
                    scope.launch { throw IllegalStateException("secret-$stage") }.join()
                    val line = log.await { it.startsWith("event=crash stage=$stage ") }
                    assertTrue("type=IllegalStateException at=ControllerWiringTest" in line, line)
                    assertFalse("secret" in line, line)
                    // The scope survives the failure: a later coroutine still runs.
                    var ran = false
                    scope.launch { ran = true }.join()
                    assertTrue(ran && scope.isActive, stage)
                    assertEquals(1, log.lines.count { it.startsWith("event=crash ") }, log.lines.toString())
                }
            }
        } finally {
            scopes.forEach { (_, scope) -> scope.cancel() }
        }
    }

    @Test
    fun theShutdownHookClosesTheControllerBeforeFlushingTheLog() {
        val order = CopyOnWriteArrayList<String>()
        val hook = shutdownHook(close = { order += "close" }, flush = { order += "flush" })
        assertEquals("curtain-shutdown-hook", hook.name)
        assertFalse(hook.isDaemon, "the JVM waits for a shutdown hook either way; a daemon hook would read as optional")
        hook.start()
        hook.join(5_000)
        assertEquals(listOf("close", "flush"), order)
    }

    @Test
    fun aControllerThatFailsToCloseIsLoggedAndTheLogIsStillFlushed() {
        val order = CopyOnWriteArrayList<String>()
        LogWatch().use { log ->
            val hook = shutdownHook(close = { order += "close"; throw IllegalStateException("secret") }, flush = { order += "flush" })
            hook.start()
            hook.join(5_000)
            val line = log.await { it.startsWith("event=error stage=shutdown ") }
            assertTrue("type=IllegalStateException" in line && "secret" !in line, line)
            assertTrue(log.lines.none { it.startsWith("event=crash ") }, log.lines.toString())
        }
        assertEquals(listOf("close", "flush"), order)
    }
}
