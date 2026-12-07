package com.curtaintranslator.desktop.capture

import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Stable OCR helper failure codes. They are logged as `event=ocr_failure code=<NAME>`, sent by the helper as
 * `"code"` in its error replies and shown in the panel: never rename one.
 */
enum class OcrFailureCode {
    /** win-ocr-helper.exe was not found next to the app or in the build output. */
    HELPER_MISSING,
    /** Windows has no OCR language pack installed. */
    NO_LANGUAGE_PACK,
    /** The helper greeted with another protocol version, or with no readable greeting. */
    PROTOCOL_MISMATCH,
    /** The helper failed while creating its OCR engine. */
    STARTUP_FAILED,
    /** Launch, greeting, engine and language took longer than the startup budget. */
    STARTUP_TIMEOUT,
    /** A request missed its own deadline once the helper was ready. */
    REQUEST_TIMEOUT,
    /** The helper process ended or closed its pipes. */
    HELPER_EXITED,
    /** The helper rejected one frame header and kept running. */
    BAD_HEADER,
    /** The helper could not find the end of a bad pipe frame and exited. */
    BAD_HEADER_FATAL,
    /** The OCR engine failed on one frame or image. */
    RECOGNITION_ERROR,
    /** Shared memory could not be used; frames travel through the pipe. */
    MAP_UNAVAILABLE,
    /** The helper could not switch to the requested OCR language. */
    LANGUAGE_FAILED,
    /** The helper could not read an image file. */
    INPUT_UNREADABLE,
    /** The helper failed outside any one frame and exited. */
    HELPER_FATAL;

    companion object {
        /** The code a helper reply carries, or null when it has none or one this app does not know. */
        fun fromWire(value: Any?): OcrFailureCode? = (value as? String)?.let { name -> entries.firstOrNull { it.name == name } }
    }
}

/** What the panel shows about the OCR helper. */
sealed interface OcrHelperHealth {
    /** No helper requested yet, or the engine is closed. */
    data object Idle : OcrHelperHealth
    /** A helper is launching, greeting or selecting its language. */
    data object Starting : OcrHelperHealth
    data class Ready(val activeLanguage: String) : OcrHelperHealth
    /** The last helper failed with [code]; [sinceMs] is wall-clock time of the first failure with that code. */
    data class Failed(val code: OcrFailureCode, val sinceMs: Long) : OcrHelperHealth
}

/**
 * A typed helper failure that is not a broken transport, so it is never retried within a request.
 * [fields] holds extra sanitized `key=value` metadata for the log line; never a message, path or text.
 */
class OcrHelperException(
    val code: OcrFailureCode,
    message: String,
    internal val fields: String = "",
) : IllegalStateException(message)

/**
 * The last [MAX_LINES] stderr lines of one helper, each cut to [MAX_CHARS] characters. Raw lines can hold
 * paths or messages, so only [types] (exception type names and HRESULTs) ever reach the log.
 */
internal class HelperStderr {
    private val ring = ArrayDeque<String>(MAX_LINES)
    private val ended = CountDownLatch(1)
    @Volatile
    var lines = 0
        private set

    /** Reads [stream] to its end on a daemon thread; the helper can never block on a full stderr pipe. */
    fun drain(stream: InputStream): HelperStderr {
        thread(isDaemon = true, name = "windows-ocr-stderr") {
            try {
                InputStreamReader(stream, StandardCharsets.UTF_8).buffered().use { reader ->
                    val line = StringBuilder(MAX_CHARS)
                    var pending = false
                    while (true) {
                        val c = reader.read()
                        if (c < 0) break
                        if (c == '\n'.code) {
                            add(line.toString().trimEnd('\r'))
                            line.setLength(0)
                            pending = false
                        } else {
                            pending = true
                            if (line.length < MAX_CHARS) line.append(c.toChar())
                        }
                    }
                    if (pending) add(line.toString())
                }
            } catch (_: IOException) {
                // The pipe closes when the helper is killed; what was read so far stays.
            } finally {
                ended.countDown()
            }
        }
        return this
    }

    @Synchronized
    private fun add(line: String) {
        lines++
        if (ring.size == MAX_LINES) ring.removeFirst()
        ring.addLast(line.take(MAX_CHARS))
    }

    /** True once the helper closed stderr, waiting at most [timeoutMs]. */
    fun awaitEnd(timeoutMs: Long): Boolean = ended.await(timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)

    @Synchronized
    fun snapshot(): List<String> = ring.toList()

    /** Distinct exception type names and HRESULTs of the kept lines, in order, or `none`. */
    fun types(): String = snapshot().asSequence()
        .flatMap { line -> TOKEN.findAll(line).map { it.value } }
        .distinct().take(MAX_TYPES).joinToString(",").ifEmpty { "none" }

    companion object {
        const val MAX_LINES = 50
        const val MAX_CHARS = 300
        private const val MAX_TYPES = 8
        /** A token starts outside any word, path or quote: a folder named `MyError` never matches. */
        private val TOKEN = Regex("""(?<![\w.\\/:'"-])(?:[A-Z][A-Za-z0-9_.]*(?:Exception|Error)|0x[0-9A-Fa-f]{8})(?!\w)""")
    }
}

/** `type=<exception type> hresult=<0xXXXXXXXX>` of a helper error reply; anything else becomes `Unknown`/`none`. */
internal fun helperErrorFields(reply: Map<String, Any?>): String {
    val type = (reply["errorType"] as? String)
        ?.takeIf { it.length in 1..80 && it.all { c -> c.isLetterOrDigit() || c == '_' } } ?: "Unknown"
    val hresult = (reply["hresult"] as? String)?.takeIf { HRESULT.matches(it) } ?: "none"
    return "type=$type hresult=$hresult"
}

/** A helper-reported Windows error code, or `unknown`. */
internal fun winErrorField(value: Any?): String =
    (value as? Number)?.toDouble()?.takeIf { it >= 0 && it <= 0xFFFF && it == Math.floor(it) }?.toLong()?.toString() ?: "unknown"

private val HRESULT = Regex("0x[0-9A-Fa-f]{8}")
