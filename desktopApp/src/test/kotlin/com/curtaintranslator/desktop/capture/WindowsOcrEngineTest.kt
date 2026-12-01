package com.curtaintranslator.desktop.capture

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.BufferedWriter
import java.io.File
import java.io.InputStream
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
    script: (InputStream, BufferedWriter) -> Unit,
) : Process() {
    private val commands = PipedInputStream()
    private val stdin = PipedOutputStream(commands)
    private val stdout = PipedInputStream()
    private val replies = PipedOutputStream(stdout)
    val killed = CountDownLatch(1)
    private val exited = CountDownLatch(1)

    init {
        thread(isDaemon = true) {
            try {
                replies.bufferedWriter(Charsets.UTF_8).use {
                    it.reply("""{"ready":true,"protocol":$protocol,"active":"en-US","languages":["en-US","en-GB"]}""")
                    script(BufferedInputStream(commands), it)
                }
            } finally {
                exited.countDown()
            }
        }
    }

    override fun getOutputStream(): OutputStream = stdin
    override fun getInputStream(): InputStream = stdout
    override fun getErrorStream(): InputStream = InputStream.nullInputStream()
    override fun isAlive(): Boolean = exited.count != 0L
    override fun waitFor(): Int { exited.await(); return 0 }
    override fun exitValue(): Int = if (isAlive) throw IllegalThreadStateException() else 0
    override fun destroy() { destroyForcibly() }
    override fun destroyForcibly(): Process {
        stdin.close()
        unblock.countDown()
        killed.countDown()
        return this
    }
}
