package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.ReadingLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** A 2xx reply that cannot be tied to its inputs. Carries no message: replies may hold user text. */
internal class MalformedReplyException : Exception(null, null, false, false)

/** Throws [MalformedReplyException] unless the reply has exactly one slot per input. */
internal fun mapPositionalReply(
    originals: List<String>,
    entries: List<*>,
    textOf: (Any?) -> String?,
): Map<String, String> {
    // Without IDs, only an exact-size list can tie a slot (including null) to its input.
    if (originals.size != entries.size) throw MalformedReplyException()
    return buildMap {
        entries.forEachIndexed { index, entry ->
            textOf(entry)?.trim()?.takeIf(String::isNotEmpty)?.let { put(originals[index], it) }
        }
    }
}

/** Lenient form of a strict parser, for callers that only want the answered keys. */
internal inline fun answeredOrEmpty(parse: () -> Map<String, String>): Map<String, String> = try {
    parse()
} catch (_: MalformedReplyException) {
    emptyMap()
} catch (_: RuntimeException) {
    emptyMap()
}

internal sealed interface ProviderHttpReply {
    data class Answers(val values: Map<String, String>) : ProviderHttpReply

    /** [type] names the exception class behind a thrown failure; never its message. */
    data class Failure(val error: ProviderError, val retryAfterMillis: Long? = null, val type: String? = null) :
        ProviderHttpReply {
        val retryable get() = error.status.let { it == 429 || (it != null && it in 500..599) }
    }
}

private fun retryAfterMillis(value: String, now: Instant): Long? {
    val header = value.trim()
    if (header.isNotEmpty() && header.all { it in '0'..'9' }) {
        val limit = TranslationTuning.MAX_RETRY_AFTER_MS
        return (header.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(limit / 1_000) * 1_000
    }
    return try {
        val deadline = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        java.time.Duration.between(now, deadline).toMillis().coerceIn(0L, TranslationTuning.MAX_RETRY_AFTER_MS)
    } catch (_: DateTimeParseException) {
        null
    }
}

/** One HTTP attempt. Never throws except for cancellation; every failure comes back typed. */
internal suspend fun requestTranslations(
    client: HttpClient,
    originals: List<String>,
    request: () -> HttpRequest,
    parse: (String, List<String>) -> Map<String, String>,
    kindOf: (Int) -> ProviderErrorKind = ::kindForStatus,
): ProviderHttpReply = try {
    currentCoroutineContext().ensureActive()
    val httpRequest = request()
    val response = runInterruptible { client.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)) }
    val status = response.statusCode()
    if (status in 200..299) {
        try {
            ProviderHttpReply.Answers(parse(response.body(), originals))
        } catch (_: MalformedReplyException) {
            ProviderHttpReply.Failure(ProviderError(ProviderErrorKind.PARSE, status))
        } catch (e: RuntimeException) {
            ProviderHttpReply.Failure(ProviderError(ProviderErrorKind.PARSE, status), type = e.javaClass.simpleName)
        }
    } else {
        val failure = ProviderHttpReply.Failure(ProviderError(kindOf(status), status))
        if (!failure.retryable) failure else {
            val header = response.headers().firstValue("Retry-After").orElse(null)
            failure.copy(retryAfterMillis = header?.let { retryAfterMillis(it, Instant.now()) })
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    ProviderHttpReply.Failure(ProviderError(ProviderErrorKind.NETWORK), type = e.javaClass.simpleName)
}

/** Sends [chunks] in order. [send] gets the endpoint (0 primary, 1 backup) and the keys. */
internal suspend fun translateProviderChunks(
    chunks: List<List<String>>,
    engine: TranslationEngineType,
    hasFallback: Boolean = false,
    send: suspend (Int, List<String>) -> ProviderHttpReply,
): ProviderReply {
    val output = linkedMapOf<String, String>()
    val errors = mutableListOf<ProviderError>()
    data class Retry(val keys: List<String>, val readyAt: TimeSource.Monotonic.ValueTimeMark)
    val delayed = mutableListOf<Retry>()

    suspend fun attempt(endpoint: Int, keys: List<String>, number: Int): ProviderHttpReply {
        currentCoroutineContext().ensureActive()
        val started = TimeSource.Monotonic.markNow()
        val reply = send(endpoint, keys)
        if (reply is ProviderHttpReply.Failure) {
            errors += reply.error
            logProviderError(engine, reply.error, endpoint, number, started.elapsedNow().inWholeMilliseconds, reply.type)
        } else if (reply is ProviderHttpReply.Answers) {
            for (key in keys) reply.values[key]?.takeIf(String::isNotBlank)?.let { output[key] = it }
        }
        val missing = keys.count { it !in output }
        if (missing > 0) ReadingLog.event("event=provider_partial engine=${engine.name} requested=${keys.size} missing=$missing")
        return reply
    }

    for (keys in chunks) {
        val reply = attempt(0, keys, 1)
        val pending = keys.filterNot(output::containsKey)
        if (pending.isEmpty()) continue
        // Match Fast Web's two-attempt budget. A throttled request stays with its endpoint.
        if (reply is ProviderHttpReply.Failure && reply.retryable &&
            (!hasFallback || reply.error.status == 429 || reply.retryAfterMillis != null)
        ) {
            val wait = (reply.retryAfterMillis ?: TranslationTuning.DEFAULT_RETRY_MS).milliseconds
            delayed += Retry(pending, TimeSource.Monotonic.markNow() + wait)
        } else if (hasFallback) {
            attempt(1, pending, 2)
        }
    }
    // Give other chunks their first attempt before waiting on any Retry-After.
    for ((keys, readyAt) in delayed.sortedBy { it.readyAt }) {
        delay(-readyAt.elapsedNow())
        attempt(0, keys, 2)
    }
    return ProviderReply(output, errors)
}
