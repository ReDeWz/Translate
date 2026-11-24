package com.curtaintranslator.shared.color

object ContrastMath {
    const val LIGHT_TEXT_ARGB: Int = 0xFFF4F6FA.toInt()
    const val DARK_TEXT_ARGB: Int = 0xFF14161A.toInt()

    fun relativeLuminance(argb: Int): Double {
        val r = ((argb ushr 16) and 0xFF) / 255.0
        val g = ((argb ushr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    fun chooseContrastTextColor(backgroundColorArgb: Int): Int =
        if (relativeLuminance(backgroundColorArgb) < 0.48) LIGHT_TEXT_ARGB else DARK_TEXT_ARGB
}
