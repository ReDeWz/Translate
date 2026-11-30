package com.curtaintranslator.desktop.service

import kotlinx.coroutines.*
import kotlin.test.*

class PreviewTimingTest {
    @Test fun previewAndProviderDoNotWaitForEachOtherToFinish() = runBlocking {
        withTimeout(3000) {
            val started = CompletableDeferred<Unit>()
            val visible = CompletableDeferred<Unit>()
            val result = loadWhileShowingPreview({
                started.complete(Unit); visible.await(); 42
            }) {
                started.await(); visible.complete(Unit)
            }
            assertEquals(42,result)
        }
    }

    @Test fun failedPreviewCancelsPendingRequest() = runBlocking {
        val stopped = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        assertFailsWith<IllegalStateException> {
            withTimeout(3000) {
                loadWhileShowingPreview({
                    try { started.complete(Unit); awaitCancellation() } finally { stopped.complete(Unit) }
                }) { started.await(); error("superseded") }
            }
        }
        assertTrue(stopped.isCompleted)
    }
}
