package com.curtaintranslator.shared.model

enum class CurtainDirection {
    ABOVE_TRANSLATED,
    BELOW_TRANSLATED,
    BAND_ONLY;

    fun invert(): CurtainDirection = when (this) {
        ABOVE_TRANSLATED -> BELOW_TRANSLATED
        BELOW_TRANSLATED -> ABOVE_TRANSLATED
        BAND_ONLY -> BAND_ONLY
    }

    fun next(): CurtainDirection = when (this) {
        ABOVE_TRANSLATED -> BELOW_TRANSLATED
        BELOW_TRANSLATED -> BAND_ONLY
        BAND_ONLY -> ABOVE_TRANSLATED
    }
}

data class LanguageOption(
    val code: String,
    val displayName: String,
)

object SupportedLanguages {
    val all: List<LanguageOption> = listOf(
        LanguageOption("en", "English"),
        LanguageOption("es", "Español"),
        LanguageOption("fr", "Français"),
        LanguageOption("de", "Deutsch"),
        LanguageOption("it", "Italiano"),
        LanguageOption("pt", "Português"),
        LanguageOption("ja", "日本語"),
        LanguageOption("ko", "한국어"),
        LanguageOption("zh", "中文"),
    )

    fun displayNameFor(code: String): String =
        all.firstOrNull { it.code == code }?.displayName ?: code.uppercase()
}

data class CurtainConfig(
    val direction: CurtainDirection = CurtainDirection.ABOVE_TRANSLATED,
    val curtainFraction: Float = 0.48f,
    val bandHeightFraction: Float = 0.24f,
    val sourceLang: String = "en",
    val targetLang: String = "es",
    val autoScanEnabled: Boolean = true,
    val solidOpaqueMode: Boolean = true,
)

data class BoundingBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerY: Float get() = (top + bottom) * 0.5f
    val isValid: Boolean get() = right > left && bottom > top
}

data class TranslatedBlock(
    val id: String,
    val bounds: BoundingBox,
    val originalText: String,
    val translatedText: String,
    val backgroundColorArgb: Int,
    val textColorArgb: Int,
    val estimatedLineCount: Int = 1,
    val averageLineHeightPx: Float = 0f,
    val isBold: Boolean = false,
)

data class ClipRegion(
    val topPx: Float,
    val bottomPx: Float,
) {
    val heightPx: Float get() = (bottomPx - topPx).coerceAtLeast(0f)
    val isEmpty: Boolean get() = bottomPx <= topPx
}
