package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Optional BYOK DeepL API translation provider supporting both Free (`:fx`) and Pro keys.
 */
class DeepLTranslationProvider private constructor(
    private val apiKeyProvider: () -> String,
    private val endpointProvider: (String) -> String,
) : TranslationProvider {

    constructor(apiKeyProvider: () -> String) : this(apiKeyProvider, Companion::endpointForKey)

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(6))
        .build()

    override suspend fun translateBatch(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> = withContext(Dispatchers.IO) {
        val key = apiKeyProvider().trim()
        if (texts.isEmpty() || key.isEmpty()) return@withContext emptyMap()

        translateProviderChunks(texts.distinct().chunked(40), "deepl") { _, chunk ->
            requestTranslations(
                client, "deepl", chunk, { buildRequest(key, chunk, sourceLang, targetLang) }, Companion::parseResponse,
            )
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
            .timeout(Duration.ofSeconds(15))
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

        fun parseResponse(rawJson: String, originals: List<String>): Map<String, String> {
            val root = SimpleJson.parseObject(rawJson)
            val translations = root["translations"] as? List<*> ?: return emptyMap()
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
