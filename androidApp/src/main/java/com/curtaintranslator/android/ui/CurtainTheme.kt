package com.curtaintranslator.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object CurtainPalette {
    val Background = Color(0xFF11131C)
    val CardSurface = Color(0xFF1A1D2B)
    val HighlightCard = Color(0xFF1E1B36)
    val InputSurface = Color(0xFF25293C)
    val SampleCard = Color(0xFF1E1E1E)
    val SampleBorder = Color(0xFF2E2E38)
    val SubtleBorder = Color(0xFF334155)

    val Accent = Color(0xFF8B5CF6)
    val AccentStrong = Color(0xFF7C3AED)
    val AccentSoft = Color(0xFFA78BFA)
    val ChipSelected = Color(0xFF5B21B6)
    val Danger = Color(0xFFDC2626)
    val Success = Color(0xFF4ADE80)
    val Warning = Color(0xFFFBBF24)
    val ErrorSoft = Color(0xFFFCA5A5)

    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFFCBD5E1)
    val TextMuted = Color(0xFF94A3B8)
    val InactiveDot = Color(0xFF64748B)
}

@Composable
fun CurtainTranslatorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = CurtainPalette.Accent,
            secondary = Color(0xFF38BDF8),
            background = CurtainPalette.Background,
            surface = CurtainPalette.CardSurface,
            onBackground = CurtainPalette.TextPrimary,
            onSurface = CurtainPalette.TextPrimary,
        ),
        content = content,
    )
}
