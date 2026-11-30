package com.curtaintranslator.shared.translation

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LanguageFilterTest {

    @Test
    fun isolatedWordsRequireConfidentTargetBlockEvidenceInAllReadingDirections() {
        val directions = listOf(
            Triple("en", "es", "son"), Triple("en", "fr", "pie"),
            Triple("es", "en", "a"), Triple("es", "fr", "de"),
            Triple("fr", "en", "me"), Triple("fr", "es", "de"),
        )
        for ((src, dst, word) in directions) {
            val message = "$src->$dst: $word"
            assertTrue(LanguageFilter.shouldTranslate(dst, 0.99f, src, dst, word), message)
            assertTrue(LanguageFilter.shouldTranslate(dst, 0.99f, src, dst, word, dst, 0.70f), message)
            assertTrue(LanguageFilter.shouldTranslate(dst, 0.99f, src, dst, word, src, 0.96f), message)
            assertFalse(LanguageFilter.shouldTranslate(null, 0f, src, dst, word, "$dst-XX", 0.96f), message)
        }
    }

    @Test
    fun singleLetterWordsInDialogueAreEligibleButNumbersAndSymbolsAreNot() {
        for ((s, lang) in listOf("I" to "en", "y" to "es", "à" to "fr"))
            assertTrue(LanguageFilter.hasTranslatableText(s, lang))
        for (s in listOf("7", "@", "12:45", ""))
            assertFalse(LanguageFilter.hasTranslatableText(s, "en"))
    }

    @Test
    fun skipsBlocksClearlyInTargetLanguage() {
        assertFalse(
            LanguageFilter.shouldTranslate(
                detectedLang = "es",
                confidence = 0.96f,
                sourceLang = "en",
                targetLang = "es",
                sampleText = "Permisos del sistema",
            ),
        )
        assertFalse(
            LanguageFilter.shouldTranslate(
                detectedLang = "en",
                confidence = 0.94f,
                sourceLang = "es",
                targetLang = "en",
                sampleText = "Find related notes and excerpts while writing.",
            ),
        )
        assertFalse(
            LanguageFilter.shouldTranslate(
                detectedLang = "es-ES",
                confidence = 0.82f,
                sourceLang = "en",
                targetLang = "es",
                sampleText = "Dirección de la cortina",
            ),
        )
    }

    @Test
    fun doesNotFalselySkipShortSpanishCognatesWhenTranslatingToEnglish() {
        // Short Spanish headings with English cognates ("original 100%") often get low-confidence "en"
        assertTrue(
            LanguageFilter.shouldTranslate(
                detectedLang = "en",
                confidence = 0.58f,
                sourceLang = "es",
                targetLang = "en",
                sampleText = "Ocultar original 100% opaco",
            ),
        )
        // Accented Spanish words must ALWAYS translate when source is Spanish
        assertTrue(
            LanguageFilter.shouldTranslate(
                detectedLang = "en",
                confidence = 0.85f,
                sourceLang = "es",
                targetLang = "en",
                sampleText = "Dirección de la cortina",
            ),
        )
    }

    @Test
    fun translatesSourceLanguageAndUndeterminedShortTitles() {
        assertTrue(LanguageFilter.shouldTranslate("en", 0.99f, sourceLang = "en", targetLang = "es", sampleText = "Smart Connections"))
        assertTrue(LanguageFilter.shouldTranslate("und", 0.0f, sourceLang = "en", targetLang = "es", sampleText = "Smart Connections"))
        assertTrue(LanguageFilter.shouldTranslate(null, 0.0f, sourceLang = "en", targetLang = "es", sampleText = "Extended Graph"))
    }

    @Test
    fun skipsVeryHighConfidenceUnrelatedLanguage() {
        assertFalse(LanguageFilter.shouldTranslate("fr", 0.94f, sourceLang = "en", targetLang = "es", sampleText = "Bonjour tout le monde"))
        assertTrue(LanguageFilter.shouldTranslate("fr", 0.60f, sourceLang = "en", targetLang = "es", sampleText = "Simple title"))
    }
}
