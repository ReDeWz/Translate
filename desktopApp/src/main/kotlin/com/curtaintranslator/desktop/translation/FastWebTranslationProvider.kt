package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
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

        val plan = texts.distinct().associateWith { splitText(it, maxEncodedCharsPerRequest - 2) }
        val fragments = plan.values.flatten().map { it.first }.filter { it.isNotEmpty() }.distinct()
        val translated = mutableMapOf<String, String>()
        for (chunk in partitionIntoBatches(fragments, maxBlocksPerRequest, maxEncodedCharsPerRequest)) {
            translated.putAll(translateChunkWithFailover(chunk, sourceLang, targetLang))
        }
        assemble(plan, translated)
    }

    private suspend fun translateChunkWithFailover(
        chunk: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> {
        val sl = normalizeLangCode(sourceLang)
        val tl = normalizeLangCode(targetLang)

        val endpoints = listOf(
            "https://translate.googleapis.com/translate_a/t?client=dict-chrome-ex&sl=$sl&tl=$tl",
            "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$sl&tl=$tl",
        )

        return recoverMissing(chunk, endpoints) { endpoint, pending ->
            val formBody = pending.joinToString("&") { "q=" + URLEncoder.encode(it, StandardCharsets.UTF_8) }
            try {
                val request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("User-Agent", CHROME_UA)
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
                    .build()

                val response = runInterruptible { client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)) }
                if (response.statusCode() in 200..299) {
                    parseBatchTranslateResponse(response.body(), pending)
                } else {
                    ReadingLog.event("event=provider_http engine=web status=${response.statusCode()} blocks=${pending.size}")
                    emptyMap()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                ReadingLog.error("web_request", e)
                emptyMap()
            }
        }
    }

    companion object {
        private const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        internal suspend fun recoverMissing(chunk: List<String>, endpoints: List<String>,
            send: suspend (String, List<String>) -> Map<String, String>): Map<String, String> {
            val out = linkedMapOf<String,String>()
            for (endpoint in endpoints) {
                val pending = chunk.filterNot(out::containsKey)
                if (pending.isEmpty()) break
                val response = send(endpoint, pending)
                for (key in pending) response[key]?.takeIf { it.isNotBlank() }?.let { out[key] = it }
                val missing = chunk.size - out.size
                if (missing > 0) ReadingLog.event("event=provider_partial engine=web requested=${pending.size} missing=$missing")
            }
            return out
        }

        // URLEncoder emits one ASCII character for spaces and form-safe characters;
        // every other UTF-8 byte is escaped as three ASCII characters.
        internal fun formSize(cp: Int) = when {
            cp in 65..90 || cp in 97..122 || cp in 48..57 || cp == 32 || cp == 42 || cp == 45 || cp == 46 || cp == 95 -> 1
            cp < 128 -> 3
            cp < 2048 -> 6
            cp <= 65535 -> 9
            else -> 12
        }

        /** Each fragment retains its untranslated trailing whitespace. Prefer the last word boundary. */
        internal fun splitText(s: String, budget: Int): List<Pair<String,String>> {
            require(budget >= 12)
            val parts = mutableListOf<Pair<String,String>>()
            var start = 0
            while (start < s.length) {
                var i = start
                var count = 0
                var boundary = -1
                var sentence = -1
                while (i < s.length) {
                    val cp = s.codePointAt(i)
                    val cost = formSize(cp)
                    if (count + cost > budget) break
                    i += Character.charCount(cp)
                    if (Character.isWhitespace(cp)) {
                        boundary = i
                        if (i >= start + 2 && s[i-2] in ".!?\u2026") sentence = i
                    }
                    count += cost
                }
                val end = when {
                    i == s.length -> i
                    // Do not cut a sentence if there is a useful break in the latter half.
                    sentence > start + (i-start)/2 -> sentence
                    boundary > start && !s[i].isWhitespace() -> boundary
                    else -> i
                }
                var next = end
                while (next < s.length && s[next].isWhitespace()) next++
                val segment = s.substring(start, end).trimEnd()
                parts += segment to s.substring(start + segment.length, next)
                start = next
            }
            return parts
        }

        internal fun assemble(plan: Map<String,List<Pair<String,String>>>, translated: Map<String,String>) =
            buildMap<String,String> {
                for ((original, pieces) in plan) {
                    if (pieces.any { it.first.isNotEmpty() && it.first !in translated }) continue
                    if (pieces.any { it.first.isNotEmpty() })
                        put(original, pieces.joinToString("") { (text, space) -> translated[text].orEmpty() + space })
                }
            }

        fun partitionIntoBatches(
            texts: List<String>,
            maxItems: Int = 25,
            maxChars: Int = 4800,
        ): List<List<String>> {
            require(maxItems > 0 && maxChars >= 2)
            val batches = mutableListOf<List<String>>()
            var current = mutableListOf<String>()
            var currentChars = 0

            for (item in texts) {
                val estLen = 2 + URLEncoder.encode(item, StandardCharsets.UTF_8).length
                if (current.isNotEmpty() && (current.size >= maxItems || currentChars + 1 + estLen > maxChars)) {
                    batches.add(current)
                    current = mutableListOf()
                    currentChars = 0
                }
                current.add(item)
                currentChars += estLen + if (current.size > 1) 1 else 0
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
                    // The service supplies no IDs: a shortened list cannot be mapped safely.
                    if (parsed.size != originals.size) return emptyMap()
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
