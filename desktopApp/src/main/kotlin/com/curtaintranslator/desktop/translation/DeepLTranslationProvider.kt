package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.SimpleJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.nio.charset.StandardCharsets

/**
 * Optional BYOK DeepL API translation provider supporting both Free (`:fx`) and Pro keys.
 */
class DeepLTranslationProvider private constructor(
    private val apiKeyProvider: () -> String,
    private val endpointProvider: (String) -> String,
) : ReportingTranslationProvider {

    constructor(apiKeyProvider: () -> String) : this(apiKeyProvider, Companion::endpointForKey)

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(TranslationTuning.DEEPL_CONNECT_TIMEOUT)
        .build()

    /** Opens the connection to the key's endpoint host (HEAD /, without the key). */
    override suspend fun warmUp() = withContext(Dispatchers.IO) {
        val key = apiKeyProvider().trim()
        if (key.isNotEmpty()) warmUpConnection(client, TranslationEngineType.DEEPL_API, hostHead(endpointProvider(key)))
        Unit
    }

    override suspend fun translateReporting(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): ProviderReply = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext ProviderReply(emptyMap())
        val key = apiKeyProvider().trim()
        if (key.isEmpty()) {
            // No key is a setup state, not a refusal: report it without sending anything.
            val error = ProviderError(ProviderErrorKind.AUTH)
            logProviderError(TranslationEngineType.DEEPL_API, error, endpoint = 0, attempt = 0, ms = 0)
            return@withContext ProviderReply(emptyMap(), listOf(error))
        }

        translateProviderChunks(texts.distinct().chunked(40), TranslationEngineType.DEEPL_API) { _, chunk ->
            requestTranslations(client, chunk, { buildRequest(key, chunk, sourceLang, targetLang) }, Companion::parseStrict)
        }
    }

    private fun buildRequest(
        apiKey: String,
        chunk: List<String>,
        sourceLang: String,
        targetLang: String,
    ): HttpRequest {
        val textsArray = chunk.joinToString(prefix = "[", postfix = "]") { SimpleJson.quote(it) }
        val payload = buildString {
            append('{')
            append("\"text\":").append(textsArray).append(',')
            append("\"source_lang\":").append(SimpleJson.quote(toDeepLSource(sourceLang))).append(',')
            append("\"target_lang\":").append(SimpleJson.quote(toDeepLTarget(targetLang)))
            append('}')
        }

        return HttpRequest.newBuilder()
            .uri(URI.create(endpointProvider(apiKey)))
            .timeout(TranslationTuning.DEEPL_REQUEST_TIMEOUT)
            .header("Authorization", "DeepL-Auth-Key $apiKey")
            .header("Content-Type", "application/json; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .build()
    }

    companion object {
        internal fun withEndpoint(apiKeyProvider: () -> String, endpoint: String) =
            DeepLTranslationProvider(apiKeyProvider) { endpoint }

        fun endpointForKey(apiKey: String): String =
            if (apiKey.trim().endsWith(":fx", ignoreCase = true)) {
                "https://api-free.deepl.com/v2/translate"
            } else {
                "https://api.deepl.com/v2/translate"
            }

        fun parseResponse(rawJson: String, originals: List<String>): Map<String, String> =
            answeredOrEmpty { parseStrict(rawJson, originals) }

        /** Throws when the reply cannot be read or does not answer one slot per input. */
        internal fun parseStrict(rawJson: String, originals: List<String>): Map<String, String> {
            val root = SimpleJson.parseObject(rawJson)
            val translations = root["translations"] as? List<*> ?: throw MalformedReplyException()
            return mapPositionalReply(originals, translations) { (it as? Map<*, *>)?.get("text") as? String }
        }

        private fun toDeepLSource(code: String): String = code.trim().uppercase().substringBefore('-')

        private fun toDeepLTarget(code: String): String = when (code.trim().lowercase()) {
            "en" -> "EN-US"
            "pt" -> "PT-PT"
            else -> code.trim().uppercase()
        }
    }
}
