package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.shared.translation.TranslationProvider

/** Why a provider request produced no usable answer. A final kind needs the user (key, plan or
 * model): the queue stops retrying it until a new provider instance or an explicit health reset. */
enum class ProviderErrorKind(val isFinal: Boolean) {
    /** HTTP 401 or 403: the key or the endpoint refuses the request. */
    AUTH(true),
    /** HTTP 456 (DeepL) or 402: the plan's quota is used up. */
    QUOTA(true),
    /** HTTP 429. */
    THROTTLED(false),
    /** HTTP 5xx, or any other unexpected status. */
    SERVER(false),
    /** A 2xx reply that cannot be read, or that does not answer exactly one slot per input. */
    PARSE(false),
    /** I/O failure or timeout before a reply. */
    NETWORK(false),
    /** Ollama: no model selected, or the selected model is not installed. */
    MISSING_MODEL(true),
}

/** One failed attempt. [status] is the HTTP status when the server replied. */
data class ProviderError(val kind: ProviderErrorKind, val status: Int? = null)

/** What one provider call returned: the answered keys and every typed failure seen on the way. */
class ProviderReply(val values: Map<String, String>, val errors: List<ProviderError> = emptyList())

/** Health of one engine as the translation queue last saw it. */
sealed interface ProviderHealth {
    data object Ok : ProviderHealth

    /** Transient failures since [sinceMs] (translation queue clock); [kind] is the latest one. */
    data class Degraded(val kind: ProviderErrorKind, val sinceMs: Long) : ProviderHealth

    /** A final failure: nothing is retried until a new provider instance or a health reset. */
    data class Failed(val kind: ProviderErrorKind) : ProviderHealth
}

/** Desktop providers report typed failures and can open their connection before the first request. */
interface ReportingTranslationProvider : TranslationProvider {
    suspend fun translateReporting(texts: List<String>, sourceLang: String, targetLang: String): ProviderReply

    /** Opens the connection (or loads the model) without sending user text. Never throws. */
    suspend fun warmUp() {}

    override suspend fun translateBatch(texts: List<String>, sourceLang: String, targetLang: String) =
        translateReporting(texts, sourceLang, targetLang).values
}

/** Warms a reporting provider; a no-op for any other provider. */
suspend fun TranslationProvider.warmUp() {
    (this as? ReportingTranslationProvider)?.warmUp()
}

/** A plain provider reports no typed failures: an empty or thrown reply is all the queue sees. */
internal suspend fun TranslationProvider.translateWithReport(
    texts: List<String>,
    sourceLang: String,
    targetLang: String,
): ProviderReply = if (this is ReportingTranslationProvider) translateReporting(texts, sourceLang, targetLang)
else ProviderReply(translateBatch(texts, sourceLang, targetLang))

internal fun kindForStatus(status: Int): ProviderErrorKind = when (status) {
    401, 403 -> ProviderErrorKind.AUTH
    402, 456 -> ProviderErrorKind.QUOTA
    429 -> ProviderErrorKind.THROTTLED
    else -> ProviderErrorKind.SERVER
}

/** Metadata only. [endpoint] 0 is the primary endpoint; [attempt] 0 means nothing was sent. */
internal fun logProviderError(
    engine: TranslationEngineType,
    error: ProviderError,
    endpoint: Int,
    attempt: Int,
    ms: Long,
    type: String? = null,
) = ReadingLog.event(
    "event=provider_error engine=${engine.name} kind=${error.kind} status=${error.status ?: "none"} " +
        "endpoint=${if (endpoint == 0) "primary" else "backup"} attempt=$attempt ms=$ms" +
        (type?.let { " type=$it" } ?: ""),
)
