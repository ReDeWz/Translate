package com.curtaintranslator.android.ml

import com.curtaintranslator.shared.translation.TranslationProvider
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

class MlKitTranslationProvider : TranslationProvider {

    private val mutex = Mutex()
    private var activePair: Pair<String, String>? = null
    private var activeTranslator: Translator? = null

    suspend fun isModelDownloaded(langCode: String): Boolean = withContext(Dispatchers.IO) {
        val mlKitLang = toMlKitLanguage(langCode) ?: return@withContext false
        val model = TranslateRemoteModel.Builder(mlKitLang).build()
        RemoteModelManager.getInstance().isModelDownloaded(model).await()
    }

    suspend fun ensureModelsDownloaded(sourceLang: String, targetLang: String): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                val translator = getOrCreateTranslator(sourceLang, targetLang)
                val conditions = DownloadConditions.Builder().build()
                translator.downloadModelIfNeeded(conditions).await()
                Unit
            }
        }

    override suspend fun translateBatch(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> = withContext(Dispatchers.Default) {
        if (texts.isEmpty()) return@withContext emptyMap()
        val translator = getOrCreateTranslator(sourceLang, targetLang)
        translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()

        coroutineScope {
            texts.map { text ->
                async {
                    val translated = runCatching { translator.translate(text).await() }
                        .getOrDefault(text)
                    text to translated
                }
            }.awaitAll().toMap()
        }
    }

    private suspend fun getOrCreateTranslator(sourceLang: String, targetLang: String): Translator =
        mutex.withLock {
            val pair = sourceLang to targetLang
            val existing = activeTranslator
            if (existing != null && activePair == pair) {
                return existing
            }
            existing?.close()
            val src = toMlKitLanguage(sourceLang) ?: TranslateLanguage.ENGLISH
            val dst = toMlKitLanguage(targetLang) ?: TranslateLanguage.SPANISH
            val options = TranslatorOptions.Builder()
                .setSourceLanguage(src)
                .setTargetLanguage(dst)
                .build()
            val created = Translation.getClient(options)
            activePair = pair
            activeTranslator = created
            created
        }

    fun close() {
        activeTranslator?.close()
        activeTranslator = null
        activePair = null
    }

    companion object {
        fun toMlKitLanguage(code: String): String? = when (code.lowercase()) {
            "en" -> TranslateLanguage.ENGLISH
            "es" -> TranslateLanguage.SPANISH
            "fr" -> TranslateLanguage.FRENCH
            "de" -> TranslateLanguage.GERMAN
            "it" -> TranslateLanguage.ITALIAN
            "pt" -> TranslateLanguage.PORTUGUESE
            "ja" -> TranslateLanguage.JAPANESE
            "ko" -> TranslateLanguage.KOREAN
            "zh" -> TranslateLanguage.CHINESE
            else -> TranslateLanguage.fromLanguageTag(code)
        }
    }
}
