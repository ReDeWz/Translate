package com.curtaintranslator.desktop.capture

import com.curtaintranslator.desktop.telemetry.StallWatchdog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OcrHelperObservabilityTest {
    @Test
    fun stderrRingKeepsTheLastFiftyLinesCutTo300CharsAndExposesOnlyTypesAndHresults() {
        val text = buildString {
            repeat(60) { appendLine("noise $it " + "x".repeat(400)) }
            appendLine("Unhandled Exception: System.IO.FileNotFoundException: Could not find 'C:\\Users\\Secret\\MyError.bmp'")
            appendLine("   at WinOcrHelper.Main() ---> System.Runtime.InteropServices.COMException (0x80070002)")
            appendLine("ArgumentError 0x8007000E 0x8007000E")
        }
        val stderr = HelperStderr().drain(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))
        assertTrue(stderr.awaitEnd(2000))
        assertEquals(63, stderr.lines)
        val kept = stderr.snapshot()
        assertEquals(50, kept.size)
        assertTrue(kept.all { it.length <= 300 })
        assertTrue(kept.first().startsWith("noise 13 "))
        assertEquals("System.IO.FileNotFoundException,System.Runtime.InteropServices.COMException,0x80070002," +
            "ArgumentError,0x8007000E", stderr.types())
        assertEquals("none", HelperStderr().types())
    }

    @Test
    fun deadHelperLogsItsExitCodeAndSanitizedStderrAndTheRequestRetriesOnce() = runBlocking {
        ReadingLogCapture().use { log ->
            val starts = AtomicInteger()
            val dead = FakeOcrProcess(exitCode = 3, stderr = "Unhandled Exception: System.Runtime.InteropServices." +
                "COMException (0x80004005): secret words C:\\Users\\Name\\file.bmp\n   at WinOcrHelper.Main()\n") { input, _ ->
                assertTrue(input.command().endsWith("test.bmp"))
            }
            val fresh = FakeOcrProcess { input, output ->
                assertTrue(input.command().endsWith("test.bmp"))
                output.reply(EMPTY_OCR_RESPONSE)
            }
            WindowsOcrEngine(null, 3000) { if (starts.incrementAndGet() == 1) dead else fresh }.use { engine ->
                assertEquals(7L, engine.recognizeFile(File("test.bmp")).ocrLatencyMs)
                assertEquals(2, starts.get())
                assertEquals(OcrHelperHealth.Ready("en-US"), engine.health.value)
            }
            log.await { it == "event=ocr_failure code=HELPER_EXITED stage=request type=IOException" }
            log.await {
                it == "event=ocr_helper_exit code=3 reason=HELPER_EXITED stderrLines=2 " +
                    "stderrTypes=System.Runtime.InteropServices.COMException,0x80004005"
            }
            assertTrue(log.events.none { "secret" in it || "Name" in it || "file.bmp" in it }, "${log.events}")
        }
    }

    @Test
    fun missingHelperIsATypedStartupFailureLoggedOnceAndNotRetried() = runBlocking {
        ReadingLogCapture().use { log ->
            val lookups = AtomicInteger()
            WindowsOcrEngine(null, 3000, { _, _ -> true }, null, locateHelper = { lookups.incrementAndGet(); null }).use { engine ->
                assertEquals(OcrHelperHealth.Idle, engine.health.value)
                val error = assertFailsWith<OcrHelperException> { engine.recognizeFile(File("test.bmp")) }
                assertEquals(OcrFailureCode.HELPER_MISSING, error.code)
                assertIs<IllegalStateException>(error)
                assertEquals(1, lookups.get())
                val failed = assertIs<OcrHelperHealth.Failed>(engine.health.value)
                assertEquals(OcrFailureCode.HELPER_MISSING, failed.code)
                // A later request tries again, but the failure keeps the time it started.
                assertFailsWith<OcrHelperException> { engine.recognizeFile(File("test.bmp")) }
                assertSame(failed, engine.health.value)
            }
            assertEquals(2, log.events.count { it == "event=ocr_failure code=HELPER_MISSING stage=startup" })
        }
    }

    @Test
    fun noLanguagePackGreetingIsATypedFailureAndTheHelperExitIsReported() = runBlocking {
        ReadingLogCapture().use { log ->
            val starts = AtomicInteger()
            val fake = FakeOcrProcess(exitCode = 2, greetingLine =
                """{"ready":false,"code":"NO_LANGUAGE_PACK","error":"No Windows OCR language packs are installed."}""") { _, _ -> }
            WindowsOcrEngine(null, 3000) { starts.incrementAndGet(); fake }.use { engine ->
                val error = assertFailsWith<OcrHelperException> { engine.recognizeFile(File("test.bmp")) }
                assertEquals(OcrFailureCode.NO_LANGUAGE_PACK, error.code)
                assertEquals(1, starts.get())
                assertEquals(OcrFailureCode.NO_LANGUAGE_PACK, assertIs<OcrHelperHealth.Failed>(engine.health.value).code)
            }
            log.await { it == "event=ocr_failure code=NO_LANGUAGE_PACK stage=startup" }
            log.await { it == "event=ocr_helper_exit code=2 reason=NO_LANGUAGE_PACK stderrLines=0 stderrTypes=none" }
            assertEquals(1, log.events.count { it.startsWith("event=ocr_failure code=NO_LANGUAGE_PACK") })
        }
    }

    @Test
    fun protocolMismatchIsATypedFailureLoggedOnce() = runBlocking {
        ReadingLogCapture().use { log ->
            val fake = FakeOcrProcess(protocol = 2) { input, _ -> assertEquals(-1, input.read()) }
            WindowsOcrEngine(null, 3000) { fake }.use { engine ->
                val error = assertFailsWith<OcrHelperException> { engine.recognizeFile(File("test.bmp")) }
                assertEquals(OcrFailureCode.PROTOCOL_MISMATCH, error.code)
            }
            assertEquals(1, log.events.count { it == "event=ocr_failure code=PROTOCOL_MISMATCH stage=startup" })
        }
    }

    @Test
    fun startupAndRequestTimeoutsAreTypedAndReportTheHungHelperAsAlive() = runBlocking {
        ReadingLogCapture().use { log ->
            val starts = AtomicInteger()
            val silentCleanup = CountDownLatch(1)
            val hungCleanup = CountDownLatch(1)
            val silent = FakeOcrProcess(unblock = silentCleanup, greeting = { silentCleanup.await() }) { _, _ -> }
            val hung = FakeOcrProcess(unblock = hungCleanup) { input, _ ->
                assertTrue(input.command().endsWith("test.bmp"))
                hungCleanup.await()
            }
            val fresh = FakeOcrProcess { input, output ->
                assertTrue(input.command().endsWith("test.bmp"))
                output.reply(EMPTY_OCR_RESPONSE)
            }
            try {
                WindowsOcrEngine(null, 300, { _, _ -> true }, {
                    when (starts.incrementAndGet()) { 1 -> silent; 2 -> hung; else -> fresh }
                }, startupTimeoutMs = 300).use { engine ->
                    assertFailsWith<SocketTimeoutException> { engine.recognizeFile(File("test.bmp")) }
                    assertEquals(OcrFailureCode.STARTUP_TIMEOUT, assertIs<OcrHelperHealth.Failed>(engine.health.value).code)
                    assertFailsWith<SocketTimeoutException> { engine.recognizeFile(File("test.bmp")) }
                    assertEquals(OcrFailureCode.REQUEST_TIMEOUT, assertIs<OcrHelperHealth.Failed>(engine.health.value).code)
                    assertEquals(7L, engine.recognizeFile(File("test.bmp")).ocrLatencyMs)
                    assertEquals(OcrHelperHealth.Ready("en-US"), engine.health.value)
                }
            } finally {
                silent.destroyForcibly()
                hung.destroyForcibly()
            }
            log.await { it == "event=ocr_failure code=STARTUP_TIMEOUT stage=startup budgetMs=300" }
            log.await { it == "event=ocr_failure code=REQUEST_TIMEOUT stage=request budgetMs=300" }
            log.await { it.startsWith("event=ocr_helper_exit code=alive reason=STARTUP_TIMEOUT ") }
            log.await { it.startsWith("event=ocr_helper_exit code=alive reason=REQUEST_TIMEOUT ") }
            Unit
        }
    }

    @Test
    fun helperDeclaredFrameErrorsAreTypedWithoutMessagesAndKeepTheHelper() = runBlocking {
        ReadingLogCapture().use { log ->
            val starts = AtomicInteger()
            val fake = FakeOcrProcess { input, output ->
                assertEquals("LANG:en", input.command())
                output.reply("""{"ok":true,"active":"en-US"}""")
                for (reply in listOf(
                    """{"ok":false,"code":"BAD_HEADER","errorType":"InvalidDataException","hresult":"0x80131501",""" +
                        """"error":"Invalid frame C:\\secret"}""",
                    """{"ok":false,"errorType":"COMException","hresult":"bogus","error":"secret"}""",
                    EMPTY_OCR_RESPONSE,
                )) {
                    input.readNBytes(input.command().split(':')[1].toInt())
                    output.reply(reply)
                }
            }
            WindowsOcrEngine(null, 3000) { starts.incrementAndGet(); fake }.use { engine ->
                val frame = ocrFixtureFrame(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB))
                repeat(2) { assertFailsWith<IOException> { engine.recognizeFrame(frame, "en") } }
                assertEquals(7L, engine.recognizeFrame(frame, "en").ocrLatencyMs)
                assertEquals(1, starts.get())
                assertEquals(OcrHelperHealth.Ready("en-US"), engine.health.value)
            }
            assertTrue("event=ocr_failure code=BAD_HEADER stage=frame type=InvalidDataException hresult=0x80131501" in log.events)
            assertTrue("event=ocr_failure code=RECOGNITION_ERROR stage=frame type=COMException hresult=none" in log.events)
            assertTrue(log.events.none { "secret" in it })
        }
    }

    @Test
    fun clientSharedMemoryFailureIsLoggedOncePerHelperWithItsWindowsError() = runBlocking {
        ReadingLogCapture().use { log ->
            val fake = FakeOcrProcess(protocol = 4) { input, output ->
                assertEquals("LANG:en", input.command())
                output.reply("""{"ok":true,"active":"en-US"}""")
                repeat(2) {
                    assertEquals("FRAME:24:3:2:12:BGRA8", input.command())
                    input.readNBytes(24)
                    output.reply(EMPTY_OCR_RESPONSE)
                }
            }
            WindowsOcrEngine(null, 3000, { _, _ -> true }, { fake }, mappingFactory = {
                throw OcrMappingException(1455, "Cannot create OCR mapping")
            }).use { engine ->
                val frame = ocrFixtureFrame(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB))
                repeat(2) { assertEquals(3, engine.recognizeFrameMeasured(frame, "en").second.transportProtocol) }
            }
            assertEquals(1, log.events.count { it == "event=ocr_map_unavailable side=client winError=1455 fallback=pipe" })
        }
    }

    @Test
    fun helperSharedMemoryFailureIsLoggedOncePerHelperWithItsWindowsError() = runBlocking {
        ReadingLogCapture().use { log ->
            val fake = FakeOcrProcess(protocol = 4) { input, output ->
                assertEquals("LANG:en", input.command())
                output.reply("""{"ok":true,"active":"en-US"}""")
                assertTrue(input.command().startsWith("FRAME4:"))
                output.reply("""{"ok":false,"mapUnavailable":1,"code":"MAP_UNAVAILABLE","winError":2,""" +
                    """"errorType":"FileNotFoundException","hresult":"0x80070002"}""")
                repeat(2) {
                    assertEquals("FRAME:24:3:2:12:BGRA8", input.command())
                    input.readNBytes(24)
                    output.reply(EMPTY_OCR_RESPONSE)
                }
            }
            WindowsOcrEngine(null, 3000, { _, _ -> true }, { fake }, mappingFactory = { size ->
                OcrMappedView("test", ByteBuffer.allocate(size)) {}
            }).use { engine ->
                val frame = ocrFixtureFrame(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB))
                repeat(2) { assertEquals(3, engine.recognizeFrameMeasured(frame, "en").second.transportProtocol) }
            }
            assertEquals(1, log.events.count { it == "event=ocr_map_unavailable side=helper winError=2 fallback=pipe" })
        }
    }

    @Test
    fun failedRegionReReadIsFlaggedInOcrScaleAndKeepsTheBaseWords() = runBlocking {
        ReadingLogCapture().use { log ->
            val reading = """{"l":10,"t":10,"r":150,"b":35,"text":"lectura"},{"l":160,"t":10,"r":190,"b":35,"text":"larga"}"""
            val tiny = """{"l":20,"t":60,"r":50,"b":68,"text":"l2:4S"}"""
            val base = EMPTY_OCR_RESPONSE.replace("[]", """[{"words":[$reading]},{"words":[$tiny]}]""")
            val fake = FakeOcrProcess(protocol = 4) { input, output ->
                assertEquals("LANG:es", input.command())
                output.reply("""{"ok":true,"active":"es-ES"}""")
                input.command()
                output.reply(base)
                assertEquals("1.0", input.command().split(':')[5])
                output.reply(base)
                assertEquals("2.0", input.command().split(':')[5])
                output.reply("""{"ok":false,"code":"RECOGNITION_ERROR","errorType":"COMException","hresult":"0x80004005"}""")
            }
            WindowsOcrEngine(null, 3000, { _, _ -> true }, { fake }, mappingFactory = { size ->
                OcrMappedView("map$size", ByteBuffer.allocate(size)) {}
            }).use { engine ->
                val frame = ocrFixtureFrame(BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB))
                engine.recognizeFrame(frame, "es")
                val words = engine.recognizeFrame(frame, "es").blocks.flatMap { it.lines.flatten() }
                assertEquals(listOf("lectura", "larga", "l2:4S"), words.map { it.text })
            }
            assertTrue(log.events.any { it.startsWith("event=ocr_scale scale=2.0 ") && it.endsWith(" regionsComplete=true") })
            assertTrue(log.events.any {
                it.startsWith("event=ocr_scale scale=1.0 ") && " regions=1 " in it && it.endsWith(" regionsComplete=false")
            }, "${log.events}")
        }
    }

    @Test
    fun lockWaitTimeoutIsLoggedBeforeThrowing() = runBlocking {
        ReadingLogCapture().use { log ->
            val starts = AtomicInteger()
            val holding = CountDownLatch(1)
            val cleanup = CountDownLatch(1)
            // The first request holds the lock past the second one's wait: a slow start, a dropped helper, then a
            // replacement that never greets (2 x 400 ms startup budgets against a 500 ms lock wait).
            val slow = FakeOcrProcess(greeting = { holding.countDown(); Thread.sleep(350) }) { input, _ -> input.command() }
            val silent = FakeOcrProcess(unblock = cleanup, greeting = { cleanup.await() }) { _, _ -> }
            try {
                WindowsOcrEngine(null, 100, { _, _ -> true }, { if (starts.incrementAndGet() == 1) slow else silent },
                    startupTimeoutMs = 400).use { engine ->
                    val holder = async(Dispatchers.IO) { runCatching { engine.recognizeFile(File("test.bmp")) } }
                    assertTrue(holding.await(2, TimeUnit.SECONDS))
                    assertFailsWith<SocketTimeoutException> { engine.recognizeFile(File("test.bmp")) }
                    assertTrue(holder.await().isFailure)
                }
            } finally {
                silent.destroyForcibly()
            }
            val waited = log.await { it.startsWith("event=ocr_lock_timeout ") }.substringAfter("waitedMs=").toLong()
            assertTrue(waited >= 450, "waitedMs=$waited")
        }
    }

    @Test
    fun warmUpStartsTheHelperAndSelectsTheLanguageOnceWithoutAFrame() = runBlocking {
        ReadingLogCapture().use { log ->
            val starts = AtomicInteger()
            val fake = FakeOcrProcess(protocol = 4) { input, output ->
                assertEquals("LANG:es", input.command())
                output.reply("""{"ok":true,"active":"es-ES"}""")
                // The very next command is the first frame: warm-up sent no frame and no second LANG.
                assertTrue(input.command().startsWith("FRAME4:"))
                output.reply(EMPTY_OCR_RESPONSE)
            }
            WindowsOcrEngine(null, 3000, { _, _ -> true }, { starts.incrementAndGet(); fake }, mappingFactory = { size ->
                OcrMappedView("test", ByteBuffer.allocate(size)) {}
            }).use { engine ->
                assertTrue(engine.warmUp("es"))
                assertEquals(OcrHelperHealth.Ready("es-ES"), engine.health.value)
                assertTrue(engine.warmUp("es"))
                assertEquals(7L, engine.recognizeFrame(ocrFixtureFrame(BufferedImage(4, 24,
                    BufferedImage.TYPE_INT_RGB)), "es").ocrLatencyMs)
                assertEquals(1, starts.get())
            }
            assertEquals(2, log.events.count { it.startsWith("event=ocr_warmup ms=") && it.endsWith(" ok=true") })
        }
    }

    @Test
    fun failedWarmUpReturnsFalseAndIsLogged() = runBlocking {
        ReadingLogCapture().use { log ->
            WindowsOcrEngine(null, 3000, { _, _ -> true }, null, locateHelper = { null }).use { engine ->
                assertFalse(engine.warmUp(null))
                assertEquals(OcrFailureCode.HELPER_MISSING, assertIs<OcrHelperHealth.Failed>(engine.health.value).code)
            }
            log.await { it.startsWith("event=ocr_warmup ms=") && it.endsWith(" ok=false") }
            Unit
        }
    }

    @Test
    fun healthShowsStartingWhileTheHelperGreetsThenReadyThenIdleAfterClose() = runBlocking {
        val greet = CountDownLatch(1)
        val fake = FakeOcrProcess(greeting = { greet.await() }) { input, output ->
            assertTrue(input.command().endsWith("test.bmp"))
            output.reply(EMPTY_OCR_RESPONSE)
        }
        val engine = WindowsOcrEngine(null, 3000) { fake }
        try {
            val read = async(Dispatchers.IO) { engine.recognizeFile(File("test.bmp")) }
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (engine.health.value != OcrHelperHealth.Starting) {
                check(System.nanoTime() < end) { "Never Starting: ${engine.health.value}" }
                Thread.sleep(5)
            }
            greet.countDown()
            assertEquals(7L, read.await().ocrLatencyMs)
            assertEquals(OcrHelperHealth.Ready("en-US"), engine.health.value)
        } finally {
            engine.close()
        }
        assertEquals(OcrHelperHealth.Idle, engine.health.value)
    }

    @Test
    fun aRequestHoldsAnOcrBusyTokenForTheStallWatchdogUntilItReturns() = runBlocking {
        val inside = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fake = FakeOcrProcess { input, output ->
            assertTrue(input.command().endsWith("test.bmp"))
            inside.countDown()
            release.await(5, TimeUnit.SECONDS)
            output.reply(EMPTY_OCR_RESPONSE)
        }
        StallWatchdog.start()
        try {
            WindowsOcrEngine(null, 3000) { fake }.use { engine ->
                val read = async(Dispatchers.IO) { engine.recognizeFile(File("test.bmp")) }
                assertTrue(inside.await(2, TimeUnit.SECONDS))
                assertEquals(listOf("ocr"), StallWatchdog.openComponents().map { it.component })
                release.countDown()
                assertEquals(7L, read.await().ocrLatencyMs)
                assertTrue(StallWatchdog.openComponents().isEmpty())
            }
        } finally {
            release.countDown()
            StallWatchdog.close()
        }
    }
}

/** Captures ReadingLog lines. Some events are written from helper threads, so lookups wait briefly. */
internal class ReadingLogCapture : AutoCloseable {
    val events = ConcurrentLinkedQueue<String>()
    private val logger = Logger.getLogger("curtain.reading")
    private val handler = object : Handler() {
        override fun publish(record: LogRecord) { events.add(record.message) }
        override fun flush() = Unit
        override fun close() = Unit
    }

    init { logger.addHandler(handler) }

    fun await(timeoutMs: Long = 2000, predicate: (String) -> Boolean): String {
        val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            events.firstOrNull(predicate)?.let { return it }
            check(System.nanoTime() < end) { "No matching ReadingLog event in $events" }
            Thread.sleep(10)
        }
    }

    override fun close() { logger.removeHandler(handler) }
}
