package com.curtaintranslator.desktop.translation

data class DetectedLanguage(
    val languageCode: String?,
    val confidence: Float,
)

/**
 * Lightweight zero-dependency offline language detector for Desktop screens.
 * Feeds into `:shared`'s [com.curtaintranslator.shared.translation.LanguageFilter] so UI chrome
 * already in the target language is left untouched while source-language text is translated.
 */
object DesktopLanguageHeuristic {

    private val SPANISH_WORDS = setOf(
        "el", "la", "los", "las", "un", "una", "unos", "unas", "de", "del", "al", "en", "con",
        "por", "para", "que", "como", "pero", "más", "sin", "sobre", "entre", "desde", "hasta",
        "también", "esta", "este", "estos", "estas", "ese", "esa", "son", "está", "están", "ser",
        "tiene", "tienen", "hacer", "puede", "pueden", "activar", "detener", "cortina", "traducir",
        "traducción", "idioma", "idiomas", "pantalla", "aplicación", "archivo", "configuración",
        "tu", "tus", "su", "sus", "nuestro", "nuestra", "cuando", "donde", "todo", "todos", "todas",
    )

    private val ENGLISH_WORDS = setOf(
        "the", "and", "for", "with", "that", "this", "from", "your", "you", "are", "was", "were",
        "have", "has", "had", "not", "but", "all", "can", "will", "about", "into", "while", "when",
        "where", "what", "which", "their", "they", "them", "our", "out", "use", "using", "find",
        "notes", "graph", "view", "plugins", "search", "settings", "display", "generate", "create",
        "interactive", "related", "folder", "folders", "files", "free", "paid", "official", "show",
        "more", "sign", "downloads", "cards", "list", "results", "links", "build", "save", "restore",
    )

    private val GERMAN_WORDS = setOf(
        "der", "die", "das", "und", "ist", "ein", "eine", "nicht", "mit", "auf", "für", "von",
        "den", "dem", "des", "sich", "auch", "als", "werden", "wird", "sind", "oder", "nach", "bei",
        "über", "durch", "einen", "einem", "einer", "kann", "können", "ihre", "einstellungen", "datei",
    )

    private val FRENCH_WORDS = setOf(
        "le", "la", "les", "des", "une", "est", "sont", "dans", "pour", "avec", "sur", "par",
        "plus", "pas", "vous", "nous", "mais", "qui", "que", "aux", "cette", "ces", "votre", "notre",
        "je", "elle", "il", "était", "été", "déjà", "très", "livre", "être", "avoir", "faire", "peut", "tous", "tout", "paramètres", "fichier", "recherche",
    )

    private val ITALIAN_WORDS = setOf(
        "il", "lo", "gli", "delle", "degli", "nella", "nelle", "con", "per", "che", "non", "sono",
        "questo", "questa", "questi", "queste", "come", "anche", "più", "dalla", "dallo", "impostazioni",
    )

    private val PORTUGUESE_WORDS = setOf(
        "os", "as", "uma", "uns", "umas", "dos", "das", "pelo", "pela", "não", "são", "está",
        "estão", "para", "com", "como", "mais", "também", "você", "seu", "sua", "configurações",
    )

    private val TOKEN_REGEX = Regex("[\\p{L}]+")
    private val AMBIGUOUS_READING_WORDS = setOf("a", "de", "me", "pie", "son")

    fun detect(text: String): DetectedLanguage {
        val trimmed = text.trim()
        if (trimmed.length < 2) return DetectedLanguage(null, 0f)

        // Script detection first (CJK / Korean / Japanese)
        var hiraganaKatakana = 0
        var hangul = 0
        var hanzi = 0
        for (c in trimmed) {
            val code = c.code
            when {
                code in 0x3040..0x30FF -> hiraganaKatakana++
                code in 0xAC00..0xD7AF -> hangul++
                code in 0x4E00..0x9FFF -> hanzi++
            }
        }
        if (hiraganaKatakana >= 2) return DetectedLanguage("ja", 0.96f)
        if (hangul >= 2) return DetectedLanguage("ko", 0.96f)
        if (hanzi >= 2 && hiraganaKatakana == 0) return DetectedLanguage("zh", 0.92f)

        // Diacritic boosts
        var esScore = 0f
        var enScore = 0f
        var deScore = 0f
        var frScore = 0f
        var itScore = 0f
        var ptScore = 0f

        for (c in trimmed.lowercase()) {
            when (c) {
                'ñ', '¿', '¡' -> esScore += 3.0f
                'é' -> { frScore += 0.8f; esScore += 0.8f }
                'á', 'í', 'ó', 'ú' -> {
                    esScore += 0.9f
                    ptScore += 0.4f
                }
                'ß', 'ä', 'ö' -> deScore += 2.6f
                'ü' -> {
                    deScore += 1.5f
                    esScore += 0.3f
                }
                'ç', 'ê', 'è', 'à', 'œ' -> frScore += 1.8f
                'ã', 'õ' -> ptScore += 3.0f
            }
        }

        val words = TOKEN_REGEX.findAll(trimmed.lowercase()).map { it.value }.toList()
        if (words.isEmpty()) return DetectedLanguage(null, 0f)

        for (w in words) {
            // Homographs do not count as evidence for the language of the OCR block.
            if (w in AMBIGUOUS_READING_WORDS) continue
            if (w in SPANISH_WORDS) esScore += 1.4f
            if (w in ENGLISH_WORDS) enScore += 1.4f
            if (w in GERMAN_WORDS) deScore += 1.4f
            if (w in FRENCH_WORDS) frScore += 1.4f
            if (w in ITALIAN_WORDS) itScore += 1.4f
            if (w in PORTUGUESE_WORDS) ptScore += 1.4f
        }

        val scores = listOf(
            "es" to esScore,
            "en" to enScore,
            "de" to deScore,
            "fr" to frScore,
            "it" to itScore,
            "pt" to ptScore,
        ).sortedByDescending { it.second }

        val top = scores[0]
        val second = scores[1]
        if (top.second < 1.3f) {
            return DetectedLanguage(null, 0f)
        }

        val margin = (top.second - second.second).coerceAtLeast(0f)
        val total = (top.second + second.second).coerceAtLeast(1f)
        val baseConfidence = (margin / total) * 0.55f + (top.second / (words.size + 1.5f)).coerceAtMost(1f) * 0.55f
        val confidence = baseConfidence.coerceIn(0.45f, 0.96f)
        return DetectedLanguage(top.first, confidence)
    }
}
