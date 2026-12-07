package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.SimpleJson
import com.curtaintranslator.shared.translation.CachedTranslationPipeline
import com.curtaintranslator.shared.translation.TranslationCache
import com.curtaintranslator.shared.translation.TranslationProvider
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProviderHttpIntegrityTest {
    private val originals = listOf("Filter", "Sort", "Read")

    @Test fun deepLRejectsMissingMiddleEntry() = checkCardinality(Engine.DEEPL, listOf("Filtro", "Leer"))
    @Test fun ollamaRejectsMissingMiddleEntry() = checkCardinality(Engine.OLLAMA, listOf("Filtro", "Leer"))
    @Test fun fastWebRejectsMissingMiddleEntry() = checkCardinality(Engine.WEB, listOf("Filtro", "Leer"))
    @Test fun deepLRejectsExtraEntry() = checkCardinality(Engine.DEEPL, listOf("Filtro", "Ordenar", "Leer", "Extra"))
    @Test fun ollamaRejectsExtraEntry() = checkCardinality(Engine.OLLAMA, listOf("Filtro", "Ordenar", "Leer", "Extra"))
    @Test fun fastWebRejectsExtraEntry() = checkCardinality(Engine.WEB, listOf("Filtro", "Ordenar", "Leer", "Extra"))

    private fun checkCardinality(engine: Engine, entries: List<String>) = runBlocking {
        loopback({ it.reply(200, engine.body(entries)) }) { server ->
            val provider = engine.provider(server)
            assertEquals(emptyMap(), provider.translateBatch(originals, "en", "es"), entries.toString())
            val reply = provider.reporting().translateReporting(originals, "en", "es")
            assertEquals(emptyMap(), reply.values)
            assertTrue(reply.errors.isNotEmpty() && reply.errors.all { it == ProviderError(ProviderErrorKind.PARSE, 200) },
                "${engine.name} ${reply.errors}")
        }
    }

    @Test fun httpStatusesBecomeTypedErrorsAndEachFailedAttemptIsLogged() = runBlocking {
        val cases = listOf(401 to ProviderErrorKind.AUTH, 403 to ProviderErrorKind.AUTH, 402 to ProviderErrorKind.QUOTA,
            456 to ProviderErrorKind.QUOTA, 429 to ProviderErrorKind.THROTTLED, 503 to ProviderErrorKind.SERVER)
        for ((status, kind) in cases) {
            LogCapture().use { log ->
                loopback({ it.reply(status, "") }) { server ->
                    val reply = Engine.DEEPL.provider(server).reporting().translateReporting(listOf("Filter"), "en", "es")
                    assertEquals(emptyMap(), reply.values)
                    assertEquals(ProviderError(kind, status), reply.errors.first(), "HTTP $status")
                    val first = log.named("provider_error").first()
                    assertTrue(first.matches(Regex("event=provider_error engine=DEEPL_API kind=$kind status=$status " +
                        "endpoint=primary attempt=1 ms=\\d+")), first)
                }
            }
        }
        LogCapture().use { log ->
            loopback({ it.reply(403, "") }) { server ->
                val reply = Engine.WEB.provider(server).reporting().translateReporting(listOf("Filter"), "en", "es")
                assertEquals(List(2) { ProviderError(ProviderErrorKind.AUTH, 403) }, reply.errors)
                val lines = log.named("provider_error")
                assertTrue(lines[0].contains("engine=FAST_WEB kind=AUTH status=403 endpoint=primary attempt=1 "), lines[0])
                assertTrue(lines[1].contains("engine=FAST_WEB kind=AUTH status=403 endpoint=backup attempt=2 "), lines[1])
            }
        }
    }

    @Test fun droppedConnectionIsANetworkErrorWithoutStatus() = runBlocking {
        LogCapture().use { log ->
            val reply = droppingServer { port ->
                DeepLTranslationProvider.withEndpoint({ "fake-key" }, "http://127.0.0.1:$port/deepl")
                    .translateReporting(listOf("Filter"), "en", "es")
            }
            assertEquals(listOf(ProviderError(ProviderErrorKind.NETWORK)), reply.errors)
            val line = log.named("provider_error").single()
            assertTrue(line.matches(Regex("event=provider_error engine=DEEPL_API kind=NETWORK status=none " +
                "endpoint=primary attempt=1 ms=\\d+ type=\\w+")), line)
        }
    }

    @Test fun ollamaReportsAMissingModelWithoutAndWithARequest() = runBlocking {
        val calls = AtomicInteger()
        LogCapture().use { log ->
            loopback({ calls.incrementAndGet(); it.reply(404, """{"error":"model not found"}""") }) { server ->
                val unselected = OllamaTranslationProvider(server, { " " }).translateReporting(listOf("Filter"), "en", "es")
                assertEquals(listOf(ProviderError(ProviderErrorKind.MISSING_MODEL)), unselected.errors)
                assertEquals(0, calls.get())
                val uninstalled = OllamaTranslationProvider(server, { "absent" }).translateReporting(listOf("Filter"), "en", "es")
                assertEquals(listOf(ProviderError(ProviderErrorKind.MISSING_MODEL, 404)), uninstalled.errors)
                assertEquals(1, calls.get())
            }
            val lines = log.named("provider_error")
            assertTrue(lines[0].startsWith("event=provider_error engine=OLLAMA_LOCAL kind=MISSING_MODEL status=none " +
                "endpoint=primary attempt=0 "), lines[0])
            assertTrue(lines[1].startsWith("event=provider_error engine=OLLAMA_LOCAL kind=MISSING_MODEL status=404 " +
                "endpoint=primary attempt=1 "), lines[1])
        }
    }

    @Test fun ollamaAsksForJsonSizedToTheBatchAndReadsAnItemsObject() = runBlocking {
        val bodies = CopyOnWriteArrayList<String>()
        loopback({ exchange ->
            bodies.add(exchange.requestBody.reader().readText())
            exchange.reply(200, Engine.OLLAMA.content("""{"items":[{"id":1,"text":"Ordenar"},{"id":0,"text":"Filtro"}]}"""))
        }) { server ->
            val provider = OllamaTranslationProvider(server, { "fake-model" })
            assertEquals(mapOf("Filter" to "Filtro", "Sort" to "Ordenar"),
                provider.translateBatch(listOf("Filter", "Sort"), "en", "es"))
            provider.translateBatch(listOf("long ".repeat(600), "Sort"), "en", "es")
        }
        val (short, long) = bodies.map { SimpleJson.parseObject(it) }
        assertEquals("json", short["format"])
        fun predict(body: Map<String, Any?>) = ((body["options"] as Map<*, *>)["num_predict"] as Double).toInt()
        assertTrue(predict(short) >= 256, "${predict(short)}")
        assertTrue(predict(long) >= 3_000 && predict(long) > predict(short), "${predict(short)} -> ${predict(long)}")
    }

    @Test fun ollamaProviderAndQueueShareOneBatchSize() = runBlocking {
        val sizes = CopyOnWriteArrayList<Int>()
        loopback({ exchange ->
            val body = SimpleJson.parseObject(exchange.requestBody.reader().readText())
            val items = SimpleJson.parseArray(((body["messages"] as List<*>).last() as Map<*, *>)["content"] as String)
            sizes.add(items.size)
            exchange.reply(200, Engine.OLLAMA.body(List(items.size) { "ok $it" }))
        }) { server ->
            OllamaTranslationProvider(server, { "fake-model" }).translateBatch(List(25) { "item $it" }, "en", "es")
        }
        assertEquals(listOf(12, 12, 1), sizes)
    }

    @Test fun ollamaModelListingLogsFailuresInsteadOfHidingThem() = runBlocking {
        LogCapture().use { log ->
            loopback({ it.reply(500, "") }) { server ->
                assertEquals(emptyList(), OllamaTranslationProvider.listInstalledModels(server))
            }
            loopback({ it.reply(200, "not json") }) { server ->
                assertEquals(emptyList(), OllamaTranslationProvider.listInstalledModels(server))
            }
            droppingServer { port ->
                assertEquals(emptyList(), OllamaTranslationProvider.listInstalledModels("http://127.0.0.1:$port"))
            }
            loopback({ it.reply(200, """{"models":[{"name":"qwen"},{"name":"gemma"}]}""") }) { server ->
                assertEquals(listOf("qwen", "gemma"), OllamaTranslationProvider.listInstalledModels(server))
            }
            val lines = log.named("provider_models")
            assertEquals(4, lines.size, "$lines")
            assertTrue(lines[0].matches(Regex("event=provider_models engine=OLLAMA_LOCAL ok=false kind=SERVER status=500 ms=\\d+")), lines[0])
            assertTrue(lines[1].matches(Regex("event=provider_models engine=OLLAMA_LOCAL ok=false kind=PARSE status=200 ms=\\d+")), lines[1])
            assertTrue(lines[2].matches(Regex("event=provider_models engine=OLLAMA_LOCAL ok=false kind=NETWORK status=none ms=\\d+ type=\\w+")), lines[2])
            assertTrue(lines[3].matches(Regex("event=provider_models engine=OLLAMA_LOCAL ok=true count=2 ms=\\d+")), lines[3])
        }
    }

    @Test fun deepLWithoutAKeyReportsAuthWithoutARequest() = runBlocking {
        val reply = DeepLTranslationProvider { "  " }.translateReporting(listOf("Filter"), "en", "es")
        assertEquals(listOf(ProviderError(ProviderErrorKind.AUTH)), reply.errors)
    }

    @Test fun missingEntriesAreNeverCachedAndAnUnchangedNameCanBeCached() = runBlocking {
        for (engine in Engine.entries) {
            loopback({ it.reply(200, engine.body(listOf("Paris", null))) }) { server ->
                val provider = engine.provider(server)
                val keys = listOf("Paris", "Filter")
                assertEquals(mapOf("Paris" to "Paris"), provider.translateBatch(keys, "en", "es"), engine.name)
                val cache = TranslationCache()
                CachedTranslationPipeline(provider, cache).translateAll(keys, "en", "es")
                assertNull(cache.get("en", "es", "Filter"), engine.name)
                assertEquals("Paris", cache.get("en", "es", "Paris"), engine.name)
            }
        }
    }

    @Test fun fastWebFailoverResendsOnlyTheIdentifiableMissingKey() = runBlocking {
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        loopback({ exchange ->
            val path = exchange.requestURI.path
            requests.add(path to exchange.requestBody.reader().readText())
            exchange.reply(200, if (path == "/primary") """["Filtro",null,"Leer"]""" else """["Ordenar"]""")
        }) { server ->
            assertEquals(
                mapOf("Filter" to "Filtro", "Sort" to "Ordenar", "Read" to "Leer"),
                Engine.WEB.provider(server).translateBatch(originals, "en", "es"),
            )
            assertEquals(listOf("/primary" to "q=Filter&q=Sort&q=Read", "/backup" to "q=Sort"), requests)
        }
    }

    @Test fun fastWebUsesBackupOnServerFailureWithoutRetryAfter() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        loopback({ exchange ->
            val path = exchange.requestURI.path
            calls.add(path)
            if (path == "/primary") exchange.reply(502, "") else exchange.reply(200, """["Filtro"]""")
        }) { server ->
            assertEquals(mapOf("Filter" to "Filtro"), Engine.WEB.provider(server).translateBatch(listOf("Filter"), "en", "es"))
            assertEquals(listOf("/primary", "/backup"), calls)
        }
    }

    @Test fun httpFailuresReturnNoIdentityAndTheNextCallCanResolveTheSameKey() = runBlocking {
        for (engine in Engine.entries) {
            val calls = AtomicInteger()
            val failedAttempts = if (engine == Engine.WEB) 2 else 1
            loopback({ exchange ->
                if (calls.incrementAndGet() <= failedAttempts) exchange.reply(401, "")
                else exchange.reply(200, engine.body(listOf("Filtro")))
            }) { server ->
                val provider = engine.provider(server)
                assertEquals(emptyMap(), provider.translateBatch(listOf("Filter"), "en", "es"), engine.name)
                assertEquals(failedAttempts, calls.get(), engine.name)
                assertEquals(mapOf("Filter" to "Filtro"), provider.translateBatch(listOf("Filter"), "en", "es"), engine.name)
                assertEquals(failedAttempts + 1, calls.get(), engine.name)
            }
        }
    }

    @Test fun ollamaUsesExplicitIdsAcrossMissingExtraReorderedAndDuplicateEntries() = runBlocking {
        val replies = listOf(
            """[{"id":2,"text":"Leer"},{"id":0,"text":"Filtro"},{"id":8,"text":"Extra"}]""",
            """[{"id":0,"text":"Filtro"},{"id":2,"text":"Leer"},{"id":0,"text":"Ambiguous"}]""",
        )
        for ((index, reply) in replies.withIndex()) {
            val request = CompletableDeferred<String>()
            loopback({ exchange ->
                request.complete(exchange.requestBody.reader().readText())
                exchange.reply(200, Engine.OLLAMA.content(reply))
            }) { server ->
                val expected = if (index == 0) mapOf("Filter" to "Filtro", "Read" to "Leer") else mapOf("Read" to "Leer")
                assertEquals(expected, Engine.OLLAMA.provider(server).translateBatch(originals, "en", "es"))
                val messages = SimpleJson.parseObject(request.await())["messages"] as List<*>
                val sent = SimpleJson.parseArray((messages.last() as Map<*, *>)["content"] as String)
                assertEquals(originals.mapIndexed { id, text -> mapOf("id" to id.toDouble(), "text" to text) }, sent)
            }
        }
    }

    @Test fun ollamaCannotMistakeAnOriginalTextKeyForAnotherInputsId() = runBlocking {
        val reply = Engine.OLLAMA.content("""{"0":"unchanged number","Read":"Leer"}""")
        loopback({ it.reply(200, reply) }) { server ->
            val provider = Engine.OLLAMA.provider(server)
            assertEquals(mapOf("Read" to "Leer"), provider.translateBatch(listOf("Sort", "0", "Read"), "en", "es"))
        }
    }

    @Test fun deepLCancelsWhileAwaitingHttp() = checkCancellation(Engine.DEEPL)
    @Test fun ollamaCancelsWhileAwaitingHttp() = checkCancellation(Engine.OLLAMA)
    @Test fun fastWebCancelsWhileAwaitingHttp() = checkCancellation(Engine.WEB)

    private fun checkCancellation(engine: Engine) = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CountDownLatch(1)
        val calls = AtomicInteger()
        loopback({
            calls.incrementAndGet()
            started.complete(Unit)
            if (finish.await(5, TimeUnit.SECONDS)) it.reply(200, engine.body(listOf("Filtro")))
        }) { server ->
            val pending = async { engine.provider(server).translateBatch(listOf("Filter"), "en", "es") }
            try {
                withTimeout(5_000) { started.await() }
                withTimeout(1_500) { pending.cancelAndJoin() }
                assertFailsWith<CancellationException> { pending.await() }
                assertEquals(1, calls.get())
            } finally {
                finish.countDown()
            }
        }
    }

    @Test fun deepLHonorsRetryAfter() = checkRetryAfter(Engine.DEEPL)
    @Test fun ollamaHonorsRetryAfter() = checkRetryAfter(Engine.OLLAMA)
    @Test fun fastWebHonorsRetryAfter() = checkRetryAfter(Engine.WEB)

    private fun checkRetryAfter(engine: Engine) = runBlocking {
        for (status in listOf(429, 503)) {
            val calls = CopyOnWriteArrayList<Pair<String, Instant>>()
            val notBefore = CompletableDeferred<Instant>()
            loopback({ exchange ->
                val now = Instant.now()
                calls.add(exchange.requestURI.path to now)
                if (calls.size == 1) {
                    if (status == 429) {
                        exchange.responseHeaders.set("Retry-After", "1")
                        notBefore.complete(now.plusSeconds(1))
                    } else {
                        val deadline = Instant.ofEpochSecond(now.epochSecond + 2)
                        val header = DateTimeFormatter.RFC_1123_DATE_TIME.format(deadline.atOffset(ZoneOffset.UTC))
                        exchange.responseHeaders.set("Retry-After", header)
                        notBefore.complete(deadline)
                    }
                    exchange.reply(status, "")
                } else {
                    exchange.reply(200, engine.body(listOf("Filtro")))
                }
            }) { server ->
                assertEquals(mapOf("Filter" to "Filtro"), engine.provider(server).translateBatch(listOf("Filter"), "en", "es"))
                assertEquals(2, calls.size)
                assertEquals(calls[0].first, calls[1].first)
                assertTrue(calls[1].second >= notBefore.await().minusMillis(50), "HTTP $status retried too early")
            }
        }
    }

    @Test fun delayedRetryDoesNotHoldUpTheNextChunkAndIsBounded() = runBlocking {
        val calls = CopyOnWriteArrayList<String>()
        loopback({ exchange ->
            val body = exchange.requestBody.reader().readText()
            val sample = if ("Filter" in body) "Filter" else "Read"
            calls.add(sample)
            if (sample == "Filter") {
                exchange.responseHeaders.set("Retry-After", "999999")
                exchange.reply(503, "")
            } else {
                exchange.reply(200, Engine.OLLAMA.body(listOf("Leer")))
            }
        }) { server ->
            val out = withTimeout(5_000) {
                Engine.OLLAMA.provider(server, chunkSize = 1).translateBatch(listOf("Filter", "Read"), "en", "es")
            }
            assertEquals(mapOf("Read" to "Leer"), out)
            assertEquals(listOf("Filter", "Read", "Filter"), calls)
        }
    }

    private enum class Engine {
        DEEPL, OLLAMA, WEB;

        fun provider(server: String, chunkSize: Int = 14): TranslationProvider = when (this) {
            DEEPL -> DeepLTranslationProvider.withEndpoint({ "fake-key" }, "$server/deepl")
            OLLAMA -> OllamaTranslationProvider(server, { "fake-model" }, chunkSize)
            WEB -> FastWebTranslationProvider.withEndpoints("$server/primary", "$server/backup")
        }

        fun body(entries: List<String?>): String {
            val items = entries.joinToString(",", "[", "]") { text ->
                when {
                    text == null -> "null"
                    this == DEEPL -> """{"text":${SimpleJson.quote(text)}}"""
                    else -> SimpleJson.quote(text)
                }
            }
            return when (this) {
                DEEPL -> """{"translations":$items}"""
                OLLAMA -> content(items)
                WEB -> items
            }
        }

        fun content(value: String) = """{"message":{"content":${SimpleJson.quote(value)}}}"""
    }

    private fun TranslationProvider.reporting() = this as ReportingTranslationProvider

    private suspend fun loopback(handle: (HttpExchange) -> Unit, block: suspend (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange -> exchange.use(handle) }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }
}
