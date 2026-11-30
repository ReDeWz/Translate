package com.curtaintranslator.shared.translation

object LanguageFilter {

    private val SPANISH_DISTINCTIVE_CHARS = setOf('ñ', '¿', '¡')
    private val SPANISH_ACCENTS = setOf('á', 'í', 'ó', 'ú')

    /** A standalone "I", "y" or "à" can be dialogue, not punctuation/OCR noise. */
    fun hasTranslatableText(text: String, sourceLang: String): Boolean {
        val sample = text.trim()
        if (sample.length != 1) return sample.any(Char::isLetter)
        return when (normalizeCode(sourceLang)) {
            "en" -> sample.equals("I", true) || sample.equals("a", true)
            "es" -> sample[0].lowercaseChar() in "aeiouy"
            "fr" -> sample[0].lowercaseChar() in "aày"
            else -> false
        }
    }

    /**
     * Decides whether an OCR text block should be translated from [sourceLang] to [targetLang].
     * Uses strict confidence thresholds + diacritic hints so bilingual screens do not get mangled
     * while short mixed/cognate headings (like "Ocultar original 100% opaco") are NOT falsely skipped.
     */
    fun shouldTranslate(
        detectedLang: String?,
        confidence: Float,
        sourceLang: String,
        targetLang: String,
        sampleText: String = "",
    ): Boolean {
        val src = normalizeCode(sourceLang)
        val dst = normalizeCode(targetLang)
        if (src == dst) return false

        // Strong script/diacritic hint: Spanish accented words must be translated when source is Spanish
        if (src == "es" && sampleText.any { it.lowercaseChar() in SPANISH_DISTINCTIVE_CHARS ||
                (dst == "en" && it.lowercaseChar() in SPANISH_ACCENTS) }) {
            return true
        }
        // Conversely, Spanish accented text should NOT be re-translated when target is already Spanish
        if (dst == "es" && sampleText.any { it.lowercaseChar() in SPANISH_DISTINCTIVE_CHARS }) {
            return false
        }

        val detected = detectedLang?.let(::normalizeCode)
        if (detected.isNullOrEmpty() || detected == "und") {
            return true
        }

        // Only skip as "already in target language" when confidence is genuinely high
        val skipTargetThreshold = if (sampleText.length in 1..28) 0.78f else 0.65f
        if (detected == dst && confidence >= skipTargetThreshold) {
            return false
        }

        if (detected != src && confidence >= 0.85f) {
            return false
        }
        return true
    }

    private fun normalizeCode(raw: String): String =
        raw.trim().lowercase().substringBefore('-').substringBefore('_')
}
