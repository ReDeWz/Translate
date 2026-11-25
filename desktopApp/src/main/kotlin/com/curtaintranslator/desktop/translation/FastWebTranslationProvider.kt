package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration

/**
 * Zero-cost, ultra-fast batched web translator for Windows PC.
 * Sends up to 25 screen blocks in a SINGLE `POST /translate_a/t` request (eliminating per-block
 * burst HTTP 429 rate-limits) with automatic failover across endpoints.
 */
class FastWebTranslationProvider(
    private val maxBlocksPerRequest: Int = 25,
    private val maxEncodedCharsPerRequest: Int = 4800,
) : TranslationProvider {

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(6))
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    override suspend fun translateBatch(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyMap()

        val chunks = partitionIntoBatches(texts, maxBlocksPerRequest, maxEncodedCharsPerRequest)
        val output = LinkedHashMap<String, String>(texts.size)

        for (chunk in chunks) {
            val translated = translateChunkWithFailover(chunk, sourceLang, targetLang)
            output.putAll(translated)
        }
        output
    }

    private fun translateChunkWithFailover(
        chunk: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> {
        val sl = normalizeLangCode(sourceLang)
        val tl = normalizeLangCode(targetLang)
        val formBody = chunk.joinToString("&") { text ->
            "q=${URLEncoder.encode(text, StandardCharsets.UTF_8)}"
        }

        val endpoints = listOf(
            "https://translate.googleapis.com/translate_a/t?client=dict-chrome-ex&sl=$sl&tl=$tl",
            "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$sl&tl=$tl",
        )

        for (endpoint in endpoints) {
            val result = runCatching {
                val request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", CHROME_UA)
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                    .build()

                val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
                if (response.statusCode() in 200..299) {
                    parseBatchTranslateResponse(response.body(), chunk)
                } else {
                    emptyMap()
                }
            }.getOrDefault(emptyMap())

            if (result.isNotEmpty()) {
                return result
            }
        }
        return emptyMap()
    }

    companion object {
        private const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun partitionIntoBatches(
            texts: List<String>,
            maxItems: Int = 25,
            maxChars: Int = 4800,
        ): List<List<String>> {
            val batches = mutableListOf<List<String>>()
            var current = mutableListOf<String>()
            var currentChars = 0

            for (item in texts) {
                val estLen = item.length * 2 + 4
                if (current.isNotEmpty() && (current.size >= maxItems || currentChars + estLen > maxChars)) {
                    batches.add(current)
                    current = mutableListOf()
                    currentChars = 0
                }
                current.add(item)
                currentChars += estLen
            }
            if (current.isNotEmpty()) {
                batches.add(current)
            }
            return batches
        }

        /**
         * Parses `translate_a/t` responses for both explicit-source (`["t1","t2"]`) and
         * auto-detect (`[["t1","en"],["t2","en"]]`) shapes cleanly.
         */
        fun parseBatchTranslateResponse(rawJson: String, originals: List<String>): Map<String, String> {
            val parsed = runCatching { SimpleJson.parse(rawJson) }.getOrNull() ?: return emptyMap()
            val out = LinkedHashMap<String, String>(originals.size)

            when (parsed) {
                is String -> {
                    val trimmed = parsed.trim()
                    if (originals.size == 1 && trimmed.isNotEmpty()) {
                        out[originals[0]] = trimmed
                    }
                }
                is List<*> -> {
                    for (i in originals.indices) {
                        val entry = parsed.getOrNull(i) ?: continue
                        val translated = when (entry) {
                            is String -> entry.trim()
                            is List<*> -> (entry.firstOrNull() as? String)?.trim().orEmpty()
                            else -> ""
                        }
                        if (translated.isNotEmpty()) {
                            out[originals[i]] = translated
                        }
                    }
                }
            }
            return out
        }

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
