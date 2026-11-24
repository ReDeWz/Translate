package com.curtaintranslator.shared.translation

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LanguageFilterTest {

    @Test
    fun skipsBlocksAlreadyInTargetLanguage() {
        assertFalse(LanguageFilter.shouldTranslate("es", 0.96f, sourceLang = "en", targetLang = "es"))
        assertFalse(LanguageFilter.shouldTranslate("en", 0.92f, sourceLang = "es", targetLang = "en"))
        assertFalse(LanguageFilter.shouldTranslate("es-ES", 0.55f, sourceLang = "en", targetLang = "es"))
    }

    @Test
    fun translatesSourceLanguageAndUndeterminedShortTitles() {
        assertTrue(LanguageFilter.shouldTranslate("en", 0.99f, sourceLang = "en", targetLang = "es"))
        assertTrue(LanguageFilter.shouldTranslate("und", 0.0f, sourceLang = "en", targetLang = "es"))
        assertTrue(LanguageFilter.shouldTranslate(null, 0.0f, sourceLang = "en", targetLang = "es"))
    }

    @Test
    fun skipsHighConfidenceUnrelatedLanguage() {
        assertFalse(LanguageFilter.shouldTranslate("fr", 0.91f, sourceLang = "en", targetLang = "es"))
        assertTrue(LanguageFilter.shouldTranslate("fr", 0.50f, sourceLang = "en", targetLang = "es"))
    }
}
