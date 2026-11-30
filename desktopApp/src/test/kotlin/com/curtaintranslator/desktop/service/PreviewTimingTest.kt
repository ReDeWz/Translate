package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.translation.TranslationEngineType
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PreviewTimingTest {
    @Test fun cachedPreviewDoesNotWaitForIoAndClosingTheOwnerCancelsPendingRequests() = runTest {
        val owner = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val queue = TranslationQueue(owner, nowMs = { testScheduler.currentTime })
            val route = TranslationRoute("es","en",TranslationEngineType.FAST_WEB)
            queue.resolve(route, provider { mapOf("uno" to "one") }, listOf("uno")) {}
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            var preview = emptyMap<String,String>()
            owner.launch {
                queue.resolve(route, provider {
                    try { started.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) }
                }, listOf("uno","dos")) { preview = it }
            }
            runCurrent()
            assertEquals(mapOf("uno" to "one"),preview)
            assertFalse(started.isCompleted)
            advanceTimeBy(25)
            runCurrent()
            assertTrue(started.isCompleted)
            assertEquals(mapOf("uno" to "one"),preview)
            owner.cancel()
            runCurrent()
            assertTrue(stopped.isCompleted)
        } finally { owner.cancel() }
    }

    @Test fun failedPreviewReleasesItsOutstandingProviderSlot() = runTest {
        val queue = TranslationQueue(backgroundScope)
        val route = TranslationRoute("es","en",TranslationEngineType.OLLAMA_LOCAL)
        queue.resolve(route,provider { mapOf("uno" to "one") },listOf("uno")) {}
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        assertFailsWith<IllegalStateException> {
            queue.resolve(route,provider {
                try { started.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) }
            },listOf("uno","dos")) {
                started.await()
                error("preview failed")
            }
        }
        runCurrent()
        assertTrue(stopped.isCompleted)
        queue.resolve(route,provider { mapOf("dos" to "two") },listOf("dos")) { assertEquals("two",it["dos"]) }
    }
}
