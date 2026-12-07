package com.curtaintranslator.desktop.translation

import com.curtaintranslator.desktop.service.TranslationQueue
import com.curtaintranslator.desktop.service.TranslationRoute
import com.curtaintranslator.desktop.service.provider
import com.curtaintranslator.desktop.translation.TranslationEngineType.*
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class PersistentTranslationCacheTest {
    private val route = TranslationRoute("es", "en", FAST_WEB)
    private lateinit var directory: Path

    @BeforeTest fun createDirectory() { directory = Files.createTempDirectory("curtain-cache-test") }

    @AfterTest fun deleteDirectory() {
        Files.walk(directory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    }

    @Test fun roundTripThroughASecondQueueWithNormalizedAliases() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = PersistentTranslationCache(directory, dispatcher)
        val writer = TranslationQueue(backgroundScope, coalescingWindowMs = 0, diskCache = first)
        writer.resolve(route, provider { keys -> keys.associateWith { "good\nmorning ☀" } },
            listOf(" buenos   días ")) {}
        first.flushAndClose()

        val second = PersistentTranslationCache(directory, dispatcher)
        assertNull(second.get(route, "buenos días"))
        runCurrent()
        val reader = TranslationQueue(backgroundScope, coalescingWindowMs = 0, diskCache = second)
        reader.resolve(route, provider { fail("disk hit should not reach provider") }, listOf("buenos  días")) {
            assertEquals(mapOf("buenos  días" to "good\nmorning ☀"), it)
        }
        second.flushAndClose()
    }

    @Test fun corruptOrTruncatedSnapshotIsDiscardedAndRewritten() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val original = PersistentTranslationCache(directory, dispatcher)
        original.put(route, "hola", "hello")
        original.flushAndClose()
        val file = directory.resolve("translations.bin")
        val bytes = Files.readAllBytes(file)
        for ((broken, reason) in listOf(bytes.copyOf().apply {
            this[lastIndex - 4] = (this[lastIndex - 4].toInt() xor 1).toByte()
        } to "checksum", bytes.copyOf(bytes.size - 1) to "row")) {
            Files.write(file, broken)
            LogCapture().use { log ->
                val repaired = PersistentTranslationCache(directory, dispatcher)
                assertNull(repaired.get(route, "hola"))
                runCurrent()
                assertNull(repaired.get(route, "hola"))
                repaired.flushAndClose()
                assertEquals(listOf("event=translation_disk_cache_reset reason=$reason"), log.named("translation_disk_cache_reset"))
                assertTrue(log.named("translation_disk_cache_load").single().endsWith(" ok=false"))
            }
            val replacement = Files.readAllBytes(file)
            assertFalse(broken.contentEquals(replacement))
            assertTrue(replacement.size < bytes.size)
        }
    }

    @Test fun providerFailuresMissingRepliesAndIdentityFallbacksAreNotPersisted() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val disk = PersistentTranslationCache(directory, dispatcher)
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime },
            coalescingWindowMs = 0, diskCache = disk)
        val p = provider { keys ->
            if ("error" in keys) throw IOException("fake failure")
            keys.mapNotNull { when (it) {
                "hola" -> it to "hello"
                "nombre" -> it to " nombre "
                else -> null
            } }.toMap()
        }
        val pending = backgroundScope.launch {
            queue.resolve(route, p, listOf("hola", "nombre", "missing", "123")) {}
        }
        runCurrent()
        pending.cancel()
        val failure = backgroundScope.launch { queue.resolve(route, p, listOf("error")) {} }
        runCurrent()
        failure.cancel()
        disk.flushAndClose()

        val reread = PersistentTranslationCache(directory, dispatcher)
        reread.get(route, "hola")
        runCurrent()
        assertEquals("hello", reread.get(route, "hola"))
        for (key in listOf("nombre", "missing", "123", "error")) assertNull(reread.get(route, key))
        reread.flushAndClose()
    }

    @Test fun diskKeysSeparateEnginesModelsAndLanguagePairs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = PersistentTranslationCache(directory, dispatcher)
        val routes = listOf(route, route.copy(engine = OLLAMA_LOCAL), route.copy(engine = OLLAMA_LOCAL, model = "a"),
            route.copy(engine = OLLAMA_LOCAL, model = "b"), route.copy(source = "fr"), route.copy(target = "fr"))
        routes.forEachIndexed { index, r -> first.put(r, "hola", "value $index") }
        first.flushAndClose()
        val second = PersistentTranslationCache(directory, dispatcher)
        second.get(route, "hola")
        runCurrent()
        routes.forEachIndexed { index, r -> assertEquals("value $index", second.get(r, "hola")) }
        second.flushAndClose()
    }

    @Test fun scanWaitsAtMostThreeHundredMsForASlowLoadAndItsWriteWins() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = PersistentTranslationCache(directory, dispatcher)
        first.put(route, "hola", "stale")
        first.put(route, "adios", "goodbye")
        first.flushAndClose()

        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val slow = PersistentTranslationCache(directory, dispatcher, beforeLoad = {
            entered.complete(Unit)
            release.await()
        })
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, coalescingWindowMs = 0,
            diskCache = slow)
        val reads = mutableListOf<Map<String, String>>()
        val sent = mutableListOf<Long>()
        val scan = launch {
            queue.resolve(route, provider { keys -> sent += testScheduler.currentTime; keys.associateWith { "fresh" } },
                listOf("hola")) { reads += it }
        }
        runCurrent()
        assertTrue(entered.isCompleted)
        advanceTimeBy(299); runCurrent()
        assertTrue(sent.isEmpty(), "sent while the disk was still loading")
        advanceTimeBy(1); runCurrent()
        assertEquals(listOf(300L), sent)
        assertTrue(scan.isCompleted)
        assertEquals(listOf(mapOf("hola" to "fresh")), reads)
        release.complete(Unit)
        runCurrent()
        assertEquals("goodbye", slow.get(route, "adios"))
        slow.flushAndClose()
        val reopened = PersistentTranslationCache(directory, dispatcher)
        reopened.get(route, "hola")
        runCurrent()
        assertEquals("fresh", reopened.get(route, "hola"))
        reopened.flushAndClose()
    }

    @Test fun preloadReadsTheSnapshotBeforeTheFirstLookupAndLogsTheLoad() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = PersistentTranslationCache(directory, dispatcher)
        first.put(route, "hola", "hello")
        first.put(route, "adios", "goodbye")
        first.flushAndClose()
        val bytes = Files.size(directory.resolve("translations.bin"))

        LogCapture().use { log ->
            val cache = PersistentTranslationCache(directory, dispatcher)
            assertFalse(cache.isLoading)
            cache.preload()
            assertTrue(cache.isLoading)
            runCurrent()
            assertFalse(cache.isLoading)
            assertEquals("hello", cache.get(route, "hola"))
            val line = log.named("translation_disk_cache_load").single()
            assertTrue(line.matches(Regex("event=translation_disk_cache_load entries=2 bytes=$bytes ms=\\d+ ok=true")), line)
            cache.flushAndClose()
        }
    }

    @Test fun queueWaitsForTheLoadInsteadOfSendingDiskHitsToTheNetwork() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = PersistentTranslationCache(directory, dispatcher)
        first.put(route, "hola", "hello")
        first.flushAndClose()

        val disk = PersistentTranslationCache(directory, dispatcher, beforeLoad = { kotlinx.coroutines.delay(120) })
        disk.preload()
        val queue = TranslationQueue(backgroundScope, nowMs = { testScheduler.currentTime }, diskCache = disk)
        val calls = mutableListOf<Pair<Long, List<String>>>()
        val values = linkedMapOf<String, String>()
        launch {
            queue.resolve(route, provider { keys -> calls += testScheduler.currentTime to keys; keys.associateWith { "new" } },
                listOf("hola", "nuevo")) { values += it }
        }
        advanceTimeBy(119); runCurrent()
        assertTrue(calls.isEmpty(), "$calls")
        advanceTimeBy(1); runCurrent()
        // Only the key the disk could not answer reaches the provider, as soon as the load is done.
        assertEquals(listOf(120L to listOf("nuevo")), calls)
        assertEquals(mapOf("hola" to "hello", "nuevo" to "new"), values)
        disk.flushAndClose()
    }

    @Test fun writeFailuresAreLoggedAndKeepTheCacheDirty() = runTest {
        val blocked = directory.resolve("not-a-directory")
        Files.writeString(blocked, "file")
        LogCapture().use { log ->
            val cache = PersistentTranslationCache(blocked, StandardTestDispatcher(testScheduler))
            cache.put(route, "hola", "hello")
            advanceTimeBy(1_000); runCurrent()
            val line = log.named("translation_disk_cache_write_failed").first()
            assertTrue(line.matches(Regex("event=translation_disk_cache_write_failed type=\\w+")), line)
            assertEquals("hello", cache.get(route, "hola"))
            cache.flushAndClose()
            assertTrue(log.named("translation_disk_cache_write_failed").size >= 2, "a dirty cache retries at shutdown")
        }
    }

    @Test fun loadingCompactsToBothBoundsInLeastRecentlyUsedOrder() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val first = PersistentTranslationCache(directory, dispatcher)
        for (i in 1..5) first.put(route, "row $i", "translated $i")
        assertEquals("translated 1", first.get(route, "row 1"))
        first.flushAndClose()
        val compact = PersistentTranslationCache(directory, dispatcher, maxEntries = 3, maxBytes = 200)
        compact.get(route, "row 1")
        runCurrent()
        assertNull(compact.get(route, "row 4"))
        assertEquals("translated 5", compact.get(route, "row 5"))
        assertEquals("translated 1", compact.get(route, "row 1"))
        compact.flushAndClose()
        assertTrue(Files.size(directory.resolve("translations.bin")) <= 200)

        val single = PersistentTranslationCache(directory, dispatcher, maxEntries = 1)
        single.get(route, "row 1")
        runCurrent()
        assertNull(single.get(route, "row 5"))
        assertEquals("translated 1", single.get(route, "row 1"))
        single.flushAndClose()
    }

    @Test fun multiplePutsFlushInOneBackgroundWindow() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache = PersistentTranslationCache(directory, dispatcher)
        val file = directory.resolve("translations.bin")
        cache.put(route, "uno", "one")
        runCurrent()
        advanceTimeBy(500)
        cache.put(route, "dos", "two")
        assertFalse(Files.exists(file))
        advanceTimeBy(500); runCurrent()
        assertTrue(Files.exists(file))

        val reader = PersistentTranslationCache(directory, dispatcher)
        reader.get(route, "uno")
        runCurrent()
        assertEquals("one", reader.get(route, "uno"))
        assertEquals("two", reader.get(route, "dos"))
        reader.flushAndClose()
        cache.flushAndClose()
    }
}
