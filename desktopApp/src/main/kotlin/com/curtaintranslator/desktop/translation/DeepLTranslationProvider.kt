package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Optional BYOK DeepL API translation provider supporting both Free (`:fx`) and Pro keys.
 */
class DeepLTranslationProvider(
    private val apiKeyProvider: () -> String,
) : TranslationProvider {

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

        val output = LinkedHashMap<String, String>(texts.size)
        for (chunk in texts.chunked(40)) {
            val translated = try {
                requestChunk(key, chunk, sourceLang, targetLang)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                ReadingLog.error("deepl_request", e)
                emptyMap()
            }
            output.putAll(translated)
        }
        output
    }

    private fun requestChunk(
        apiKey: String,
        chunk: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> {
        val textsArray = chunk.joinToString(prefix = "[", postfix = "]") { SimpleJson.quote(it) }
        val payload = buildString {
            append('{')
            append("\"text\":").append(textsArray).append(',')
            append("\"source_lang\":").append(SimpleJson.quote(toDeepLSource(sourceLang))).append(',')
            append("\"target_lang\":").append(SimpleJson.quote(toDeepLTarget(targetLang)))
            append('}')
        }

        val request = HttpRequest.newBuilder()
            .uri(URI.create(endpointForKey(apiKey)))
            .timeout(Duration.ofSeconds(15))
            .header("Authorization", "DeepL-Auth-Key $apiKey")
            .header("Content-Type", "application/json; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
            .build()

        val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) {
            ReadingLog.event("event=provider_http engine=deepl status=${response.statusCode()} blocks=${chunk.size}")
            return emptyMap()
        }
        return parseResponse(response.body(), chunk)
    }

    companion object {
        fun endpointForKey(apiKey: String): String =
            if (apiKey.trim().endsWith(":fx", ignoreCase = true)) {
                "https://api-free.deepl.com/v2/translate"
            } else {
                "https://api.deepl.com/v2/translate"
            }

        fun parseResponse(rawJson: String, originals: List<String>): Map<String, String> {
            val root = SimpleJson.parseObject(rawJson)
            val translations = root["translations"] as? List<*> ?: return emptyMap()
            val result = LinkedHashMap<String, String>(originals.size)
            for (i in originals.indices) {
                val item = translations.getOrNull(i) as? Map<*, *>
                val translated = (item?.get("text") as? String)?.trim()
                if (!translated.isNullOrEmpty()) result[originals[i]] = translated
            }
            return result
        }

        private fun toDeepLSource(code: String): String = code.trim().uppercase().substringBefore('-')

        private fun toDeepLTarget(code: String): String = when (code.trim().lowercase()) {
            "en" -> "EN-US"
            "pt" -> "PT-PT"
            else -> code.trim().uppercase()
        }
    }
}
