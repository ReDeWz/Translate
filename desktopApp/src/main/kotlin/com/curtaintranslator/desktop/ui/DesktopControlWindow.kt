package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.service.DesktopCurtainController
import com.curtaintranslator.desktop.service.DesktopCurtainState
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.CurtainLineColors
import com.curtaintranslator.shared.model.LanguageOption
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.shared.model.SupportedLanguages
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
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JColorChooser
import javax.swing.JComboBox
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.JScrollPane
import javax.swing.JSeparator
import javax.swing.JTextArea
import javax.swing.SwingConstants
import javax.swing.border.EmptyBorder
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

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
    private var syncingUi = false
    private var lastRenderedMonitorIds: List<String> = emptyList()
    private var lastRenderedOllamaModels: List<String> = emptyList()

    private val bgMain = Color(13, 16, 26)
    private val bgCard = Color(21, 26, 40)
    private val bgSubtle = Color(30, 37, 56)
    private val borderSubtle = Color(48, 59, 86)
    private val textPrimary = Color(241, 245, 249)
    private val textMuted = Color(148, 163, 184)
    private val accentPurple = Color(124, 58, 237)
    private val accentCyan = Color(56, 189, 248)
    private val dangerRed = Color(220, 38, 38)

    private val toggleBtn = JButton("Activar Cortina")
    private val centerBtn = JButton("Centrar")
    private val snipBtn = JButton("Preparar recorte de Windows").apply {
        toolTipText = "Alt+Mayús+P: pausa el OCR durante 30 s para capturar con Win+Mayús+S"
    }
    private val rescanBtn = JButton("Escanear ya")
    private val statusLabel = JLabel("Listo")
    private val metricsLabel = JLabel("WDA_EXCLUDEFROMCAPTURE · Sin parpadeo · 100% opaco + click-through")

    private val monitorCombo = JComboBox<MonitorInfo>()
    private val engineCombo = JComboBox(TranslationEngineType.entries.toTypedArray())
    private val ollamaPanel = JPanel(BorderLayout(8, 0))
    private val ollamaModelCombo = JComboBox<String>()
    private val deepLPanel = JPanel(BorderLayout(8, 0))
    private val deepLKeyField = JPasswordField()

    private val sourceLangCombo = JComboBox(SupportedLanguages.all.toTypedArray())
    private val targetLangCombo = JComboBox(SupportedLanguages.all.toTypedArray())

    private val dirAboveBtn = JButton("↑ Arriba traducido")
    private val dirBelowBtn = JButton("↓ Abajo traducido")
    private val dirBandBtn = JButton("≡ Banda")
    private val autoScanCheck = JCheckBox("Auto-escaneo inteligente al hacer scroll")
    private val minimalLineCheck = JCheckBox("Modo solo línea (ocultar barra de herramientas)")

    private val colorButtons = LinkedHashMap<Int, JButton>()
    private val customColorBtn = JButton("Otro...")
    private val thicknessButtons = LinkedHashMap<LineThickness, JButton>()

    private val iconLangCheck = JCheckBox("Idioma")
    private val iconDirCheck = JCheckBox("Invertir ↑↓")
    private val iconScanCheck = JCheckBox("Escanear R")
    private val iconAutoCheck = JCheckBox("Auto A")
    private val iconMinimalCheck = JCheckBox("Solo línea —")
    private val iconCloseCheck = JCheckBox("Cerrar ×")

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        minimumSize = Dimension(980, 720)
        size = Dimension(1120, 820)
        setLocationRelativeTo(null)
        contentPane.background = bgMain
        layout = BorderLayout()

        add(buildTopHeader(), BorderLayout.NORTH)
        add(buildMainColumns(), BorderLayout.CENTER)
        add(buildFooterBar(), BorderLayout.SOUTH)

        wireListeners()
        observeState()

        addWindowListener(object : WindowAdapter() {
            override fun windowClosed(e: WindowEvent?) {
                uiScope.cancel()
                controller.close()
                kotlin.system.exitProcess(0)
            }
        })
    }

    private fun buildTopHeader(): JPanel {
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

        val leftContent = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = bgMain
        }
        leftContent.add(buildMonitorAndEngineCard())
        leftContent.add(Box.createVerticalStrut(12))
        leftContent.add(buildLanguagesAndDirectionCard())
        leftContent.add(Box.createVerticalStrut(12))
        leftContent.add(buildAppearanceCard())
        leftContent.add(Box.createVerticalGlue())

        val leftScroll = JScrollPane(leftContent).apply {
            border = null
            viewport.background = bgMain
            verticalScrollBar.unitIncrement = 16
        }

        val rightContent = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = bgMain
        }
        rightContent.add(buildHotkeysCard())
        rightContent.add(Box.createVerticalStrut(12))
        rightContent.add(buildObsidianTestCards())
        rightContent.add(Box.createVerticalStrut(12))
        rightContent.add(buildLightPaperReadingCard())
        rightContent.add(Box.createVerticalGlue())

        val rightScroll = JScrollPane(rightContent).apply {
            border = null
            viewport.background = bgMain
            verticalScrollBar.unitIncrement = 16
        }

        split.add(leftScroll)
        split.add(rightScroll)
        return split
    }

    private fun buildMonitorAndEngineCard(): JPanel {
        val card = createCard("Monitor y motor de traducción")

        // Monitor row
        val monitorRow = JPanel(BorderLayout(8, 0)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 34)
        }
        styleCombo(monitorCombo)
        val refreshMonBtn = JButton("Detectar").apply {
            toolTipText = "Detectar monitores"
            styleSecondaryButton(this)
            addActionListener { controller.refreshMonitors() }
        }
        monitorRow.add(JLabel("Monitor:").apply { foreground = textMuted; preferredSize = Dimension(78, 28) }, BorderLayout.WEST)
        monitorRow.add(monitorCombo, BorderLayout.CENTER)
        monitorRow.add(refreshMonBtn, BorderLayout.EAST)
        card.add(monitorRow)
        card.add(Box.createVerticalStrut(10))

        // Engine row
        val engineRow = JPanel(BorderLayout(8, 0)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 34)
        }
        styleCombo(engineCombo)
        engineCombo.setRenderer { _, value, _, isSelected, _ ->
            JLabel(value?.let { "${it.label} — ${it.subtitle}" } ?: "").apply {
                isOpaque = true
                border = EmptyBorder(5, 8, 5, 8)
                font = Font("Segoe UI", Font.PLAIN, 12)
                background = if (isSelected) accentPurple else bgSubtle
                foreground = textPrimary
            }
        }
        engineRow.add(JLabel("Motor:").apply { foreground = textMuted; preferredSize = Dimension(78, 28) }, BorderLayout.WEST)
        engineRow.add(engineCombo, BorderLayout.CENTER)
        card.add(engineRow)

        // Ollama row
        ollamaPanel.apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            border = EmptyBorder(8, 0, 0, 0)
            maximumSize = Dimension(Int.MAX_VALUE, 40)
        }
        styleCombo(ollamaModelCombo)
        val refreshOllamaBtn = JButton("Actualizar").apply {
            toolTipText = "Actualizar modelos locales de Ollama"
            styleSecondaryButton(this)
            addActionListener { controller.refreshOllamaModelsAsync() }
        }
        ollamaPanel.add(JLabel("Modelo IA:").apply { foreground = textMuted; preferredSize = Dimension(78, 28) }, BorderLayout.WEST)
        ollamaPanel.add(ollamaModelCombo, BorderLayout.CENTER)
        ollamaPanel.add(refreshOllamaBtn, BorderLayout.EAST)
        ollamaPanel.isVisible = false
        card.add(ollamaPanel)

        // DeepL row
        deepLPanel.apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            border = EmptyBorder(8, 0, 0, 0)
            maximumSize = Dimension(Int.MAX_VALUE, 40)
        }
        deepLKeyField.apply {
            background = bgSubtle
            foreground = textPrimary
            caretColor = textPrimary
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(borderSubtle),
                EmptyBorder(4, 8, 4, 8),
            )
        }
        deepLPanel.add(JLabel("API Key:").apply { foreground = textMuted; preferredSize = Dimension(78, 28) }, BorderLayout.WEST)
        deepLPanel.add(deepLKeyField, BorderLayout.CENTER)
        deepLPanel.isVisible = false
        card.add(deepLPanel)

        return card
    }

    private fun buildLanguagesAndDirectionCard(): JPanel {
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
        listOf(dirAboveBtn, dirBelowBtn, dirBandBtn).forEach {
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

    private fun buildAppearanceCard(): JPanel {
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
        for (preset in CurtainLineColors.presets) {
            val swatch = JButton("").apply {
                preferredSize = Dimension(28, 28)
                background = argbToColor(preset.argb)
                toolTipText = preset.name
                isOpaque = true
                isFocusPainted = false
                cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                border = BorderFactory.createLineBorder(borderSubtle, 2)
                addActionListener { controller.setLineColor(preset.argb) }
            }
            colorButtons[preset.argb] = swatch
            colorsRow.add(swatch)
        }
        styleSecondaryButton(customColorBtn)
        customColorBtn.preferredSize = Dimension(78, 28)
        customColorBtn.addActionListener {
            val current = argbToColor(controller.state.value.config.lineColorArgb)
            val chosen = JColorChooser.showDialog(this, "Elegir color de la línea de cortina", current)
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
        for (t in LineThickness.entries) {
            val btn = JButton(t.label).apply {
                styleSecondaryButton(this)
                addActionListener { controller.setLineThickness(t) }
            }
            thicknessButtons[t] = btn
            thickRow.add(btn)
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
        listOf(iconLangCheck, iconDirCheck, iconScanCheck, iconAutoCheck, iconMinimalCheck, iconCloseCheck).forEach {
            styleCheckBox(it)
            iconsGrid.add(it)
        }
        card.add(iconsGrid)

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

    private fun buildObsidianTestCards(): JPanel {
        val card = createCard("Zona de prueba rápida · Tema Oscuro (estilo Obsidian)")
        val grid = JPanel(GridLayout(2, 2, 10, 10)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
        }
        val samples = listOf(
            "Smart Connections" to "Find related notes and excerpts while writing. Your AI link building assistant works directly inside your local vault.",
            "Extended Graph" to "Extends the features of the core Graph view, display images, manage tags, and filter connections interactively.",
            "Waypoint" to "Easily generate dynamic tables of contents in your folder notes using automatic waypoints that update as you organize.",
            "Contribution Graph" to "Generate an interactive heatmap to visualize and track your daily writing progress and study consistency.",
        )
        for ((title, desc) in samples) {
            val box = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                background = Color(27, 29, 36)
                border = BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(Color(49, 53, 66)),
                    EmptyBorder(12, 14, 12, 14),
                )
            }
            box.add(
                JLabel(title).apply {
                    foreground = Color(244, 244, 248)
                    font = Font("Segoe UI", Font.BOLD, 14)
                    alignmentX = LEFT_ALIGNMENT
                },
            )
            box.add(Box.createVerticalStrut(5))
            box.add(
                JTextArea(desc).apply {
                    isEditable = false
                    lineWrap = true
                    wrapStyleWord = true
                    isOpaque = false
                    foreground = Color(180, 186, 200)
                    font = Font("Segoe UI", Font.PLAIN, 12)
                    alignmentX = LEFT_ALIGNMENT
                },
            )
            grid.add(box)
        }
        card.add(grid)
        return card
    }

    private fun buildLightPaperReadingCard(): JPanel {
        val card = createCard("Zona de prueba rápida · Modo Lectura Claro")
        val paper = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = Color(249, 250, 251)
            border = EmptyBorder(14, 16, 14, 16)
            alignmentX = LEFT_ALIGNMENT
        }
        paper.add(
            JLabel("Chapter 1 — Learning Languages Through Immersive Reading").apply {
                foreground = Color(17, 24, 39)
                font = Font("Segoe UI", Font.BOLD, 15)
                alignmentX = LEFT_ALIGNMENT
            },
        )
        paper.add(Box.createVerticalStrut(6))
        paper.add(
            JTextArea(
                "Drag the translucent curtain down over this paragraph whenever you encounter an unfamiliar expression. " +
                    "Everything above the line adapts to the exact paper background and ink color while everything below stays in the original English text so your brain learns naturally.",
            ).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                isOpaque = false
                foreground = Color(55, 65, 81)
                font = Font("Segoe UI", Font.PLAIN, 13)
                alignmentX = LEFT_ALIGNMENT
            },
        )
        card.add(paper)
        return card
    }

    private fun buildFooterBar(): JPanel {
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

    private fun wireListeners() {
        toggleBtn.addActionListener { controller.toggleCurtain() }
        centerBtn.addActionListener { controller.centerCurtain() }
        snipBtn.addActionListener { controller.toggleCaptureMode() }
        rescanBtn.addActionListener { controller.triggerScan(force = true) }

        monitorCombo.addActionListener {
            if (!syncingUi && monitorCombo.selectedIndex >= 0) {
                controller.selectMonitor(monitorCombo.selectedIndex)
            }
        }
        engineCombo.addActionListener {
            if (!syncingUi) {
                (engineCombo.selectedItem as? TranslationEngineType)?.let { controller.setEngineType(it) }
            }
        }
        ollamaModelCombo.addActionListener {
            if (!syncingUi) {
                (ollamaModelCombo.selectedItem as? String)?.let { controller.setSelectedOllamaModel(it) }
            }
        }
        deepLKeyField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = syncKey()
            override fun removeUpdate(e: DocumentEvent?) = syncKey()
            override fun changedUpdate(e: DocumentEvent?) = syncKey()
            private fun syncKey() {
                if (!syncingUi) controller.setDeepLApiKey(String(deepLKeyField.password))
            }
        })

        sourceLangCombo.addActionListener {
            if (!syncingUi) {
                val src = (sourceLangCombo.selectedItem as? LanguageOption)?.code ?: return@addActionListener
                val cur = controller.state.value.config
                val dst = if (src == cur.targetLang) cur.sourceLang else cur.targetLang
                if (src != dst) controller.setLanguages(src, dst)
            }
        }
        targetLangCombo.addActionListener {
            if (!syncingUi) {
                val dst = (targetLangCombo.selectedItem as? LanguageOption)?.code ?: return@addActionListener
                val cur = controller.state.value.config
                val src = if (dst == cur.sourceLang) cur.targetLang else cur.sourceLang
                if (src != dst) controller.setLanguages(src, dst)
            }
        }

        dirAboveBtn.addActionListener { controller.setDirection(CurtainDirection.ABOVE_TRANSLATED) }
        dirBelowBtn.addActionListener { controller.setDirection(CurtainDirection.BELOW_TRANSLATED) }
        dirBandBtn.addActionListener { controller.setDirection(CurtainDirection.BAND_ONLY) }

        autoScanCheck.addActionListener { if (!syncingUi) controller.setAutoScanEnabled(autoScanCheck.isSelected) }
        minimalLineCheck.addActionListener { if (!syncingUi) controller.setMinimalLineOnly(minimalLineCheck.isSelected) }

        iconLangCheck.addActionListener { if (!syncingUi) controller.updateToolbarIcons { it.copy(showLanguagePicker = iconLangCheck.isSelected) } }
        iconDirCheck.addActionListener { if (!syncingUi) controller.updateToolbarIcons { it.copy(showDirectionButton = iconDirCheck.isSelected) } }
        iconScanCheck.addActionListener { if (!syncingUi) controller.updateToolbarIcons { it.copy(showScanButton = iconScanCheck.isSelected) } }
        iconAutoCheck.addActionListener { if (!syncingUi) controller.updateToolbarIcons { it.copy(showAutoToggle = iconAutoCheck.isSelected) } }
        iconMinimalCheck.addActionListener { if (!syncingUi) controller.updateToolbarIcons { it.copy(showMinimalToggle = iconMinimalCheck.isSelected) } }
        iconCloseCheck.addActionListener { if (!syncingUi) controller.updateToolbarIcons { it.copy(showCloseButton = iconCloseCheck.isSelected) } }
    }

    private fun observeState() {
        uiScope.launch {
            controller.state.collect { state ->
                renderState(state)
            }
        }
    }

    private fun renderState(s: DesktopCurtainState) {
        syncingUi = true
        try {
            // Primary button
            if (s.isActive) {
                toggleBtn.text = "■  Detener Cortina"
                toggleBtn.background = dangerRed
            } else {
                toggleBtn.text = "Activar Cortina"
                toggleBtn.background = accentPurple
            }
            centerBtn.isEnabled = s.isActive
            rescanBtn.isEnabled = s.isActive && !s.snipMode
            snipBtn.isEnabled = s.isActive
            snipBtn.text = if (s.snipMode) "Terminar recorte y reanudar" else "Preparar recorte de Windows"

            statusLabel.text = s.statusText
            val captureTag = if (s.snipMode) "Visible en Recortes · OCR en pausa" else if (s.excludeFromCaptureVerified) "Captura limpia (WDA_EXCLUDEFROMCAPTURE · OK)" else "Windows 11 Click-Through"
            metricsLabel.text = "$captureTag · Motor: ${s.engineType.label}"

            // Monitors
            val monitorIds = s.monitors.map { it.id }
            if (monitorIds != lastRenderedMonitorIds) {
                lastRenderedMonitorIds = monitorIds
                monitorCombo.model = DefaultComboBoxModel(s.monitors.toTypedArray())
            }
            if (s.selectedMonitorIndex in 0 until monitorCombo.itemCount) {
                monitorCombo.selectedIndex = s.selectedMonitorIndex
            }

            // Translation engine
            engineCombo.selectedItem = s.engineType
            ollamaPanel.isVisible = s.engineType == TranslationEngineType.OLLAMA_LOCAL
            deepLPanel.isVisible = s.engineType == TranslationEngineType.DEEPL_API

            val ollamaItems = if (s.ollamaModels.isEmpty()) listOf("(Ollama sin modelos detectados)") else s.ollamaModels
            if (ollamaItems != lastRenderedOllamaModels) {
                lastRenderedOllamaModels = ollamaItems
                ollamaModelCombo.model = DefaultComboBoxModel(ollamaItems.toTypedArray())
            }
            if (s.selectedOllamaModel.isNotEmpty()) {
                ollamaModelCombo.selectedItem = s.selectedOllamaModel
            }

            // Languages
            sourceLangCombo.selectedItem = SupportedLanguages.all.firstOrNull { it.code == s.config.sourceLang }
            targetLangCombo.selectedItem = SupportedLanguages.all.firstOrNull { it.code == s.config.targetLang }

            // Direction buttons
            highlightToggle(dirAboveBtn, s.config.direction == CurtainDirection.ABOVE_TRANSLATED)
            highlightToggle(dirBelowBtn, s.config.direction == CurtainDirection.BELOW_TRANSLATED)
            highlightToggle(dirBandBtn, s.config.direction == CurtainDirection.BAND_ONLY)

            autoScanCheck.isSelected = s.config.autoScanEnabled
            minimalLineCheck.isSelected = s.config.minimalLineOnly

            // Color swatches
            for ((argb, btn) in colorButtons) {
                val selected = argb == s.config.lineColorArgb
                btn.border = BorderFactory.createLineBorder(
                    if (selected) Color.WHITE else borderSubtle,
                    if (selected) 3 else 1,
                )
            }

            // Thickness
            for ((t, btn) in thicknessButtons) {
                highlightToggle(btn, t == s.config.lineThickness)
            }

            // Toolbar icons
            val icons = s.config.toolbarIcons
            iconLangCheck.isSelected = icons.showLanguagePicker
            iconDirCheck.isSelected = icons.showDirectionButton
            iconScanCheck.isSelected = icons.showScanButton
            iconAutoCheck.isSelected = icons.showAutoToggle
            iconMinimalCheck.isSelected = icons.showMinimalToggle
            iconCloseCheck.isSelected = icons.showCloseButton
        } finally {
            syncingUi = false
        }
    }

    private fun createCard(title: String): JPanel = JPanel().apply {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        background = bgCard
        alignmentX = LEFT_ALIGNMENT
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(borderSubtle, 1),
            EmptyBorder(14, 16, 14, 16),
        )
        add(
            JLabel(title).apply {
                foreground = textPrimary
                font = Font("Segoe UI", Font.BOLD, 13)
                alignmentX = LEFT_ALIGNMENT
            },
        )
        add(Box.createVerticalStrut(6))
        add(
            JSeparator().apply {
                foreground = borderSubtle
                background = borderSubtle
                maximumSize = Dimension(Int.MAX_VALUE, 1)
                alignmentX = LEFT_ALIGNMENT
            },
        )
        add(Box.createVerticalStrut(10))
    }

    private fun subLabel(text: String): JLabel = JLabel(text).apply {
        foreground = textMuted
        font = Font("Segoe UI", Font.BOLD, 11)
        alignmentX = LEFT_ALIGNMENT
    }

    private fun stylePrimaryButton(btn: JButton, bg: Color) {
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

    private fun styleSecondaryButton(btn: JButton) {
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

    private fun highlightToggle(btn: JButton, active: Boolean) {
        btn.background = if (active) accentPurple else bgSubtle
        btn.foreground = if (active) Color.WHITE else textMuted
    }

    private fun styleCheckBox(cb: JCheckBox) {
        cb.apply {
            isOpaque = false
            foreground = textPrimary
            font = Font("Segoe UI", Font.PLAIN, 12)
            isFocusPainted = false
            alignmentX = LEFT_ALIGNMENT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        }
    }

    private fun <T> styleCombo(combo: JComboBox<T>) {
        combo.apply {
            background = bgSubtle
            foreground = textPrimary
            font = Font("Segoe UI", Font.PLAIN, 12)
            isFocusable = false
        }
    }

    private fun styleLangCombo(combo: JComboBox<LanguageOption>) {
        styleCombo(combo)
        combo.setRenderer { _, value, _, isSelected, _ ->
            JLabel(value?.let { "${it.code.uppercase()} · ${it.displayName}" } ?: "").apply {
                isOpaque = true
                border = EmptyBorder(4, 8, 4, 8)
                font = Font("Segoe UI", Font.PLAIN, 12)
                background = if (isSelected) accentPurple else bgSubtle
                foreground = textPrimary
            }
        }
    }

    private fun argbToColor(argb: Int): Color =
        Color((argb ushr 16) and 0xFF, (argb ushr 8) and 0xFF, argb and 0xFF)
}
