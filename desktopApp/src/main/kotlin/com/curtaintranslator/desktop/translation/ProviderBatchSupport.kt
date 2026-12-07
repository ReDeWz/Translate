package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.ReadingLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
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

private fun ProviderHttpReply.answers(keys: List<String>) =
    this is ProviderHttpReply.Answers && keys.any { !values[it].isNullOrBlank() }

/** Sends [chunks] in order. [send] gets the endpoint (0 primary, 1 backup) and the keys. With a backup
 * and [hedgeAfterMs], a chunk the primary has not answered by then also goes to the backup: the first
 * reply that answers something wins and the other request is cancelled. */
internal suspend fun translateProviderChunks(
    chunks: List<List<String>>,
    engine: TranslationEngineType,
    hasFallback: Boolean = false,
    hedgeAfterMs: Long? = null,
    send: suspend (Int, List<String>) -> ProviderHttpReply,
): ProviderReply {
    val output = linkedMapOf<String, String>()
    val errors = mutableListOf<ProviderError>()
    data class Retry(val keys: List<String>, val readyAt: TimeSource.Monotonic.ValueTimeMark)
    val delayed = mutableListOf<Retry>()

    // May run concurrently with the other endpoint's attempt: it touches no shared state but the log.
    suspend fun attempt(endpoint: Int, keys: List<String>, number: Int): ProviderHttpReply {
        currentCoroutineContext().ensureActive()
        val started = TimeSource.Monotonic.markNow()
        val reply = send(endpoint, keys)
        if (reply is ProviderHttpReply.Failure) {
            logProviderError(engine, reply.error, endpoint, number, started.elapsedNow().inWholeMilliseconds, reply.type)
        }
        return reply
    }

    fun accept(keys: List<String>, reply: ProviderHttpReply) {
        when (reply) {
            is ProviderHttpReply.Failure -> errors += reply.error
            is ProviderHttpReply.Answers ->
                for (key in keys) reply.values[key]?.takeIf(String::isNotBlank)?.let { output[key] = it }
        }
        val missing = keys.count { it !in output }
        if (missing > 0) ReadingLog.event("event=provider_partial engine=${engine.name} requested=${keys.size} missing=$missing")
    }

    /** Completed attempts in completion order; a cancelled loser is not among them. */
    suspend fun hedged(keys: List<String>, afterMs: Long): List<Pair<Int, ProviderHttpReply>> = coroutineScope {
        val started = TimeSource.Monotonic.markNow()
        val primary = async { attempt(0, keys, 1) }
        val early = withTimeoutOrNull(afterMs) { primary.await() }
        if (early != null) return@coroutineScope listOf(0 to early)
        val racing = mutableMapOf(0 to primary, 1 to async { attempt(1, keys, 2) })
        val done = mutableListOf<Pair<Int, ProviderHttpReply>>()
        while (racing.isNotEmpty() && done.none { it.second.answers(keys) }) {
            val next = select<Pair<Int, ProviderHttpReply>> { racing.forEach { (endpoint, reply) -> reply.onAwait { endpoint to it } } }
            racing.remove(next.first)
            done += next
        }
        racing.values.forEach { it.cancel() }
        val winner = when (done.firstOrNull { it.second.answers(keys) }?.first) {
            0 -> "primary"
            1 -> "backup"
            else -> "none"
        }
        ReadingLog.event("event=provider_hedge engine=${engine.name} winner=$winner ms=${started.elapsedNow().inWholeMilliseconds}")
        done
    }

    for (keys in chunks) {
        val results = if (hasFallback && hedgeAfterMs != null) hedged(keys, hedgeAfterMs) else listOf(0 to attempt(0, keys, 1))
        results.forEach { (_, reply) -> accept(keys, reply) }
        val pending = keys.filterNot(output::containsKey)
        if (pending.isEmpty()) continue
        // The backup already had this chunk: Fast Web's two-attempt budget is spent.
        if (results.any { it.first == 1 }) continue
        val reply = results.single().second
        // A throttled request stays with its endpoint.
        if (reply is ProviderHttpReply.Failure && reply.retryable &&
            (!hasFallback || reply.error.status == 429 || reply.retryAfterMillis != null)
        ) {
            val wait = (reply.retryAfterMillis ?: TranslationTuning.DEFAULT_RETRY_MS).milliseconds
            delayed += Retry(pending, TimeSource.Monotonic.markNow() + wait)
        } else if (hasFallback) {
            accept(pending, attempt(1, pending, 2))
        }
    }
    // Give other chunks their first attempt before waiting on any Retry-After.
    for ((keys, readyAt) in delayed.sortedBy { it.readyAt }) {
        delay(-readyAt.elapsedNow())
        accept(keys, attempt(0, keys, 2))
    }
    return ProviderReply(output, errors)
}

/** Opens a connection ahead of use without user text. Logs the outcome and never throws. A reply
 * counts as success when [accept] takes its status; by default any reply means the connection is open. */
internal suspend fun warmUpConnection(
    client: HttpClient,
    engine: TranslationEngineType,
    request: HttpRequest,
    endpoint: Int? = null,
    accept: (Int) -> Boolean = { true },
): Boolean {
    val started = TimeSource.Monotonic.markNow()
    var type: String? = null
    val ok = try {
        accept(runInterruptible { client.send(request, HttpResponse.BodyHandlers.discarding()) }.statusCode())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        type = e.javaClass.simpleName
        false
    }
    ReadingLog.event("event=provider_warmup engine=${engine.name}" +
        (endpoint?.let { " endpoint=${if (it == 0) "primary" else "backup"}" } ?: "") +
        " ms=${started.elapsedNow().inWholeMilliseconds} ok=$ok" + (type?.let { " type=$it" } ?: ""))
    return ok
}

/** A HEAD to the root of [url]'s host: it opens the connection and carries no path, query or body. */
internal fun hostHead(url: String): HttpRequest {
    val uri = URI.create(url)
    return HttpRequest.newBuilder(URI(uri.scheme, null, uri.host, uri.port, "/", null, null))
        .timeout(TranslationTuning.WARM_UP_TIMEOUT)
        .method("HEAD", HttpRequest.BodyPublishers.noBody())
        .build()
}
