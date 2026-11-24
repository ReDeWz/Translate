package com.curtaintranslator.shared.translation

object LanguageFilter {

    /**
     * Decides whether a detected OCR text block should be translated from [sourceLang] to [targetLang].
     * Skips blocks already written in [targetLang] so bilingual screens (e.g. Spanish UI + English content)
     * never get mangled or re-translated unnecessarily.
     */
    fun shouldTranslate(
        detectedLang: String?,
        confidence: Float,
        sourceLang: String,
        targetLang: String,
    ): Boolean {
        val src = normalizeCode(sourceLang)
        val dst = normalizeCode(targetLang)
        if (src == dst) return false

        val detected = detectedLang?.let(::normalizeCode)
        if (detected.isNullOrEmpty() || detected == "und") {
            // Short titles/labels often return "und" (undetermined) — translate them cleanly
            return true
        }
        if (detected == dst && confidence >= 0.45f) {
            return false
        }
        if (detected != src && confidence >= 0.72f) {
            return false
        }
        return true
    }

    private fun normalizeCode(raw: String): String =
        raw.trim().lowercase().substringBefore('-').substringBefore('_')
}
