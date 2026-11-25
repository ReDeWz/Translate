package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Zero-cost, ultra-fast HTTP/2 web translator for instant desktop testing.
 * Translates unique missed blocks concurrently with bounded parallelism (no delimiter corruption).
 */
class FastWebTranslationProvider(
    private val maxConcurrency: Int = 6,
) : TranslationProvider {

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(6))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    override suspend fun translateBatch(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> = coroutineScope {
        if (texts.isEmpty()) return@coroutineScope emptyMap()
        val semaphore = Semaphore(maxConcurrency)
        val results = texts.map { original ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val translated = runCatching {
                        translateSingle(original, sourceLang, targetLang)
                    }.getOrNull()
                    if (!translated.isNullOrBlank()) original to translated else null
                }
            }
        }.awaitAll().filterNotNull()
        results.toMap()
    }

    private fun translateSingle(text: String, sourceLang: String, targetLang: String): String? {
        val sl = normalizeLangCode(sourceLang)
        val tl = normalizeLangCode(targetLang)
        val encoded = URLEncoder.encode(text, StandardCharsets.UTF_8)
        val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$sl&tl=$tl&dt=t&q=$encoded"

        val request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(Duration.ofSeconds(8))
            .header("User-Agent", "Mozilla/5.0")
            .GET()
            .build()

        val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) {
            return null
        }
        return parseSingleTranslateResponse(response.body()).takeIf { it.isNotBlank() }
    }

    companion object {
        fun parseSingleTranslateResponse(rawJson: String): String {
            val root = SimpleJson.parseArray(rawJson)
            val segments = root.firstOrNull() as? List<*> ?: return ""
            val sb = StringBuilder()
            for (seg in segments) {
                val pair = seg as? List<*> ?: continue
                val piece = pair.firstOrNull() as? String ?: continue
                sb.append(piece)
            }
            return sb.toString().trim()
        }

        private fun normalizeLangCode(code: String): String = when (code.lowercase()) {
            "zh" -> "zh-CN"
            else -> code.lowercase()
        }
    }
}
