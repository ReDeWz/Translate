package com.curtaintranslator.shared.translation

interface TranslationProvider {
    suspend fun translateBatch(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String>
}

class TranslationCache(
    private val maxEntries: Int = 500,
) {
    private val entries = LinkedHashMap<String, String>()

    fun normalize(text: String): String =
        text.trim().replace(WHITESPACE_REGEX, " ")

    private fun key(sourceLang: String, targetLang: String, normalizedText: String): String =
        "$sourceLang->$targetLang::$normalizedText"

    fun get(sourceLang: String, targetLang: String, text: String): String? {
        val k = key(sourceLang, targetLang, normalize(text))
        val value = entries.remove(k) ?: return null
        entries[k] = value
        return value
    }

    fun put(sourceLang: String, targetLang: String, text: String, translated: String) {
        if (maxEntries <= 0) return
        val normalized = normalize(text)
        if (normalized.isEmpty()) return
        val k = key(sourceLang, targetLang, normalized)
        entries.remove(k)
        entries[k] = translated
        while (entries.size > maxEntries) {
            val eldestKey = entries.keys.firstOrNull() ?: break
            entries.remove(eldestKey)
        }
    }

    fun size(): Int = entries.size

    fun clear() {
        entries.clear()
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")
    }
}

class CachedTranslationPipeline(
    private val provider: TranslationProvider,
    private val cache: TranslationCache = TranslationCache(),
) {
    suspend fun translateAll(
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> {
        if (texts.isEmpty()) return emptyMap()
        if (sourceLang == targetLang) return texts.associateWith { it }

        val result = LinkedHashMap<String, String>(texts.size)
        val missesByNormalized = LinkedHashMap<String, MutableList<String>>()

        for (raw in texts) {
            val normalized = cache.normalize(raw)
            if (!isTranslatable(normalized)) {
                result[raw] = raw
                continue
            }

            val cached = cache.get(sourceLang, targetLang, normalized)
            if (cached != null) {
                result[raw] = cached
            } else {
                missesByNormalized.getOrPut(normalized) { mutableListOf() }.add(raw)
            }
        }

        if (missesByNormalized.isNotEmpty()) {
            val uniqueMisses = missesByNormalized.keys.toList()
            val translatedBatch = provider.translateBatch(uniqueMisses, sourceLang, targetLang)
            for ((normalized, rawOriginals) in missesByNormalized) {
                val translated = translatedBatch[normalized]
                if (!translated.isNullOrBlank()) {
                    cache.put(sourceLang, targetLang, normalized, translated)
                    for (raw in rawOriginals) {
                        result[raw] = translated
                    }
                } else {
                    // Transient error or unconfigured provider: return original text without poisoning cache
                    for (raw in rawOriginals) {
                        result[raw] = raw
                    }
                }
            }
        }

        return result
    }

    private fun isTranslatable(normalized: String): Boolean {
        if (normalized.length < 2) return false
        return normalized.any { it.isLetter() }
    }
}
