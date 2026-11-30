package com.curtaintranslator.desktop.translation

import com.curtaintranslator.shared.translation.LanguageFilter
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopTranslationProvidersTest {

    @Test
    fun englishSonAloneIsNotSkippedAndFollowsConfidentBlockEvidence() {
        val sample = "son"
        val detected = DesktopLanguageHeuristic.detect(sample)
        assertTrue(LanguageFilter.shouldTranslate(detected.languageCode, detected.confidence, "en", "es", sample))
        val spanish = DesktopLanguageHeuristic.detect("Ellos son los que están en nuestra pantalla.")
        assertFalse(LanguageFilter.shouldTranslate(detected.languageCode, detected.confidence, "en", "es", sample,
            spanish.languageCode, spanish.confidence))
        val english = DesktopLanguageHeuristic.detect("This was our son and this was their son.")
        assertTrue(LanguageFilter.shouldTranslate(detected.languageCode, detected.confidence, "en", "es", sample,
            english.languageCode, english.confidence))
    }

    @Test
    fun repeatedAmbiguousWordsDoNotManufactureBlockEvidence() {
        val detected = DesktopLanguageHeuristic.detect("son de son")
        assertTrue(LanguageFilter.shouldTranslate(detected.languageCode, detected.confidence, "en", "es", "son de son"))
    }

    @Test
    fun readingPairsKeepSourceSentencesIncludingFrenchAccents() {
        val samples = mapOf("fr" to "Cet été, elle était déjà dans le train.", "es" to "¿Dónde está nuestro libro?",
            "en" to "They were looking for the book.")
        for ((src, sentence) in samples) for (dst in samples.keys - src) {
            val detected = DesktopLanguageHeuristic.detect(sentence)
            assertTrue(LanguageFilter.shouldTranslate(detected.languageCode, detected.confidence, src, dst, sentence), "$src->$dst")
            assertFalse(LanguageFilter.shouldTranslate(detected.languageCode, detected.confidence, dst, src, sentence), "$dst->$src (already translated)")
        }
    }

    @Test
    fun missingAnswersRemainRetryableButUnchangedNamesAreValid() {
        val originals = listOf("Paris", "Bonjour")
        assertEquals(mapOf("Paris" to "Paris"), DeepLTranslationProvider.parseResponse(
            """{"translations":[{"text":"Paris"},null]}""", originals))
        assertEquals(mapOf("Paris" to "Paris"), OllamaTranslationProvider.parseBatchReply("""["Paris",""]""", originals))
        assertTrue(OllamaTranslationProvider.parseBatchReply("not JSON", originals).isEmpty())
    }

    @Test
    fun fastWebParserJoinsMultiSentenceSegmentsCleanly() {
        val raw = """[[["Encuentra notas relacionadas. ","Find related notes. ",null,null,10],["Tu enlace de IA.","Your AI link.",null,null,10]],null,"en"]"""
        val translated = FastWebTranslationProvider.parseSingleTranslateResponse(raw)
        assertEquals("Encuentra notas relacionadas. Tu enlace de IA.", translated)
    }

    @Test
    fun fastWebBatchParserHandlesFlatAndNestedJsonArrays() {
        val originals = listOf("Smart Connections", "Extended Graph")
        val flat = """["Conexiones inteligentes","Gráfico extendido"]"""
        val parsedFlat = FastWebTranslationProvider.parseBatchTranslateResponse(flat, originals)
        assertEquals("Conexiones inteligentes", parsedFlat["Smart Connections"])
        assertEquals("Gráfico extendido", parsedFlat["Extended Graph"])

        val nested = """[["Conexiones inteligentes","en"],["Gráfico extendido","en"]]"""
        val parsedNested = FastWebTranslationProvider.parseBatchTranslateResponse(nested, originals)
        assertEquals("Conexiones inteligentes", parsedNested["Smart Connections"])
        assertEquals("Gráfico extendido", parsedNested["Extended Graph"])
    }

    @Test
    fun ollamaParserExtractsJsonArrayAndStripsThinkingTagsAndCodeFences() {
        val rawAssistantContent = """
            <think>
            Let me translate these two strings accurately into Spanish.
            </think>
            ```json
            ["Encuentra notas relacionadas", "Vista de gráficos interactiva"]
            ```
        """.trimIndent()

        val originals = listOf("Find related notes", "Interactive graph view")
        val mapped = OllamaTranslationProvider.parseBatchReply(rawAssistantContent, originals)
        assertEquals("Encuentra notas relacionadas", mapped["Find related notes"])
        assertEquals("Vista de gráficos interactiva", mapped["Interactive graph view"])
    }

    @Test
    fun ollamaParserAlsoHandlesIndexedJsonObjectFallback() {
        val raw = """{"0":"Conexiones inteligentes","1":"Generar MOCs dinámicos"}"""
        val originals = listOf("Smart Connections", "Generate dynamic MOCs")
        val mapped = OllamaTranslationProvider.parseBatchReply(raw, originals)
        assertEquals("Conexiones inteligentes", mapped["Smart Connections"])
        assertEquals("Generar MOCs dinámicos", mapped["Generate dynamic MOCs"])
    }

    @Test
    fun deepLSelectsFreeEndpointForFxKeysAndParsesTranslations() {
        assertEquals(
            "https://api-free.deepl.com/v2/translate",
            DeepLTranslationProvider.endpointForKey("abc12345-6789:fx"),
        )
        assertEquals(
            "https://api.deepl.com/v2/translate",
            DeepLTranslationProvider.endpointForKey("pro-live-key-9999"),
        )

        val response = """{"translations":[{"detected_source_language":"EN","text":"Gráfico de contribución"},{"detected_source_language":"EN","text":"Vista de gráficos"}]}"""
        val mapped = DeepLTranslationProvider.parseResponse(
            response,
            listOf("Contribution Graph", "Charts View"),
        )
        assertEquals("Gráfico de contribución", mapped["Contribution Graph"])
        assertEquals("Vista de gráficos", mapped["Charts View"])
    }

    @Test
    fun unconfiguredProvidersReturnEmptyMapWithoutPoisoningCache() = kotlinx.coroutines.test.runTest {
        val deepL = DeepLTranslationProvider(apiKeyProvider = { "" })
        val ollama = OllamaTranslationProvider(modelNameProvider = { "" })

        assertTrue(deepL.translateBatch(listOf("Smart Connections"), "en", "es").isEmpty())
        assertTrue(ollama.translateBatch(listOf("Smart Connections"), "en", "es").isEmpty())
    }

    @Test
    fun languageHeuristicProtectsSpanishUiDuringEnToEsWhileAllowingEnglish() {
        val spanishUi = DesktopLanguageHeuristic.detect("Activar cortina traductora en tu pantalla")
        assertEquals("es", spanishUi.languageCode)
        assertFalse(
            LanguageFilter.shouldTranslate(
                detectedLang = spanishUi.languageCode,
                confidence = spanishUi.confidence,
                sourceLang = "en",
                targetLang = "es",
                sampleText = "Activar cortina traductora en tu pantalla",
            ),
        )

        val englishText = DesktopLanguageHeuristic.detect("Find related notes and excerpts while writing in your vault")
        assertEquals("en", englishText.languageCode)
        assertTrue(
            LanguageFilter.shouldTranslate(
                detectedLang = englishText.languageCode,
                confidence = englishText.confidence,
                sourceLang = "en",
                targetLang = "es",
                sampleText = "Find related notes and excerpts while writing in your vault",
            ),
        )
    }
}
