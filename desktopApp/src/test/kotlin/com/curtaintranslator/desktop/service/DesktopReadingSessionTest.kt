package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.DesktopScreenCapture
import com.curtaintranslator.desktop.capture.IncrementalOcr
import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.overlay.PatchReuse
import java.awt.GraphicsConfiguration
import java.awt.GraphicsDevice
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertFailsWith
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class DesktopReadingSessionTest {
    private val device = object : GraphicsDevice() {
        override fun getType() = TYPE_RASTER_SCREEN
        override fun getIDstring() = "session-test"
        override fun getConfigurations(): Array<GraphicsConfiguration> = emptyArray()
        override fun getDefaultConfiguration(): GraphicsConfiguration = error("No display needed")
    }
    private val monitor = MonitorInfo(0, "session-test", "test", Rectangle(0, 0, 64, 48), 1.0, 1.0, true, device)
    private val parent = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest fun cancelParent() = parent.cancel()

    /** Counts acquisitions and every close of the handles it gave out. */
    private class CountingTimer {
        val acquired = AtomicInteger()
        val released = AtomicInteger()
        fun acquire(): AutoCloseable {
            acquired.incrementAndGet()
            return AutoCloseable { released.incrementAndGet() }
        }
    }

    private fun session(
        captureImage: () -> BufferedImage,
        captureFailed: () -> Unit,
        monitor: MonitorInfo? = this.monitor,
        timer: CountingTimer = CountingTimer(),
    ): DesktopReadingSession {
        val snapshot = DesktopCurtainState(isActive = true, excludeFromCaptureVerified = true, monitors = listOfNotNull(monitor))
        return DesktopReadingSession(
            parent = parent,
            snapshot = snapshot,
            state = { snapshot },
            capture = DesktopScreenCapture(fullCapture = { captureImage() }, stripCapture = { _, _ -> emptyList() }),
            ocr = IncrementalOcr { _, _ -> error("this session never reaches OCR") },
            ocrLanguage = { "es" },
            cache = PatchReuse(),
            queue = TranslationQueue(parent),
            provider = provider { emptyMap() },
            current = { true },
            display = {},
            status = { _, _ -> },
            captureFailed = captureFailed,
            acquireTimer = timer::acquire,
        )
    }

    @Test
    fun aFailureThatEscapesASessionCoroutineIsLoggedUnderItsStageAndTheSessionKeepsRunning() = runBlocking {
        val failures = AtomicInteger()
        val secondFailure = CompletableDeferred<Unit>()
        LogWatch().use { log ->
            // The callback that stops the curtain fails on the first capture error and escapes the capture loop.
            val reading = session(captureImage = { throw IOException("secret-path") }, captureFailed = {
                if (failures.incrementAndGet() == 1) throw IllegalStateException("secret") else secondFailure.complete(Unit)
            })
            reading.captureFrames()
            val crash = log.await { it.startsWith("event=crash stage=reading_session ") }
            assertTrue("type=IllegalStateException" in crash, crash)
            assertFalse("secret" in crash, crash)

            // The session's scope is still alive: a new capture loop runs and reports its own failure.
            reading.captureFrames()
            withTimeout(5_000) { secondFailure.await() }
            reading.close()
            assertEquals(2, failures.get())
            assertEquals(1, log.lines.count { it.startsWith("event=crash ") }, log.lines.toString())
            assertEquals(2, log.lines.count { it.startsWith("event=error stage=capture type=IOException") }, log.lines.toString())
        }
    }

    @Test
    fun aSessionHoldsOneHighResolutionTimerHandleUntilItIsClosed() {
        val timer = CountingTimer()
        val reading = session(captureImage = { BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB) }, captureFailed = {}, timer = timer)
        assertEquals(1, timer.acquired.get())
        assertEquals(0, timer.released.get())
        reading.close()
        assertEquals(1, timer.acquired.get())
        assertEquals(1, timer.released.get())
    }

    @Test
    fun aSessionWhoseCaptureFailsReleasesItsTimerWhenTheCurtainStops() = runBlocking {
        val timer = CountingTimer()
        val stopped = CompletableDeferred<Unit>()
        lateinit var reading: DesktopReadingSession
        // The controller answers a capture failure by stopping the curtain, which closes the session.
        reading = session(captureImage = { throw IOException() }, captureFailed = {
            reading.close()
            stopped.complete(Unit)
        }, timer = timer)
        reading.captureFrames()
        withTimeout(5_000) { stopped.await() }
        assertEquals(1, timer.acquired.get())
        assertEquals(1, timer.released.get())
    }

    @Test
    fun aSessionThatCannotStartTakesNoTimerHandle() {
        val timer = CountingTimer()
        assertFailsWith<IllegalStateException> {
            session(captureImage = { error("never captured") }, captureFailed = {}, monitor = null, timer = timer)
        }
        assertEquals(0, timer.acquired.get())
    }
}
