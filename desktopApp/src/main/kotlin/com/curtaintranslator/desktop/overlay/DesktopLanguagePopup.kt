package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import com.curtaintranslator.shared.model.SupportedLanguages
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridLayout
import java.awt.Rectangle
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JWindow
import javax.swing.SwingUtilities

/**
 * Window C: Compact floating in-overlay quick language switcher (`EN, ES, DE, FR, IT, PT, JA, KO, ZH`).
 * Opens directly next to the curtain pill so the user can change source/target language without
 * ever leaving the document or opening the main control window.
 */
class DesktopLanguagePopup(
    initialMonitor: MonitorInfo,
    private val onApply: (sourceLang: String, targetLang: String) -> Unit,
    private val onDismiss: () -> Unit,
) : JWindow(initialMonitor.device.defaultConfiguration) {

    private var monitor: MonitorInfo = initialMonitor
    private var selectedSource: String = "en"
    private var selectedTarget: String = "es"

    private val sourceButtons = LinkedHashMap<String, JButton>()
    private val targetButtons = LinkedHashMap<String, JButton>()
    private val headerSummary = JLabel("EN → ES")

    init {
        isAlwaysOnTop = true
        focusableWindowState = true
        background = Color(16, 20, 32)
        contentPane = buildContent()
        pack()
    }

    fun attachToMonitor(newMonitor: MonitorInfo) {
        monitor = newMonitor
    }

    fun showNear(anchor: Rectangle, sourceLang: String, targetLang: String) {
        selectedSource = sourceLang
        selectedTarget = targetLang
        refreshSelectionStyles()
        pack()

        val m = monitor.logicalBounds
        val x = (anchor.x + (anchor.width - width) / 2).coerceIn(m.x + 12, m.x + m.width - width - 12)
        val belowY = anchor.y + anchor.height + 10
        val aboveY = anchor.y - height - 10
        val y = if (belowY + height <= m.y + m.height - 12) {
            belowY
        } else {
            aboveY.coerceIn(m.y + 12, m.y + m.height - height - 12)
        }

        setLocation(x, y)
        isVisible = true
        Win32OverlayBridge.applyFloatingInteractiveWindow(this, noActivate = false)
        SwingUtilities.invokeLater {
            if (isVisible) {
                Win32OverlayBridge.applyFloatingInteractiveWindow(this, noActivate = false)
            }
        }
    }

    fun hidePopup() {
        isVisible = false
    }

    private fun buildContent(): JPanel {
        val root = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = Color(17, 21, 33)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Color(99, 102, 241), 1),
                BorderFactory.createEmptyBorder(12, 14, 12, 14),
            )
        }

        val topRow = JPanel(BorderLayout()).apply {
            isOpaque = false
            maximumSize = Dimension(320, 28)
        }
        headerSummary.apply {
            foreground = Color(241, 245, 249)
            font = Font("Segoe UI", Font.BOLD, 13)
        }
        val closeBtn = styledPillButton("✕", Color(51, 65, 85), Color(226, 232, 240)) {
            hidePopup()
            onDismiss()
        }
        topRow.add(headerSummary, BorderLayout.WEST)
        topRow.add(closeBtn, BorderLayout.EAST)
        root.add(topRow)
        root.add(Box.createVerticalStrut(8))

        root.add(sectionTitle("Idioma origen (pantalla)"))
        root.add(Box.createVerticalStrut(4))
        root.add(buildLangGrid(isSource = true))
        root.add(Box.createVerticalStrut(10))

        root.add(sectionTitle("Traducir a"))
        root.add(Box.createVerticalStrut(4))
        root.add(buildLangGrid(isSource = false))
        root.add(Box.createVerticalStrut(12))

        val actionsRow = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
            isOpaque = false
            maximumSize = Dimension(320, 34)
        }
        val swapBtn = styledPillButton("⇄ Invertir", Color(36, 44, 68), Color(226, 232, 240)) {
            val prev = selectedSource
            selectedSource = selectedTarget
            selectedTarget = prev
            refreshSelectionStyles()
        }
        val applyBtn = styledPillButton("Aplicar", Color(124, 58, 237), Color.WHITE) {
            hidePopup()
            onApply(selectedSource, selectedTarget)
        }
        actionsRow.add(swapBtn)
        actionsRow.add(applyBtn)
        root.add(actionsRow)

        return root
    }

    private fun sectionTitle(text: String): JLabel = JLabel(text).apply {
        foreground = Color(148, 163, 184)
        font = Font("Segoe UI", Font.PLAIN, 11)
        alignmentX = LEFT_ALIGNMENT
    }

    private fun buildLangGrid(isSource: Boolean): JPanel {
        val grid = JPanel(GridLayout(3, 3, 6, 6)).apply {
            isOpaque = false
            maximumSize = Dimension(310, 96)
            alignmentX = LEFT_ALIGNMENT
        }
        for (lang in SupportedLanguages.all) {
            val btn = styledPillButton(
                "${lang.code.uppercase()} · ${lang.displayName.take(7)}",
                Color(30, 37, 56),
                Color(203, 213, 225),
            ) {
                if (isSource) {
                    if (lang.code == selectedTarget) selectedTarget = selectedSource
                    selectedSource = lang.code
                } else {
                    if (lang.code == selectedSource) selectedSource = selectedTarget
                    selectedTarget = lang.code
                }
                refreshSelectionStyles()
            }
            if (isSource) sourceButtons[lang.code] = btn else targetButtons[lang.code] = btn
            grid.add(btn)
        }
        return grid
    }

    private fun refreshSelectionStyles() {
        headerSummary.text =
            "${SupportedLanguages.displayNameFor(selectedSource)} → ${SupportedLanguages.displayNameFor(selectedTarget)}"
        for ((code, btn) in sourceButtons) {
            applyChipStyle(btn, selected = code == selectedSource)
        }
        for ((code, btn) in targetButtons) {
            applyChipStyle(btn, selected = code == selectedTarget)
        }
    }

    private fun applyChipStyle(btn: JButton, selected: Boolean) {
        btn.background = if (selected) Color(124, 58, 237) else Color(30, 37, 56)
        btn.foreground = if (selected) Color.WHITE else Color(203, 213, 225)
    }

    private fun styledPillButton(text: String, bg: Color, fg: Color, onClick: () -> Unit): JButton =
        JButton(text).apply {
            background = bg
            foreground = fg
            font = Font("Segoe UI", Font.BOLD, 11)
            isFocusPainted = false
            isBorderPainted = false
            isOpaque = true
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            border = BorderFactory.createEmptyBorder(5, 8, 5, 8)
            addActionListener { onClick() }
        }
}
