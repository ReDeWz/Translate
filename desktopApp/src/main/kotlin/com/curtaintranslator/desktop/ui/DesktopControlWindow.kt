package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.service.DesktopCurtainController
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.Insets
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JColorChooser
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder
import kotlin.concurrent.thread

/**
 * Modern dark Windows 11 control panel for Curtain Translator PC.
 * Left column: activation, monitor picker, translation engine (Fast Web / Ollama GPU / DeepL),
 * languages, direction, appearance (line-only mode, 8+ custom colors, thickness, toolbar icons).
 * Right column: live telemetry, global hotkeys, and realistic Obsidian + paper English test cards.
 */
class DesktopControlWindow(
    private val controller: DesktopCurtainController,
) : JFrame("Curtain Translator · Windows PC") {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Swing)
    private val controls = ControlBindings()

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        minimumSize = Dimension(980, 720)
        size = Dimension(1120, 820)
        setLocationRelativeTo(null)
        contentPane.background = bgMain
        layout = BorderLayout()

        add(controls.buildTopHeader(), BorderLayout.NORTH)
        add(buildMainColumns(), BorderLayout.CENTER)
        add(controls.buildFooterBar(), BorderLayout.SOUTH)

        controls.bindController(controller)
        uiScope.launch { controller.state.collect { controls.render(it) } }

        addWindowListener(object : WindowAdapter() {
            override fun windowClosed(e: WindowEvent?) {
                uiScope.cancel()
                // Controller cleanup may wait for OCR and queues overlay disposal on the EDT.
                thread(name = "curtain-shutdown", isDaemon = false) {
                    try {
                        controller.close()
                    } finally {
                        SwingUtilities.invokeLater { kotlin.system.exitProcess(0) }
                    }
                }
            }
        })
    }

    private fun ControlBindings.buildTopHeader(): JPanel {
        val header = JPanel(BorderLayout(16, 0)).apply {
            background = Color(17, 21, 34)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(0, 0, 1, 0, borderSubtle),
                EmptyBorder(14, 20, 14, 20),
            )
        }

        val titleStack = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
        }
        titleStack.add(
            JLabel("Curtain Translator · PC (Windows 11)").apply {
                foreground = textPrimary
                font = Font("Segoe UI", Font.BOLD, 19)
            },
        )
        titleStack.add(
            JLabel("Traductor en tiempo real con cortina deslizable · Núcleo KMP compartido").apply {
                foreground = textMuted
                font = Font("Segoe UI", Font.PLAIN, 12)
            },
        )

        val actions = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply { isOpaque = false }
        stylePrimaryButton(toggleBtn, accentPurple)
        styleSecondaryButton(centerBtn)
        styleSecondaryButton(rescanBtn)
        actions.add(centerBtn)
        actions.add(rescanBtn)
        actions.add(toggleBtn)

        header.add(titleStack, BorderLayout.WEST)
        header.add(actions, BorderLayout.EAST)
        return header
    }

    private fun buildMainColumns(): JPanel {
        val split = JPanel(GridLayout(1, 2, 16, 0)).apply {
            background = bgMain
            border = EmptyBorder(16, 18, 12, 18)
        }

        split.add(scrollCards(
            controls.buildMonitorAndEngineCard(),
            controls.buildLanguagesAndDirectionCard(),
            controls.buildAppearanceCard(),
        ))
        split.add(scrollCards(
            controls.buildRecordingCard(),
            buildHotkeysCard(),
            ReadingExamples.obsidian(),
            ReadingExamples.lightPaper(),
        ))
        return split
    }

    private fun scrollCards(vararg cards: JPanel): JScrollPane {
        val content = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = bgMain
            cards.forEachIndexed { index, card ->
                if (index > 0) add(Box.createVerticalStrut(12))
                add(card)
            }
            add(Box.createVerticalGlue())
        }

        return JScrollPane(content).apply {
            border = null
            viewport.background = bgMain
            verticalScrollBar.unitIncrement = 16
        }
    }

    private fun formRow(panel: JPanel, title: String, input: JComponent, action: JButton? = null, inset: Boolean = false) {
        panel.apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, if (inset) 40 else 34)
            if (inset) border = EmptyBorder(8, 0, 0, 0)
            add(JLabel(title).apply {
                foreground = textMuted
                preferredSize = Dimension(78, 28)
            }, BorderLayout.WEST)
            add(input, BorderLayout.CENTER)
            if (action != null) add(action, BorderLayout.EAST)
        }
    }

    private fun ControlBindings.buildMonitorAndEngineCard(): JPanel {
        val card = createCard("Monitor y motor de traducción")

        val monitorRow = JPanel(BorderLayout(8, 0))
        styleCombo(monitorCombo)
        val refreshMonBtn = JButton("Detectar").apply {
            toolTipText = "Detectar monitores"
            styleSecondaryButton(this)
            addActionListener { controller.refreshMonitors() }
        }
        formRow(monitorRow, "Monitor:", monitorCombo, refreshMonBtn)
        card.add(monitorRow)
        card.add(Box.createVerticalStrut(10))

        val engineRow = JPanel(BorderLayout(8, 0))
        styleLabeledCombo(engineCombo, 5) { "${it.label} — ${it.subtitle}" }
        formRow(engineRow, "Motor:", engineCombo)
        card.add(engineRow)

        styleCombo(ollamaModelCombo)
        val refreshOllamaBtn = JButton("Actualizar").apply {
            toolTipText = "Actualizar modelos locales de Ollama"
            styleSecondaryButton(this)
            addActionListener { controller.refreshOllamaModelsAsync() }
        }
        formRow(ollamaPanel, "Modelo IA:", ollamaModelCombo, refreshOllamaBtn, inset = true)
        card.add(ollamaPanel)

        deepLKeyField.apply {
            background = bgSubtle
            foreground = textPrimary
            caretColor = textPrimary
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderSubtle),
                EmptyBorder(4, 8, 4, 8),
            )
        }
        formRow(deepLPanel, "API Key:", deepLKeyField, inset = true)
        card.add(deepLPanel)

        return card
    }

    private fun ControlBindings.buildLanguagesAndDirectionCard(): JPanel {
        val card = createCard("Idiomas y dirección de cortina")

        val langRow = JPanel(GridBagLayout()).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 36)
        }
        styleLangCombo(sourceLangCombo)
        styleLangCombo(targetLangCombo)
        val swapBtn = JButton("↔").apply {
            styleSecondaryButton(this)
            addActionListener { controller.swapLanguages() }
        }
        val gbc = GridBagConstraints().apply { fill = GridBagConstraints.HORIZONTAL; insets = Insets(0, 0, 0, 6) }
        gbc.gridx = 0; gbc.weightx = 0.45; langRow.add(sourceLangCombo, gbc)
        gbc.gridx = 1; gbc.weightx = 0.10; langRow.add(swapBtn, gbc)
        gbc.gridx = 2; gbc.weightx = 0.45; gbc.insets = Insets(0, 0, 0, 0); langRow.add(targetLangCombo, gbc)
        card.add(langRow)
        card.add(Box.createVerticalStrut(10))

        val dirRow = JPanel(GridLayout(1, 3, 8, 0)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 34)
        }
        directionButtons.values.forEach {
            styleSecondaryButton(it)
            dirRow.add(it)
        }
        card.add(dirRow)
        card.add(Box.createVerticalStrut(8))

        styleCheckBox(autoScanCheck)
        card.add(autoScanCheck)
        styleSecondaryButton(snipBtn)
        card.add(snipBtn)
        return card
    }

    private fun ControlBindings.buildAppearanceCard(): JPanel {
        val card = createCard("Personalización de la cortina y barra")

        styleCheckBox(minimalLineCheck)
        card.add(minimalLineCheck)
        card.add(
            JLabel("  En modo solo línea, haz doble clic sobre la línea o pulsa Alt+Shift+L para recuperar la barra.").apply {
                foreground = textMuted
                font = Font("Segoe UI", Font.PLAIN, 11)
                alignmentX = LEFT_ALIGNMENT
            },
        )
        card.add(Box.createVerticalStrut(10))

        // Color swatches
        card.add(subLabel("Color de la línea"))
        val colorsRow = JPanel(FlowLayout(FlowLayout.LEFT, 6, 6)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
        }
        colorButtons.forEach { (argb, swatch) ->
            swatch.apply {
                preferredSize = Dimension(28, 28)
                background = argbToColor(argb)
                isOpaque = true
                isFocusPainted = false
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            }
            colorsRow.add(swatch)
        }
        val customColorBtn = JButton("Otro...")
        styleSecondaryButton(customColorBtn)
        customColorBtn.preferredSize = Dimension(78, 28)
        customColorBtn.addActionListener {
            val current = argbToColor(controller.state.value.config.lineColorArgb)
            val chosen = JColorChooser.showDialog(this@DesktopControlWindow, "Elegir color de la línea de cortina", current)
            if (chosen != null) {
                val argb = (0xFF shl 24) or (chosen.red shl 16) or (chosen.green shl 8) or chosen.blue
                controller.setLineColor(argb)
            }
        }
        colorsRow.add(customColorBtn)
        card.add(colorsRow)
        card.add(Box.createVerticalStrut(8))

        // Line thickness
        card.add(subLabel("Grosor de línea"))
        val thickRow = JPanel(GridLayout(1, 3, 8, 0)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 32)
        }
        thicknessButtons.values.forEach {
            styleSecondaryButton(it)
            thickRow.add(it)
        }
        card.add(thickRow)
        card.add(Box.createVerticalStrut(10))

        // Customizable toolbar icons
        card.add(subLabel("Iconos visibles en la barra flotante"))
        val iconsGrid = JPanel(GridLayout(2, 3, 6, 4)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 56)
        }
        toolbarChecks.forEach {
            styleCheckBox(it)
            iconsGrid.add(it)
        }
        card.add(iconsGrid)

        return card
    }

    private fun ControlBindings.buildRecordingCard(): JPanel {
        val card = createCard("Grabación local")
        styleSecondaryButton(recordBtn)
        styleSecondaryButton(openRecordingBtn)
        recordingStatusLabel.foreground = textMuted
        recordingStatusLabel.alignmentX = LEFT_ALIGNMENT
        card.add(recordBtn)
        card.add(openRecordingBtn)
        card.add(recordingStatusLabel)
        return card
    }

    private fun buildHotkeysCard(): JPanel {
        val card = createCard("Atajos globales (funcionan en cualquier app)")
        val row = JPanel(FlowLayout(FlowLayout.LEFT, 8, 6)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
        }
        val labels = mapOf(
            GlobalHotkeyAction.TOGGLE_CURTAIN to "Activar / Parar",
            GlobalHotkeyAction.INVERT_DIRECTION to "Invertir",
            GlobalHotkeyAction.TOGGLE_MINIMAL_LINE to "Solo línea",
            GlobalHotkeyAction.FORCE_RESCAN to "Reescanear",
            GlobalHotkeyAction.CAPTURE_MODE to "Captura",
            GlobalHotkeyAction.CENTER_CURTAIN to "Centrar",
            GlobalHotkeyAction.RECORD_VIEW to "Grabar",
        )
        for (action in GlobalHotkeyAction.entries) {
            val pill = JLabel(" ${action.shortcutLabel} · ${labels[action]} ").apply {
                isOpaque = true
                background = bgSubtle
                foreground = textPrimary
                font = Font("Segoe UI", Font.PLAIN, 11)
                border = BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(borderSubtle),
                    EmptyBorder(4, 6, 4, 6),
                )
            }
            row.add(pill)
        }
        card.add(row)
        return card
    }

    private fun ControlBindings.buildFooterBar(): JPanel {
        val footer = JPanel(BorderLayout(12, 0)).apply {
            background = Color(17, 21, 34)
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(1, 0, 0, 0, borderSubtle),
                EmptyBorder(9, 20, 9, 20),
            )
        }
        statusLabel.apply {
            foreground = accentCyan
            font = Font("Segoe UI", Font.BOLD, 12)
        }
        metricsLabel.apply {
            foreground = textMuted
            font = Font("Segoe UI", Font.PLAIN, 11)
            horizontalAlignment = SwingConstants.RIGHT
        }
        footer.add(statusLabel, BorderLayout.WEST)
        footer.add(metricsLabel, BorderLayout.EAST)
        return footer
    }

    private fun argbToColor(argb: Int): Color =
        Color((argb ushr 16) and 0xFF, (argb ushr 8) and 0xFF, argb and 0xFF)
}
