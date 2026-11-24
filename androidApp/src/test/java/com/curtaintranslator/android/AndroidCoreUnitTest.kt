package com.curtaintranslator.android

import com.curtaintranslator.android.ml.MlKitTranslationProvider
import com.curtaintranslator.android.service.CurtainServiceState
import com.curtaintranslator.shared.model.CurtainDirection
import com.google.mlkit.nl.translate.TranslateLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidCoreUnitTest {

    @Test
    fun mlKitLanguageMappingResolvesCommonLanguages() {
        assertEquals(TranslateLanguage.ENGLISH, MlKitTranslationProvider.toMlKitLanguage("en"))
        assertEquals(TranslateLanguage.SPANISH, MlKitTranslationProvider.toMlKitLanguage("es"))
        assertEquals(TranslateLanguage.JAPANESE, MlKitTranslationProvider.toMlKitLanguage("ja"))
        assertEquals(TranslateLanguage.FRENCH, MlKitTranslationProvider.toMlKitLanguage("FR"))
    }

    @Test
    fun curtainServiceStateTracksRunningAndDirectionUpdates() {
        CurtainServiceState.setDirection(CurtainDirection.BELOW_TRANSLATED)
        assertEquals(CurtainDirection.BELOW_TRANSLATED, CurtainServiceState.state.value.config.direction)

        CurtainServiceState.setRunning(true, "Active")
        assertTrue(CurtainServiceState.state.value.isRunning)

        CurtainServiceState.setScanResult(12, "Done")
        assertEquals(12, CurtainServiceState.state.value.translatedBlockCount)

        CurtainServiceState.setRunning(false, "Stopped")
        assertFalse(CurtainServiceState.state.value.isRunning)
        assertEquals(0, CurtainServiceState.state.value.translatedBlockCount)
        CurtainServiceState.setDirection(CurtainDirection.ABOVE_TRANSLATED)
    }
}
