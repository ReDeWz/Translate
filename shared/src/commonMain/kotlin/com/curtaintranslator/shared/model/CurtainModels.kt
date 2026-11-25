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

enum class LineThickness(val dp: Float, val label: String) {
    THIN(1.5f, "Fina"),
    MEDIUM(2.5f, "Media"),
    THICK(4.0f, "Gruesa"),
}

data class LineColorPreset(
    val name: String,
    val argb: Int,
)

object CurtainLineColors {
    val PURPLE: Int = 0xFFA78BFA.toInt()
    val WHITE: Int = 0xFFFFFFFF.toInt()
    val BLACK: Int = 0xFF111827.toInt()
    val PINK: Int = 0xFFF472B6.toInt()
    val CYAN: Int = 0xFF38BDF8.toInt()
    val GREEN: Int = 0xFF4ADE80.toInt()
    val ORANGE: Int = 0xFFFB923C.toInt()
    val RED: Int = 0xFFF87171.toInt()

    val presets: List<LineColorPreset> = listOf(
        LineColorPreset("Morado", PURPLE),
        LineColorPreset("Blanco", WHITE),
        LineColorPreset("Negro", BLACK),
        LineColorPreset("Rosa", PINK),
        LineColorPreset("Azul", CYAN),
        LineColorPreset("Verde", GREEN),
        LineColorPreset("Naranja", ORANGE),
        LineColorPreset("Rojo", RED),
    )
}

data class ToolbarIconsConfig(
    val showLanguagePicker: Boolean = true,
    val showDirectionButton: Boolean = true,
    val showScanButton: Boolean = true,
    val showAutoToggle: Boolean = true,
    val showMinimalToggle: Boolean = true,
    val showCloseButton: Boolean = true,
)

data class LanguageOption(
    val code: String,
    val displayName: String,
)

object SupportedLanguages {
    val all: List<LanguageOption> = listOf(
        LanguageOption("en", "English"),
        LanguageOption("es", "Español"),
        LanguageOption("de", "Deutsch"),
        LanguageOption("fr", "Français"),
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
    val minimalLineOnly: Boolean = false,
    val lineColorArgb: Int = CurtainLineColors.PURPLE,
    val lineThickness: LineThickness = LineThickness.MEDIUM,
    val toolbarIcons: ToolbarIconsConfig = ToolbarIconsConfig(),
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
