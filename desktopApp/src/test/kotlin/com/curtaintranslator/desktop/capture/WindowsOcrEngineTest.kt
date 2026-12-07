package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.model.BoundingBox
import com.sun.jna.Memory
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.lang.reflect.Proxy
import java.io.BufferedWriter
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.awt.image.BufferedImage
import java.nio.ByteBuffer
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WindowsOcrEngineTest {
    private fun fakeKernel(staleLastError: Int, released: AtomicInteger, createFails: Boolean = false,
                           mapFails: Boolean = false): Kernel32 =
        Proxy.newProxyInstance(Kernel32::class.java.classLoader, arrayOf(Kernel32::class.java)) { proxy, method, args ->
            when (method.name) {
                "CreateFileMapping" -> if (createFails) null else WinNT.HANDLE(Pointer(0x1234))
                "GetLastError" -> staleLastError
                "MapViewOfFile" -> if (mapFails) null else Memory((args[4] as Int).toLong())
                "UnmapViewOfFile", "CloseHandle" -> { released.incrementAndGet(); true }
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.get(0)
                "toString" -> "fake kernel"
                else -> error("Unexpected Kernel32 call ${method.name}")
            }
        } as Kernel32

    @Test
    fun staleAlreadyExistsFromASeparateGetLastErrorDoesNotDisableTheMapping() {
        val released = AtomicInteger()
        val kernel = fakeKernel(WinError.ERROR_ALREADY_EXISTS, released)
        // JNA preserved 0 for CreateFileMapping itself; a separate GetLastError call reports a stale 183.
        val memory = OcrSharedMemory { size -> createOcrMapping(size, kernel) { 0 } }
        val header = memory.pack(BufferedImage(2, 24, BufferedImage.TYPE_INT_RGB), OcrFrameLayout(2, 24),
            OcrFrameBuffer(), 1.0)
        assertTrue(header?.startsWith("FRAME4:") == true, "Mapping must stay in use: $header")
        memory.close()
        assertEquals(2, released.get())
        // A collision reported for CreateFileMapping itself still refuses the name.
        assertFailsWith<IOException> { createOcrMapping(192, kernel) { WinError.ERROR_ALREADY_EXISTS } }
    }

    @Test
    fun mappingFailuresCarryTheWindowsErrorOfTheFailedCall() {
        val released = AtomicInteger()
        val create = assertFailsWith<OcrMappingException> {
            createOcrMapping(192, fakeKernel(0, released, createFails = true)) { 1455 }
        }
        assertEquals(1455, create.winError)
        assertEquals(0, released.get())
        val map = assertFailsWith<OcrMappingException> {
            createOcrMapping(192, fakeKernel(0, released, mapFails = true)) { 8 }
        }
        assertEquals(8, map.winError)
        assertEquals(1, released.get()) // The mapping handle is closed.
        val collision = assertFailsWith<OcrMappingException> {
            createOcrMapping(192, fakeKernel(0, released)) { WinError.ERROR_ALREADY_EXISTS }
        }
        assertEquals(WinError.ERROR_ALREADY_EXISTS, collision.winError)
    }

    @Test
    fun mappingCreationFailureFallsBackToPipe() = runBlocking {
        val fake = FakeOcrProcess(protocol = 4) { input, output ->
            assertEquals("LANG:en", input.command())
            output.reply("""{"ok":true,"active":"en-US"}""")
            repeat(2) {
                assertEquals("FRAME:24:3:2:12:BGRA8", input.command())
                assertEquals(24, input.readNBytes(24).size)
                output.reply(EMPTY_OCR_RESPONSE)
            }
        }
        val attempts = AtomicInteger()
        WindowsOcrEngine(null, 3000, { _, _ -> true }, { fake }, mappingFactory = {
            attempts.incrementAndGet()
            throw IOException("unavailable")
        }).use { engine ->
            val frame = ocrFixtureFrame(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB))
            repeat(2) { assertEquals(7L, engine.recognizeFrame(frame, "en").ocrLatencyMs) }
        }
        assertEquals(1, attempts.get())
    }

    @Test
    fun eofReleasesMappingAndReplacementGetsFreshPixels() = runBlocking {
        val starts = AtomicInteger()
        val creates = AtomicInteger()
        val firstReleased = CountDownLatch(1)
        val lastReleased = CountDownLatch(1)
        val buffers = java.util.concurrent.ConcurrentHashMap<String, ByteBuffer>()
        val start = {
            val attempt = starts.incrementAndGet()
            FakeOcrProcess(protocol = 4) { input, output ->
                assertEquals("LANG:en", input.command())
                output.reply("""{"ok":true,"active":"en-US"}""")
                val fields = input.command().split(':')
                assertEquals("view$attempt", fields[6])
                val bytes = buffers.getValue(fields[6])
                assertEquals(listOf<Byte>(0x33, 0x22, 0x11), (0..2).map { bytes.get(it) })
                if (attempt == 2) output.reply(EMPTY_OCR_RESPONSE)
            }
        }
        WindowsOcrEngine(null, 3000, { _, _ -> true }, start, mappingFactory = { size ->
            val first = creates.incrementAndGet() == 1
            val name = if (first) "view1" else "view2"
            val bytes = ByteBuffer.allocate(size)
            buffers[name] = bytes
            OcrMappedView(name, bytes) { (if (first) firstReleased else lastReleased).countDown() }
        }).use { engine ->
            val image = BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).apply { setRGB(0, 0, 0x112233) }
            assertEquals(7L, engine.recognizeFrame(ocrFixtureFrame(image), "en").ocrLatencyMs)
            assertTrue(firstReleased.await(2, TimeUnit.SECONDS))
        }
        assertTrue(lastReleased.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun helperOpenFailureRetriesSameFrameAndKeepsAdaptivePipeScale() = runBlocking {
        val released = CountDownLatch(1)
        val fake = FakeOcrProcess(protocol = 4) { input, output ->
            assertEquals("LANG:en", input.command())
            output.reply("""{"ok":true,"active":"en-US"}""")
            assertEquals("FRAME4:192:2:24:8:2.0:test:0", input.command())
            output.reply("""{"ok":false,"mapUnavailable":1}""")
            for (suffix in listOf("", ":1.0")) {
                assertEquals("FRAME:192:2:24:8:BGRA8$suffix", input.command())
                assertEquals(192, input.readNBytes(192).size)
                output.reply(EMPTY_OCR_RESPONSE.replace("[]",
                    """[{"words":[{"l":0,"t":1,"r":2,"b":21,"text":"x"}]}]"""))
            }
        }
        WindowsOcrEngine(null, 3000, { _, _ -> true }, { fake }, mappingFactory = { size ->
            OcrMappedView("test", ByteBuffer.allocate(size)) { released.countDown() }
        }).use { engine ->
            val frame = ocrFixtureFrame(BufferedImage(2, 24, BufferedImage.TYPE_INT_RGB))
            repeat(2) { assertEquals(3, engine.recognizeFrameMeasured(frame, "en").second.transportProtocol) }
            assertEquals(0L, released.count)
        }
    }

    @Test
    fun frame4HeaderUsesCaptureHeightsAndMappingGrowsOnlyWhenNeeded() = runBlocking {
        val capacities = mutableListOf<Int>()
        val releases = CountDownLatch(2)
        val fake = FakeOcrProcess(protocol = 4) { input, output ->
            assertEquals("LANG:en", input.command())
            output.reply("""{"ok":true,"active":"en-US"}""")
            // The very next command must be a header, not binary bytes.
            for ((width, scale, name) in listOf(Triple(4, 2.0, "test1"), Triple(3, 1.0, "test1"),
                    Triple(8, 1.0, "test2"))) {
                val fields = input.command().split(':')
                assertEquals(listOf("FRAME4", (width * 96).toString(), width.toString(), "24",
                    (width * 4).toString(), scale.toString(), name, "0"), fields)
                output.reply(EMPTY_OCR_RESPONSE.replace("[]",
                    """[{"words":[{"l":0,"t":1,"r":3,"b":21,"text":"x"}]}]"""))
            }
        }
        WindowsOcrEngine(null, 3000, { _, _ -> true }, { fake }, mappingFactory = { size ->
            capacities.add(size)
            OcrMappedView("test${capacities.size}", ByteBuffer.allocate(size)) { releases.countDown() }
        }).use { engine ->
            for (width in listOf(4, 3, 8)) {
                val frame = ocrFixtureFrame(BufferedImage(width, 24, BufferedImage.TYPE_INT_RGB), scaleY = 0.5f)
                assertEquals(10f, engine.recognizeFrame(frame, "en").blocks.single().bounds.height)
            }
        }
        assertEquals(listOf(384, 768), capacities)
        assertTrue(releases.await(2, TimeUnit.SECONDS))
    }

    @Test
    fun requestsAboveNormalOncePerHelperBeforeSendingCommands() = runBlocking {
        val applied = AtomicBoolean()
        val requests = mutableListOf<Pair<Process, Int>>()
        val fake = FakeOcrProcess { input, output ->
            repeat(2) {
                assertTrue(input.command().endsWith("test.bmp"))
                assertTrue(applied.get())
                output.reply(EMPTY_OCR_RESPONSE)
            }
        }
        WindowsOcrEngine(null, 3000, setPriority = { process, priority ->
            requests += process to priority
            applied.set(true)
            true
        }, startProcess = { fake }).use { engine ->
            repeat(2) { assertEquals(7L, engine.recognizeFile(File("test.bmp")).ocrLatencyMs) }
        }
        assertSame(fake, requests.single().first)
        assertEquals(0x00008000, requests.single().second)
    }

    @Test
    fun deniedOrUnavailablePriorityDoesNotPreventOcr() = runBlocking {
        for (throwOnSet in listOf(false, true)) {
            val fake = FakeOcrProcess { input, output ->
                assertTrue(input.command().endsWith("test.bmp"))
                output.reply(EMPTY_OCR_RESPONSE)
            }
            val requests = AtomicInteger()
            WindowsOcrEngine(null, 3000, setPriority = { _, _ ->
                requests.incrementAndGet()
                if (throwOnSet) throw SecurityException("Priority denied")
                false
            }, startProcess = { fake }).use { engine ->
                assertEquals(7L, engine.recognizeFile(File("test.bmp")).ocrLatencyMs)
                assertEquals(1, requests.get())
            }
        }
    }

    @Test
    fun rejectsOldProtocolBeforeSendingCommands() = runBlocking {
        val starts = AtomicInteger()
        val fake = FakeOcrProcess(protocol = 2) { input, _ -> assertEquals(-1, input.read()) }
        WindowsOcrEngine(null, 3000) { starts.incrementAndGet(); fake }.use { engine ->
            val error = assertFailsWith<IllegalStateException> { engine.recognizeFile(File("test.bmp")) }
            assertContains(error.message.orEmpty(), "expected 3")
            assertContains(error.message.orEmpty(), "got 2")
            assertEquals(1, starts.get())
        }
        assertTrue(fake.killed.await(1, TimeUnit.SECONDS))
    }

    @Test
    fun hungRecognitionExpiresAndNextRequestStartsFreshWorkerWithLanguage() = runBlocking {
        val starts = AtomicInteger()
        val blocked = CountDownLatch(1)
        val cleanup = CountDownLatch(1)
        val hung = FakeOcrProcess(unblock = cleanup) { input, output ->
            assertEquals("LANG:en", input.command())
            output.reply("""{"ok":true,"active":"en-US"}""")
            assertTrue(input.command().endsWith("test.bmp"))
            blocked.countDown()
            cleanup.await()
        }
        val fresh = FakeOcrProcess { input, output ->
            assertEquals("LANG:en", input.command())
            output.reply("""{"ok":true,"active":"en-GB"}""")
            assertTrue(input.command().endsWith("test.bmp"))
            output.reply(EMPTY_OCR_RESPONSE)
        }
        try {
            WindowsOcrEngine(null, 1000) { if (starts.incrementAndGet() == 1) hung else fresh }.use { engine ->
                assertFailsWith<SocketTimeoutException> { engine.recognizeFile(File("test.bmp"), source = "en") }
                assertEquals(0L, blocked.count)
                assertTrue(hung.killed.await(1, TimeUnit.SECONDS))
                assertEquals(7L, engine.recognizeFile(File("test.bmp"), source = "en").ocrLatencyMs)
                assertEquals("en-GB", engine.activeLanguage)
                assertEquals(2, starts.get())
            }
        } finally {
            hung.destroyForcibly()
            fresh.destroyForcibly()
        }
    }

    @Test
    fun smallLinesAreReReadAt2xInOneStackedImageAndMappedBackExactly() = runBlocking {
        val reading = """{"l":10,"t":10,"r":150,"b":35,"text":"lectura"},{"l":160,"t":10,"r":190,"b":35,"text":"larga"}"""
        val tiny = """{"l":20,"t":60,"r":50,"b":68,"text":"l2:4S"}"""
        val base = EMPTY_OCR_RESPONSE.replace("[]", """[{"words":[$reading]},{"words":[$tiny]}]""")
        val buffers = java.util.concurrent.ConcurrentHashMap<String, ByteBuffer>()
        val fake = FakeOcrProcess(protocol = 4) { input, output ->
            assertEquals("LANG:es", input.command())
            output.reply("""{"ok":true,"active":"es-ES"}""")
            // First frame: the width default (2.0x) needs no second pass; it teaches a 25 px reading line.
            assertEquals("2.0", input.command().split(':')[5])
            output.reply(base)
            // Second frame at 1.0x: the 8 px line is re-read in a 46x56 stack (16 px gutters, 8 px pad).
            assertEquals("1.0", input.command().split(':')[5])
            output.reply(base)
            val fields = input.command().split(':')
            assertEquals(listOf("FRAME4", (46 * 56 * 4).toString(), "46", "56", "184", "2.0"), fields.take(6))
            // Frame pixel (20, 60) lands at (8, 24) in the stack.
            val pixel = buffers.getValue(fields[6]).let { b -> (0..2).map { b.get(4 * (24 * 46 + 8) + it) } }
            assertEquals(listOf<Byte>(0x56, 0x34, 0x12), pixel)
            output.reply(EMPTY_OCR_RESPONSE.replace("[]",
                """[{"words":[{"l":8,"t":24,"r":38,"b":32,"text":"12:45"},{"l":0,"t":44,"r":40,"b":52,"text":"pad"}]}]"""))
        }
        WindowsOcrEngine(null, 3000, { _, _ -> true }, { fake }, mappingFactory = { size ->
            OcrMappedView("map$size", ByteBuffer.allocate(size).also { buffers["map$size"] = it }) {}
        }).use { engine ->
            val image = BufferedImage(200, 100, BufferedImage.TYPE_INT_RGB).apply { setRGB(20, 60, 0x123456) }
            val frame = ocrFixtureFrame(image)
            engine.recognizeFrame(frame, "es")
            val (result, timing) = engine.recognizeFrameMeasured(frame, "es")
            val words = result.blocks.flatMap { it.lines.flatten() }
            assertEquals(listOf("lectura", "larga", "12:45"), words.map { it.text })
            assertEquals(BoundingBox(20f, 60f, 50f, 68f), words.last().bounds)
            assertEquals(1.0, timing.scale)
            assertEquals(1, timing.regions)
            assertEquals(14L, result.ocrLatencyMs) // Both passes.
        }
    }

    @Test
    fun slowHelperStartupDoesNotExpireTheFirstFrameOrRestartTheHelper() = runBlocking {
        // Session start: launching the helper, its CLR and the OCR engine took three frame deadlines.
        val starts = AtomicInteger()
        val fake = FakeOcrProcess(protocol = 4, greeting = { Thread.sleep(900) }) { input, output ->
            assertEquals("LANG:es", input.command())
            output.reply("""{"ok":true,"active":"es-ES"}""")
            assertTrue(input.command().startsWith("FRAME4:"))
            output.reply(EMPTY_OCR_RESPONSE)
        }
        WindowsOcrEngine(null, 300, { _, _ -> true }, { starts.incrementAndGet(); fake }, mappingFactory = { size ->
            OcrMappedView("test", ByteBuffer.allocate(size)) {}
        }).use { engine ->
            val frame = ocrFixtureFrame(BufferedImage(4, 24, BufferedImage.TYPE_INT_RGB))
            assertEquals(7L, engine.recognizeFrame(frame, "es").ocrLatencyMs)
            assertEquals("es-ES", engine.activeLanguage)
        }
        assertEquals(1, starts.get())
    }

    @Test
    fun helperThatNeverGreetsExpiresAtTheStartupBudgetNotTheFrameDeadline() = runBlocking {
        val starts = AtomicInteger()
        val cleanup = CountDownLatch(1)
        val stuck = FakeOcrProcess(unblock = cleanup, greeting = { cleanup.await() }) { _, _ -> }
        val fresh = FakeOcrProcess { input, output ->
            assertTrue(input.command().endsWith("test.bmp"))
            output.reply(EMPTY_OCR_RESPONSE)
        }
        try {
            WindowsOcrEngine(null, 100, { _, _ -> true }, { if (starts.incrementAndGet() == 1) stuck else fresh },
                startupTimeoutMs = 600).use { engine ->
                val begin = System.nanoTime()
                assertFailsWith<SocketTimeoutException> { engine.recognizeFile(File("test.bmp")) }
                val elapsedMs = (System.nanoTime() - begin) / 1_000_000
                assertTrue(elapsedMs >= 550, "Startup must get its own budget, failed after $elapsedMs ms")
                assertTrue(stuck.killed.await(1, TimeUnit.SECONDS))
                assertEquals(7L, engine.recognizeFile(File("test.bmp")).ocrLatencyMs)
                assertEquals(2, starts.get())
            }
        } finally {
            stuck.destroyForcibly()
            fresh.destroyForcibly()
        }
    }

    @Test
    fun closeDoesNotWaitForHungInFlightRecognition() = runBlocking {
        val blocked = CountDownLatch(1)
        val cleanup = CountDownLatch(1)
        val fake = FakeOcrProcess(unblock = cleanup) { input, _ ->
            assertTrue(input.command().endsWith("test.bmp"))
            blocked.countDown()
            cleanup.await()
        }
        val engine = WindowsOcrEngine(null, 30000) { fake }
        val recognition = async(Dispatchers.Default) {
            assertFailsWith<IllegalStateException> { engine.recognizeFile(File("test.bmp")) }
        }
        try {
            assertTrue(blocked.await(3, TimeUnit.SECONDS))
            val shutdown = FutureTask { engine.close() }
            thread(isDaemon = true) { shutdown.run() }
            shutdown.get(1, TimeUnit.SECONDS)
            assertTrue(fake.killed.await(1, TimeUnit.SECONDS))
            recognition.await()
            assertFailsWith<IllegalStateException> { engine.recognizeFile(File("test.bmp")) }
            Unit
        } finally {
            fake.destroyForcibly()
            engine.close()
        }
    }

    @Test
    fun retriesOnceOnUnexpectedEof() = runBlocking {
        val starts = AtomicInteger()
        val eof = FakeOcrProcess { input, _ -> assertTrue(input.command().endsWith("test.bmp")) }
        val fresh = FakeOcrProcess { input, output ->
            assertTrue(input.command().endsWith("test.bmp"))
            output.reply(EMPTY_OCR_RESPONSE)
        }
        WindowsOcrEngine(null, 3000) { if (starts.incrementAndGet() == 1) eof else fresh }.use { engine ->
            assertEquals(7L, engine.recognizeFile(File("test.bmp")).ocrLatencyMs)
            assertEquals(2, starts.get())
        }
    }
}

