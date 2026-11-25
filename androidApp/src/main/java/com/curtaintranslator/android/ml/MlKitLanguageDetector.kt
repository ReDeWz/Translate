package com.curtaintranslator.android.ml

import com.curtaintranslator.shared.translation.LanguageFilter
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.languageid.LanguageIdentifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

class MlKitLanguageDetector {
    private val identifier: LanguageIdentifier = LanguageIdentification.getClient(
        LanguageIdentificationOptions.Builder()
            .setConfidenceThreshold(0.45f)
            .build(),
    )

    suspend fun shouldTranslate(
        text: String,
        sourceLang: String,
        targetLang: String,
    ): Boolean = withContext(Dispatchers.Default) {
        val top = runCatching { identifier.identifyPossibleLanguages(text).await().firstOrNull() }
            .getOrNull()
        LanguageFilter.shouldTranslate(
            detectedLang = top?.languageTag,
            confidence = top?.confidence ?: 0f,
            sourceLang = sourceLang,
            targetLang = targetLang,
            sampleText = text,
        )
    }

    fun close() {
        identifier.close()
    }
}
