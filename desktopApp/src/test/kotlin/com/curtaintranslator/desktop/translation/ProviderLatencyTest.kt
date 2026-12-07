package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.util.SimpleJson
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Real loopback HTTP: hedged backup requests, Fast Web timeouts and connection warm-up. */
class ProviderLatencyTest {
    private val hold = CountDownLatch(1)

    @Test fun slowPrimaryIsHedgedToTheBackupAndTheFirstAnswerWins() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        LogCapture().use { log ->
            loopback({ exchange ->
                requests += exchange.requestURI.path
                if (exchange.requestURI.path == "/primary") hold.await(10, TimeUnit.SECONDS)
                else exchange.reply(200, """["Filtro"]""")
            }) { server ->
                val started = System.nanoTime()
                val reply = FastWebTranslationProvider.withEndpoints("$server/primary", "$server/backup")
                    .translateReporting(listOf("Filter"), "en", "es")
                val ms = (System.nanoTime() - started) / 1_000_000
                assertEquals(mapOf("Filter" to "Filtro"), reply.values)
                assertEquals(emptyList(), reply.errors)
                assertEquals(listOf("/primary", "/backup"), requests)
                assertTrue(ms in 700..2_000, "answered after $ms ms")
                val hedge = log.named("provider_hedge").single()
                assertTrue(hedge.matches(Regex("event=provider_hedge engine=FAST_WEB winner=backup ms=\\d+")), hedge)
            }
        }
    }

    @Test fun primaryThatAnswersAfterTheHedgeStillWinsAndTheBackupIsCancelled() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        LogCapture().use { log ->
            loopback({ exchange ->
                requests += exchange.requestURI.path
                if (exchange.requestURI.path == "/backup") hold.await(10, TimeUnit.SECONDS)
                else { Thread.sleep(1_100); exchange.reply(200, """["Filtro"]""") }
            }) { server ->
                val started = System.nanoTime()
                val reply = FastWebTranslationProvider.withEndpoints("$server/primary", "$server/backup")
                    .translateReporting(listOf("Filter"), "en", "es")
                val ms = (System.nanoTime() - started) / 1_000_000
                assertEquals(mapOf("Filter" to "Filtro"), reply.values)
                assertEquals(listOf("/primary", "/backup"), requests)
                assertTrue(ms < 2_500, "waited for the cancelled backup: $ms ms")
                assertTrue(log.named("provider_hedge").single().contains(" winner=primary "))
            }
        }
    }

    @Test fun fastPrimaryIsNeverHedged() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        LogCapture().use { log ->
            loopback({ exchange -> requests += exchange.requestURI.path; exchange.reply(200, """["Filtro"]""") }) { server ->
                val reply = FastWebTranslationProvider.withEndpoints("$server/primary", "$server/backup")
                    .translateReporting(listOf("Filter"), "en", "es")
                assertEquals(mapOf("Filter" to "Filtro"), reply.values)
                assertEquals(listOf("/primary"), requests)
                assertTrue(log.named("provider_hedge").isEmpty())
            }
        }
    }

    @Test fun fastWebGivesUpOnSilentEndpointsWithinItsShortRequestTimeout() = runBlocking {
        loopback({ hold.await(10, TimeUnit.SECONDS) }) { server ->
            val started = System.nanoTime()
            val reply = FastWebTranslationProvider.withEndpoints("$server/primary", "$server/backup")
                .translateReporting(listOf("Filter"), "en", "es")
            val ms = (System.nanoTime() - started) / 1_000_000
            assertEquals(emptyMap(), reply.values)
            assertEquals(List(2) { ProviderError(ProviderErrorKind.NETWORK) }, reply.errors)
            // Backup at ~0.8 s plus its 2.5 s timeout; the old 10 s timeout would take over 10 s.
            assertTrue(ms in 3_000..5_000, "gave up after $ms ms")
        }
    }

    @Test fun fastWebWarmUpOpensEachEndpointHostWithoutUserText() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        LogCapture().use { log ->
            loopback({ exchange ->
                requests += "${exchange.requestMethod} ${exchange.requestURI} ${exchange.requestBody.readAllBytes().size}"
                exchange.reply(404, "")
            }) { server ->
                FastWebTranslationProvider.withEndpoints("$server/primary?sl=en", "$server/backup?sl=en").warmUp()
                assertEquals(listOf("HEAD / 0"), requests)
                val line = log.named("provider_warmup").single()
                assertTrue(line.matches(Regex("event=provider_warmup engine=FAST_WEB endpoint=primary ms=\\d+ ok=true")), line)
            }
        }
    }

    @Test fun warmUpFailureIsLoggedAndNeverThrown() = runBlocking {
        LogCapture().use { log ->
            droppingServer { port ->
                FastWebTranslationProvider.withEndpoints("http://127.0.0.1:$port/a", "http://127.0.0.1:$port/b").warmUp()
            }
            val line = log.named("provider_warmup").single()
            assertTrue(line.matches(Regex("event=provider_warmup engine=FAST_WEB endpoint=primary ms=\\d+ ok=false type=\\w+")), line)
        }
    }

    @Test fun deepLAndOllamaWarmUpsSendNoUserTextAndNoKey() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        val bodies = CopyOnWriteArrayList<String>()
        loopback({ exchange ->
            requests += "${exchange.requestMethod} ${exchange.requestURI.path} auth=${exchange.requestHeaders.containsKey("Authorization")}"
            bodies += exchange.requestBody.reader().readText()
            exchange.reply(200, "{}")
        }) { server ->
            DeepLTranslationProvider.withEndpoint({ "secret-key" }, "$server/v2/translate").warmUp()
            DeepLTranslationProvider.withEndpoint({ "" }, "$server/v2/translate").warmUp()
            OllamaTranslationProvider(server, { "qwen" }).warmUp()
            OllamaTranslationProvider(server, { "" }).warmUp()
        }
        assertEquals(listOf("HEAD / auth=false", "POST /api/generate auth=false"), requests)
        val load = SimpleJson.parseObject(bodies.last())
        assertEquals("qwen", load["model"])
        assertTrue("prompt" !in load && "messages" !in load, "$load")
    }

    private suspend fun loopback(handle: (HttpExchange) -> Unit, block: suspend (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/") { exchange -> exchange.use(handle) }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            hold.countDown()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
        if (bytes.isNotEmpty()) responseBody.write(bytes)
    }
}