internal const val EMPTY_OCR_RESPONSE =
    """{"ok":true,"ms":7,"receiveMs":1.25,"convertMs":2.5,"scaleMs":3.75,"recognizeMs":1,"lines":[]}"""

internal fun BufferedWriter.reply(json: String) {
    write(json)
    newLine()
    flush()
}

internal fun InputStream.command(): String = buildString {
    while (true) {
        val b = read()
        check(b != -1) { "Unexpected command EOF" }
        if (b == 10) break
        append(b.toChar())
    }
}

internal class FakeOcrProcess(
    protocol: Int = 3,
    private val unblock: CountDownLatch = CountDownLatch(0),
    /** Runs before the greeting: a slow launch, CLR start or engine creation. */
    greeting: () -> Unit = {},
    /** Replaces the ready greeting, e.g. with a startup failure. */
    greetingLine: String? = null,
    /** What the helper wrote to stderr. */
    stderr: String = "",
    /** Reported once the script has returned. */
    private val exitCode: Int = 0,
    script: (InputStream, BufferedWriter) -> Unit,
) : Process() {
    private val commands = PipedInputStream()
    private val stdin = PipedOutputStream(commands)
    private val stdout = PipedInputStream()
    private val replies = PipedOutputStream(stdout)
    private val errors = ByteArrayInputStream(stderr.toByteArray(Charsets.UTF_8))
    val killed = CountDownLatch(1)
    private val exited = CountDownLatch(1)

    init {
        thread(isDaemon = true) {
            try {
                replies.bufferedWriter(Charsets.UTF_8).use {
                    greeting()
                    it.reply(greetingLine
                        ?: """{"ready":true,"protocol":$protocol,"active":"en-US","languages":["en-US","en-GB"]}""")
                    script(BufferedInputStream(commands), it)
                }
            } finally {
                exited.countDown()
            }
        }
    }

    override fun getOutputStream(): OutputStream = stdin
    override fun getInputStream(): InputStream = stdout
    override fun getErrorStream(): InputStream = errors
    override fun isAlive(): Boolean = exited.count != 0L
    override fun waitFor(): Int { exited.await(); return exitCode }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exited.await(timeout, unit)
    override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else exitCode
    override fun destroy() { destroyForcibly() }
    override fun destroyForcibly(): Process {
        stdin.close()
        unblock.countDown()
        killed.countDown()
        return this
    }
}
