package com.curtaintranslator.desktop.ui

import com.curtaintranslator.shared.model.LanguageOption
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JSeparator
import javax.swing.border.EmptyBorder

internal val bgMain = Color(13, 16, 26)
internal val bgCard = Color(21, 26, 40)
internal val bgSubtle = Color(30, 37, 56)
internal val borderSubtle = Color(48, 59, 86)
internal val textPrimary = Color(241, 245, 249)
internal val textMuted = Color(148, 163, 184)
internal val accentPurple = Color(124, 58, 237)
internal val accentCyan = Color(56, 189, 248)
internal val dangerRed = Color(220, 38, 38)

internal fun createCard(title: String): JPanel = JPanel().apply {
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
    background = bgCard
    alignmentX = Component.LEFT_ALIGNMENT
    border = BorderFactory.createCompoundBorder(
        BorderFactory.createLineBorder(borderSubtle, 1),
        EmptyBorder(14, 16, 14, 16),
    )
    add(
        JLabel(title).apply {
            foreground = textPrimary
            font = Font("Segoe UI", Font.BOLD, 13)
            alignmentX = Component.LEFT_ALIGNMENT
        },
    )
    add(Box.createVerticalStrut(6))
    add(
        JSeparator().apply {
            foreground = borderSubtle
            background = borderSubtle
            maximumSize = Dimension(Int.MAX_VALUE, 1)
            alignmentX = Component.LEFT_ALIGNMENT
        },
    )
    add(Box.createVerticalStrut(10))
}

internal fun subLabel(text: String): JLabel = JLabel(text).apply {
    foreground = textMuted
    font = Font("Segoe UI", Font.BOLD, 11)
    alignmentX = Component.LEFT_ALIGNMENT
}

internal fun stylePrimaryButton(btn: JButton, bg: Color) {
    btn.apply {
        background = bg
        foreground = Color.WHITE
        font = Font("Segoe UI", Font.BOLD, 13)
        isFocusPainted = false
        isBorderPainted = false
        isOpaque = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = EmptyBorder(9, 18, 9, 18)
    }
}

internal fun styleSecondaryButton(btn: JButton) {
    btn.apply {
        background = bgSubtle
        foreground = textPrimary
        font = Font("Segoe UI", Font.BOLD, 12)
        isFocusPainted = false
        isBorderPainted = false
        isOpaque = true
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = EmptyBorder(7, 12, 7, 12)
    }
}

internal fun styleCheckBox(cb: JCheckBox) {
    cb.apply {
        isOpaque = false
        foreground = textPrimary
        font = Font("Segoe UI", Font.PLAIN, 12)
        isFocusPainted = false
        alignmentX = Component.LEFT_ALIGNMENT
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }
}

internal fun <T> styleCombo(combo: JComboBox<T>) {
    combo.apply {
        background = bgSubtle
        foreground = textPrimary
        font = Font("Segoe UI", Font.PLAIN, 12)
        isFocusable = false
    }
}

internal fun styleLangCombo(combo: JComboBox<LanguageOption>) =
    styleLabeledCombo(combo, 4) { "${it.code.uppercase()} · ${it.displayName}" }

internal fun <T> styleLabeledCombo(combo: JComboBox<T>, verticalPadding: Int, label: (T) -> String) {
    styleCombo(combo)
    combo.setRenderer { _, value, _, isSelected, _ ->
        JLabel(value?.let(label).orEmpty()).apply {
            isOpaque = true
            border = EmptyBorder(verticalPadding, 8, verticalPadding, 8)
            font = Font("Segoe UI", Font.PLAIN, 12)
            background = if (isSelected) accentPurple else bgSubtle
            foreground = textPrimary
        }
    }
}
