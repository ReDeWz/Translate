package com.curtaintranslator.shared.translation

import com.curtaintranslator.shared.color.ContrastMath
import com.curtaintranslator.shared.diff.FrameDiffDetector
import com.curtaintranslator.shared.model.BoundingBox
import com.curtaintranslator.shared.model.TranslatedBlock
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TranslationPipelineAndDiffTest {

    private class CountingProvider(
        private val dictionary: Map<String, String>,
    ) : TranslationProvider {
        val calls = mutableListOf<List<String>>()

        override suspend fun translateBatch(
            texts: List<String>,
            sourceLang: String,
            targetLang: String,
        ): Map<String, String> {
            calls.add(texts)
            return texts.associateWith { dictionary[it] ?: "[$targetLang]$it" }
        }
    }

    @Test
    fun lruCacheEvictsOldestUnusedEntry() {
        val cache = TranslationCache(maxEntries = 2)
        cache.put("en", "es", "one", "uno")
        cache.put("en", "es", "two", "dos")
        // Touch "one" so "two" becomes the least recently used entry
        assertEquals("uno", cache.get("en", "es", "one"))
        cache.put("en", "es", "three", "tres")

        assertEquals(2, cache.size())
        assertEquals("uno", cache.get("en", "es", "one"))
        assertEquals(null, cache.get("en", "es", "two"))
        assertEquals("tres", cache.get("en", "es", "three"))
    }

    @Test
    fun pipelineDeduplicatesSkipsNumbersAndServesCacheHits() = runTest {
        val provider = CountingProvider(
            mapOf(
                "Smart Connections" to "Conexiones Inteligentes",
                "Add a 3D graph view." to "Añade una vista de grafo 3D.",
            ),
        )
        val pipeline = CachedTranslationPipeline(provider, TranslationCache(maxEntries = 100))

        val first = pipeline.translateAll(
            texts = listOf("  Smart   Connections ", "Smart Connections", "295", "12:45", "Add a 3D graph view."),
            sourceLang = "en",
            targetLang = "es",
        )

        assertEquals(1, provider.calls.size)
        assertEquals(listOf("Smart Connections", "Add a 3D graph view."), provider.calls[0])
        assertEquals("Conexiones Inteligentes", first["  Smart   Connections "])
        assertEquals("295", first["295"])
        assertEquals("Añade una vista de grafo 3D.", first["Add a 3D graph view."])

        // Second identical batch must hit cache with ZERO provider calls
        val second = pipeline.translateAll(
            texts = listOf("Smart Connections", "Add a 3D graph view."),
            sourceLang = "en",
            targetLang = "es",
        )
        assertEquals(1, provider.calls.size)
        assertEquals("Conexiones Inteligentes", second["Smart Connections"])
    }

    @Test
    fun frameDiffIgnoresSmallOcrJitterAndDetectsRealScroll() {
        val previous = listOf(
            TranslatedBlock(
                id = "1",
                bounds = BoundingBox(100f, 200f, 500f, 260f),
                originalText = "Smart Connections",
                translatedText = "Conexiones Inteligentes",
                backgroundColorArgb = 0xFF1E1E1E.toInt(),
                textColorArgb = 0xFFF4F6FA.toInt(),
            ),
        )

        // Small 6px OCR jitter on the exact same text should NOT trigger re-render
        val jittered = listOf(BoundingBox(104f, 206f, 502f, 264f) to "Smart Connections")
        assertFalse(FrameDiffDetector.hasSignificantChange(previous, jittered, positionTolerancePx = 18f))

        // Real vertical scroll by 140px MUST trigger update
        val scrolled = listOf(BoundingBox(100f, 60f, 500f, 120f) to "Smart Connections")
        assertTrue(FrameDiffDetector.hasSignificantChange(previous, scrolled, positionTolerancePx = 18f))

        // New text content MUST trigger update
        val changedText = listOf(BoundingBox(100f, 200f, 500f, 260f) to "Waypoint")
        assertTrue(FrameDiffDetector.hasSignificantChange(previous, changedText, positionTolerancePx = 18f))
    }

    @Test
    fun contrastMathPicksLightTextOnObsidianDarkAndDarkTextOnLightPage() {
        val darkObsidianCard = 0xFF1E1E1E.toInt()
        val whitePaper = 0xFFFAFAFA.toInt()

        assertEquals(ContrastMath.LIGHT_TEXT_ARGB, ContrastMath.chooseContrastTextColor(darkObsidianCard))
        assertEquals(ContrastMath.DARK_TEXT_ARGB, ContrastMath.chooseContrastTextColor(whitePaper))
    }

    @Test
    fun transientOrUnconfiguredProviderFailuresDoNotPoisonCache() = runTest {
        var failNext = true
        val flakyProvider = object : TranslationProvider {
            override suspend fun translateBatch(
                texts: List<String>,
                sourceLang: String,
                targetLang: String,
            ): Map<String, String> = if (failNext) {
                emptyMap()
            } else {
                texts.associateWith { "Traducido: $it" }
            }
        }

        val cache = TranslationCache(maxEntries = 50)
        val pipeline = CachedTranslationPipeline(flakyProvider, cache)

        val first = pipeline.translateAll(listOf("Smart Connections"), "en", "es")
        assertEquals("Smart Connections", first["Smart Connections"])
        assertEquals(0, cache.size(), "Failed translation must not poison LRU cache")

        failNext = false
        val second = pipeline.translateAll(listOf("Smart Connections"), "en", "es")
        assertEquals("Traducido: Smart Connections", second["Smart Connections"])
        assertEquals(1, cache.size())
    }
}
