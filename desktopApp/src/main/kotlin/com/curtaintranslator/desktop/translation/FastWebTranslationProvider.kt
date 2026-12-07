package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.SimpleJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.nio.charset.StandardCharsets

/**
 * Zero-cost, ultra-fast batched web translator for Windows PC.
 * Sends up to 25 screen blocks in a SINGLE `POST /translate_a/t` request (eliminating per-block
 * burst HTTP 429 rate-limits) with automatic failover across endpoints. A chunk the primary
 * endpoint has not answered after [TranslationTuning.FAST_WEB_HEDGE_AFTER_MS] also goes to the
 * backup endpoint; the first answer wins.
 */
class FastWebTranslationProvider private constructor(
    private val maxBlocksPerRequest: Int,
    private val maxEncodedCharsPerRequest: Int,
    private val endpointsFor: (String, String) -> List<String>,
) : ReportingTranslationProvider {

    constructor() : this(25, 4800)

    constructor(maxBlocksPerRequest: Int = 25, maxEncodedCharsPerRequest: Int = 4800) :
        this(maxBlocksPerRequest, maxEncodedCharsPerRequest, { sl, tl ->
            listOf(
                "https://translate.googleapis.com/translate_a/t?client=dict-chrome-ex&sl=$sl&tl=$tl",
                "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$sl&tl=$tl",
            )
        })

    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(TranslationTuning.FAST_WEB_CONNECT_TIMEOUT)
        .followRedirects(HttpClient.Redirect.NORMAL)
        .build()

    /** Opens the connection to each endpoint host (HEAD /) so the first chunk skips the handshake. */
    override suspend fun warmUp() = withContext(Dispatchers.IO) {
        val hosts = endpointsFor("en", "es").map(::hostHead).distinctBy { it.uri() }
        hosts.mapIndexed { endpoint, request ->
            async { warmUpConnection(client, TranslationEngineType.FAST_WEB, request, endpoint) }
        }.awaitAll()
        Unit
    }

    override suspend fun translateReporting(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): ProviderReply = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext ProviderReply(emptyMap())

        val plan = texts.distinct().associateWith { splitText(it, maxEncodedCharsPerRequest - 2) }
        val fragments = plan.values.flatten().map { it.first }.filter { it.isNotEmpty() }.distinct()
        val endpoints = endpointsFor(normalizeLangCode(sourceLang), normalizeLangCode(targetLang))
        val chunks = partitionIntoBatches(fragments, maxBlocksPerRequest, maxEncodedCharsPerRequest)
        val translated = translateProviderChunks(
            chunks, TranslationEngineType.FAST_WEB, hasFallback = endpoints.size == 2,
            hedgeAfterMs = TranslationTuning.FAST_WEB_HEDGE_AFTER_MS,
        ) { endpoint, pending ->
            requestTranslations(client, pending, { buildRequest(endpoints[endpoint], pending) }, Companion::parseBatchStrict)
        }
        ProviderReply(assemble(plan, translated.values), translated.errors)
    }

    private fun buildRequest(endpoint: String, pending: List<String>): HttpRequest {
        val formBody = pending.joinToString("&") { "q=" + URLEncoder.encode(it, StandardCharsets.UTF_8) }
        return HttpRequest.newBuilder()
            .uri(URI.create(endpoint))
            .timeout(TranslationTuning.FAST_WEB_REQUEST_TIMEOUT)
            .header("User-Agent", CHROME_UA)
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
            .build()
    }

    companion object {
        internal fun withEndpoints(primary: String, backup: String) =
            FastWebTranslationProvider(25, 4800) { _, _ -> listOf(primary, backup) }

        private const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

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
        fun parseBatchTranslateResponse(rawJson: String, originals: List<String>): Map<String, String> =
            answeredOrEmpty { parseBatchStrict(rawJson, originals) }

        /** Throws when the reply cannot be read or does not answer one slot per input. */
        internal fun parseBatchStrict(rawJson: String, originals: List<String>): Map<String, String> =
            when (val parsed = SimpleJson.parse(rawJson)) {
                is String -> mapPositionalReply(originals, listOf(parsed)) { it as? String }
                is List<*> -> mapPositionalReply(originals, parsed) { entry ->
                    when (entry) {
                        is String -> entry
                        is List<*> -> entry.firstOrNull() as? String
                        else -> null
                    }
                }
                else -> throw MalformedReplyException()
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
