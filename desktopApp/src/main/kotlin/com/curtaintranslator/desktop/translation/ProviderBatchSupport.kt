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

internal fun mapPositionalReply(
    originals: List<String>,
    entries: List<*>,
    textOf: (Any?) -> String?,
): Map<String, String> {
    // Without IDs, only an exact-size list can tie a slot (including null) to its input.
    if (originals.size != entries.size) return emptyMap()
    return buildMap {
        entries.forEachIndexed { index, entry ->
            textOf(entry)?.trim()?.takeIf(String::isNotEmpty)?.let { put(originals[index], it) }
        }
    }
}

internal sealed interface ProviderHttpReply {
    data class Answers(val values: Map<String, String>) : ProviderHttpReply
    data class Retryable(val status: Int, val retryAfterMillis: Long?) : ProviderHttpReply
    data object Failed : ProviderHttpReply
}

private const val MAX_RETRY_MILLIS = 2_000L
private const val DEFAULT_RETRY_MILLIS = 100L

private fun retryAfterMillis(value: String, now: Instant): Long? {
    val header = value.trim()
    if (header.isNotEmpty() && header.all { it in '0'..'9' }) {
        return (header.toLongOrNull() ?: Long.MAX_VALUE).coerceAtMost(MAX_RETRY_MILLIS / 1_000) * 1_000
    }
    return try {
        val deadline = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()
        java.time.Duration.between(now, deadline).toMillis().coerceIn(0L, MAX_RETRY_MILLIS)
    } catch (_: DateTimeParseException) {
        null
    }
}

internal suspend fun requestTranslations(
    client: HttpClient,
    engine: String,
    originals: List<String>,
    request: () -> HttpRequest,
    parse: (String, List<String>) -> Map<String, String>,
): ProviderHttpReply = try {
    currentCoroutineContext().ensureActive()
    val httpRequest = request()
    val response = runInterruptible { client.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)) }
    val status = response.statusCode()
    if (status in 200..299) {
        ProviderHttpReply.Answers(parse(response.body(), originals))
    } else {
        ReadingLog.event("event=provider_http engine=$engine status=$status blocks=${originals.size}")
        if (status == 429 || status in 500..599) {
            val header = response.headers().firstValue("Retry-After").orElse(null)
            ProviderHttpReply.Retryable(status, header?.let { retryAfterMillis(it, Instant.now()) })
        } else {
            ProviderHttpReply.Failed
        }
    }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    ReadingLog.error("${engine}_request", e)
    ProviderHttpReply.Failed
}

internal suspend fun translateProviderChunks(
    chunks: List<List<String>>,
    engine: String,
    hasFallback: Boolean = false,
    send: suspend (Int, List<String>) -> ProviderHttpReply,
): Map<String, String> {
    val output = linkedMapOf<String, String>()
    data class Retry(val keys: List<String>, val readyAt: TimeSource.Monotonic.ValueTimeMark)
    val delayed = mutableListOf<Retry>()

    suspend fun attempt(endpoint: Int, keys: List<String>): ProviderHttpReply {
        currentCoroutineContext().ensureActive()
        val reply = send(endpoint, keys)
        if (reply is ProviderHttpReply.Answers) {
            for (key in keys) reply.values[key]?.takeIf(String::isNotBlank)?.let { output[key] = it }
        }
        val missing = keys.count { it !in output }
        if (missing > 0) ReadingLog.event("event=provider_partial engine=$engine requested=${keys.size} missing=$missing")
        return reply
    }

    for (keys in chunks) {
        val reply = attempt(0, keys)
        val pending = keys.filterNot(output::containsKey)
        if (pending.isEmpty()) continue
        // Match Fast Web's two-attempt budget. A throttled request stays with its endpoint.
        if (reply is ProviderHttpReply.Retryable &&
            (!hasFallback || reply.status == 429 || reply.retryAfterMillis != null)
        ) {
            val wait = (reply.retryAfterMillis ?: DEFAULT_RETRY_MILLIS).milliseconds
            delayed += Retry(pending, TimeSource.Monotonic.markNow() + wait)
        } else if (hasFallback) {
            attempt(1, pending)
        }
    }
    // Give other chunks their first attempt before waiting on any Retry-After.
    for ((keys, readyAt) in delayed.sortedBy { it.readyAt }) {
        delay(-readyAt.elapsedNow())
        attempt(0, keys)
    }
    return output
}
