package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.service.DesktopCurtainController
import com.curtaintranslator.desktop.telemetry.CrashReporter
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridBagConstraints
import java.awt.GridBagLayout
import java.awt.GridLayout
import java.awt.Insets
import java.awt.Rectangle
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.JButton
import javax.swing.JColorChooser
import javax.swing.JComponent
import javax.swing.Icon
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JViewport
import javax.swing.Scrollable
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.border.EmptyBorder

/**
 * The control window's scope. Threading: Dispatchers.Swing, so collectors render on the EDT.
 * A failure that escapes one of its coroutines is logged as `event=crash stage=control_window`.
 */
internal fun controlWindowScope(): CoroutineScope =
    CoroutineScope(SupervisorJob() + Dispatchers.Swing + CrashReporter.coroutineHandler(ControlTuning.STAGE_CONTROL_WINDOW))

/** Control panel only: the native curtain, OCR and global shortcuts live in the controller. */
class DesktopControlWindow(
    private val controller: DesktopCurtainController,
) : JFrame("Curtain Translator · Windows PC") {

    private val uiScope = controlWindowScope()
    private val controls = ControlBindings()
    private val health = HealthCard()

    init {
        defaultCloseOperation = DISPOSE_ON_CLOSE
        minimumSize = Dimension(980, 620)
        val workArea = graphicsConfiguration.bounds
        size = Dimension(minOf(1160, workArea.width), minOf(916, workArea.height - 65))
        setLocationRelativeTo(null)
        contentPane = controlBackdrop().apply { layout = BorderLayout() }
        add(controls.buildTopHeader(), BorderLayout.NORTH)
        add(buildWorkspace(), BorderLayout.CENTER)
        add(controls.buildFooterBar(), BorderLayout.SOUTH)

        controls.bindController(controller)
        uiScope.launch { controller.state.collect { controls.render(it) } }
        // Threading: uiScope runs on Dispatchers.Swing, so the lines are combined, mapped and rendered on the EDT.
        uiScope.launch { healthLines(controller).collect(health::render) }

        addWindowListener(object : WindowAdapter() {
            override fun windowClosed(e: WindowEvent?) {
                uiScope.cancel()
                // Controller cleanup may wait for OCR and queues overlay disposal on the EDT. A failing close is
                // logged as a crash of this thread and the app still exits.
                CrashReporter.threadFactory(ControlTuning.SHUTDOWN_THREAD, daemon = false).newThread {
                    try {
                        controller.close()
                    } finally {
                        SwingUtilities.invokeLater { kotlin.system.exitProcess(0) }
                    }
                }.start()
            }
        })
    }

    private fun ControlBindings.buildTopHeader(): JPanel {
        val header = chrome(BorderLayout(20, 0), top = false, padding = EmptyBorder(15, 24, 15, 24))
        val brand = JPanel(BorderLayout(13, 0)).apply {
            isOpaque = false
            add(glassPanel(Color(36, 68, 96), Color(84, 130, 168), 14).apply {
                layout = BorderLayout()
                preferredSize = Dimension(52, 50)
                add(JLabel(Glyph.CURTAIN.icon(27, accentBlue), SwingConstants.CENTER))
            }, BorderLayout.WEST)
            add(verticalPanel().apply {
                add(eyebrow("WINDOWS  /  LECTURA EN VIVO"))
                add(Box.createVerticalStrut(2))
                add(JLabel("Curtain Translator").apply {
                    foreground = textPrimary
                    font = uiFont(26, Font.BOLD)
                    alignmentX = LEFT_ALIGNMENT
                })
            }, BorderLayout.CENTER)
        }
        styleSecondaryButton(centerBtn, Glyph.CENTER)
        styleSecondaryButton(rescanBtn, Glyph.SCAN)
        stylePrimaryButton(toggleBtn, Glyph.PLAY)
        header.add(brand, BorderLayout.CENTER)
        header.add(JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
            isOpaque = false
            add(centerBtn)
            add(rescanBtn)
            add(toggleBtn)
        }, BorderLayout.EAST)
        return header
    }

    private fun buildWorkspace(): JScrollPane {
        val content = object : JPanel(GridLayout(1, 2, 16, 0)), Scrollable {
            override fun getPreferredScrollableViewportSize(): Dimension = preferredSize
            override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int = 20
            override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
                (visibleRect.height - 40).coerceAtLeast(20)
            override fun getScrollableTracksViewportWidth(): Boolean = true
            override fun getScrollableTracksViewportHeight(): Boolean = false
        }.apply {
            isOpaque = false
            border = EmptyBorder(16, 24, 14, 24)
            add(workspaceColumn(
                "01  /  CONFIGURACIÓN",
                controls.buildMonitorAndEngineCard(),
                controls.buildLanguagesAndDirectionCard(),
                controls.buildAppearanceCard(),
            ))
            add(workspaceColumn(
                "02  /  HERRAMIENTAS Y PRUEBAS",
                health.card,
                controls.buildRecordingCard(),
                buildHotkeysCard(),
                ReadingExamples.obsidian(),
                ReadingExamples.lightPaper(),
            ))
        }

        return JScrollPane(content, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER).apply {
            border = null
            isOpaque = false
            viewport.isOpaque = false
            // Translucent cards must repaint against the stationary window background when scrolling.
            viewport.scrollMode = JViewport.SIMPLE_SCROLL_MODE
            styleScrollBar(verticalScrollBar)
        }
    }

    private fun workspaceColumn(title: String, vararg cards: JPanel) = verticalPanel().apply {
        add(eyebrow(title))
        add(Box.createVerticalStrut(9))
        cards.forEachIndexed { index, card ->
            if (index != 0) add(Box.createVerticalStrut(10))
            // Let the column allocate extra width, not extra height, to its cards.
            add(object : JPanel(BorderLayout()) {
                override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
            }.apply {
                isOpaque = false
                alignmentX = LEFT_ALIGNMENT
                add(card)
            })
        }
        add(Box.createVerticalGlue())
    }

    private fun formRow(panel: JPanel, title: String, input: JComponent, action: JButton? = null, inset: Boolean = false) {
        panel.apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, if (inset) 40 else 32)
            if (inset) border = EmptyBorder(7, 0, 0, 0)
            add(subLabel(title).apply {
                preferredSize = Dimension(65, 30)
                labelFor = input
            }, BorderLayout.WEST)
            add(input, BorderLayout.CENTER)
            if (action != null) add(action, BorderLayout.EAST)
        }
    }

    private fun ControlBindings.buildMonitorAndEngineCard(): JPanel = createCard("Monitor y motor", Glyph.MONITOR).apply {
        styleCombo(monitorCombo)
        val refreshMonBtn = JButton("Detectar").apply {
            toolTipText = "Detectar monitores"
            styleSecondaryButton(this, Glyph.REFRESH)
            addActionListener { controller.refreshMonitors() }
        }
        val monitorRow = JPanel(BorderLayout(8, 0))
        formRow(monitorRow, "Monitor", monitorCombo, refreshMonBtn)
        add(monitorRow)
        add(Box.createVerticalStrut(7))

        styleLabeledCombo(engineCombo) { "${it.label} — ${it.subtitle}" }
        val engineRow = JPanel(BorderLayout(8, 0))
        formRow(engineRow, "Motor", engineCombo)
        add(engineRow)

        styleCombo(ollamaModelCombo)
        val refreshOllamaBtn = JButton("Actualizar").apply {
            toolTipText = "Actualizar modelos locales de Ollama"
            styleSecondaryButton(this, Glyph.REFRESH)
            addActionListener { controller.refreshOllamaModelsAsync() }
        }
        formRow(ollamaPanel, "Modelo IA", ollamaModelCombo, refreshOllamaBtn, inset = true)
        add(ollamaPanel)

        deepLKeyField.apply {
            background = bgPopup
            foreground = textPrimary
            caretColor = accentBlue
            font = uiFont(12)
            border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Color(59, 81, 103)), EmptyBorder(4, 8, 4, 8))
        }
        formRow(deepLPanel, "Clave API", deepLKeyField, inset = true)
        add(deepLPanel)
    }

    private fun ControlBindings.buildLanguagesAndDirectionCard(): JPanel = createCard("Idiomas y dirección", Glyph.LANGUAGES).apply {
        styleLangCombo(sourceLangCombo)
        styleLangCombo(targetLangCombo)
        val swapBtn = JButton().apply {
            toolTipText = "Intercambiar idiomas"
            accessibleContext.accessibleName = toolTipText
            styleSecondaryButton(this, Glyph.SWAP)
            addActionListener { controller.swapLanguages() }
        }
        add(JPanel(GridBagLayout()).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 52)
            fun languageField(title: String, combo: JComponent): JPanel = verticalPanel().apply {
                add(subLabel(title).apply { labelFor = combo })
                add(Box.createVerticalStrut(4))
                add(combo)
            }
            val cell = GridBagConstraints().apply {
                anchor = GridBagConstraints.SOUTH
                fill = GridBagConstraints.HORIZONTAL
                weightx = 1.0
                insets = Insets(0, 0, 0, 8)
            }
            cell.gridx = 0
            add(languageField("Origen", sourceLangCombo), cell)
            cell.gridx = 1
            cell.weightx = 0.0
            add(swapBtn, cell)
            cell.gridx = 2
            cell.weightx = 1.0
            cell.insets = Insets(0, 0, 0, 0)
            add(languageField("Traducción", targetLangCombo), cell)
        })
        add(Box.createVerticalStrut(10))
        add(subLabel("Zona traducida"))
        add(Box.createVerticalStrut(4))
        add(JPanel(GridLayout(1, 3, 6, 0)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 32)
            directionButtons.forEach { (direction, button) ->
                styleChoiceButton(button, when (direction) {
                    CurtainDirection.ABOVE_TRANSLATED -> Glyph.UP
                    CurtainDirection.BELOW_TRANSLATED -> Glyph.DOWN
                    CurtainDirection.BAND_ONLY -> Glyph.BAND
                })
                add(button)
            }
        })
        add(Box.createVerticalStrut(8))
        styleCheckBox(autoScanCheck)
        add(autoScanCheck)
    }

    private fun ControlBindings.buildAppearanceCard(): JPanel = createCard("Aspecto de la cortina", Glyph.SLIDERS).apply {
        styleCheckBox(minimalLineCheck)
        minimalLineCheck.toolTipText = "Haz doble clic sobre la línea o pulsa Alt+Mayús+L para recuperar la barra."
        add(minimalLineCheck)
        add(JLabel("Doble clic en la línea o Alt+Mayús+L para recuperar la barra.").apply {
            font = uiFont(11)
            foreground = textMuted
            alignmentX = LEFT_ALIGNMENT
            border = EmptyBorder(1, 25, 0, 0)
        })
        add(Box.createVerticalStrut(10))
        add(subLabel("Color de la línea"))
        add(Box.createVerticalStrut(4))
        val colorsRow = JPanel(FlowLayout(FlowLayout.LEFT, 5, 0)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            border = EmptyBorder(0, -5, 0, 0)
            maximumSize = Dimension(Int.MAX_VALUE, 32)
        }
        colorButtons.forEach { (argb, swatch) ->
            styleSwatch(swatch, argbToColor(argb))
            colorsRow.add(swatch)
        }
        val customColorBtn = JButton("Otro color")
        styleSecondaryButton(customColorBtn, Glyph.PALETTE)
        customColorBtn.addActionListener {
            val current = argbToColor(controller.state.value.config.lineColorArgb)
            val chosen = JColorChooser.showDialog(this@DesktopControlWindow, "Elegir color de la línea de cortina", current)
            if (chosen != null) {
                val argb = (0xFF shl 24) or (chosen.red shl 16) or (chosen.green shl 8) or chosen.blue
                controller.setLineColor(argb)
            }
        }
        colorsRow.add(customColorBtn)
        add(colorsRow)
        add(Box.createVerticalStrut(8))

        add(subLabel("Grosor de línea"))
        add(Box.createVerticalStrut(4))
        add(JPanel(GridLayout(1, 3, 6, 0)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 30)
            thicknessButtons.values.forEach {
                styleChoiceButton(it)
                add(it)
            }
        })
        add(Box.createVerticalStrut(9))

        add(subLabel("Iconos de la barra flotante"))
        add(Box.createVerticalStrut(4))
        add(JPanel(GridLayout(2, 3, 6, 2)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 48)
            toolbarChecks.forEach {
                styleCheckBox(it)
                add(it)
            }
        })
    }

    private fun ControlBindings.buildRecordingCard(): JPanel = createCard("Grabación y capturas", Glyph.VIDEO).apply {
        add(JLabel("Guarda el vídeo en tu equipo o prepara un recorte de Windows.").apply {
            foreground = textMuted
            font = uiFont(11)
            alignmentX = LEFT_ALIGNMENT
        })
        add(Box.createVerticalStrut(7))
        styleSecondaryButton(recordBtn, Glyph.VIDEO)
        styleSecondaryButton(snipBtn, Glyph.CROP)
        styleSecondaryButton(openRecordingBtn, Glyph.FOLDER)
        add(JPanel(GridLayout(1, 2, 7, 0)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            maximumSize = Dimension(Int.MAX_VALUE, 32)
            add(recordBtn)
            add(snipBtn)
        })
        recordingStatusLabel.foreground = textMuted
        recordingStatusLabel.font = uiFont(11)
        recordingStatusLabel.border = EmptyBorder(5, 0, 0, 0)
        recordingStatusLabel.alignmentX = LEFT_ALIGNMENT
        add(JPanel(BorderLayout()).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            add(openRecordingBtn, BorderLayout.WEST)
        })
        add(recordingStatusLabel)
    }

    private fun buildHotkeysCard(): JPanel = createCard("Atajos globales", Glyph.KEYBOARD).apply {
        add(JPanel(GridLayout(0, 2, 7, 5)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            GlobalHotkeyAction.entries.forEach { action ->
                add(glassPanel(Color(14, 21, 28, 158), borderSubtle, 7).apply {
                    layout = BorderLayout(3, 0)
                    border = EmptyBorder(4, 7, 4, 7)
                    add(JLabel(hotkeyPanelLabel(action)).apply {
                        foreground = textPrimary
                        font = uiFont(11)
                    }, BorderLayout.CENTER)
                    add(JLabel(action.shortcutLabel.replace("Shift", "Mayús")).apply {
                        foreground = accentBlue
                        font = Font(Font.MONOSPACED, Font.PLAIN, 10)
                    }, BorderLayout.EAST)
                })
            }
        })
    }

    private fun ControlBindings.buildFooterBar(): JPanel =
        chrome(BorderLayout(16, 0), top = true, padding = EmptyBorder(9, 24, 9, 24)).apply {
            statusLabel.apply {
                foreground = textPrimary
                font = uiFont(11, Font.BOLD)
                iconTextGap = 7
            }
            metricsLabel.apply {
                foreground = textMuted
                font = uiFont(11)
                horizontalAlignment = SwingConstants.RIGHT
            }
            add(statusLabel, BorderLayout.CENTER)
            add(metricsLabel, BorderLayout.EAST)
        }

    private fun chrome(layout: BorderLayout, top: Boolean, padding: EmptyBorder) =
        glassPanel(Color(10, 12, 15, 204), Color(0, 0, 0, 0), radius = 0).apply {
            this.layout = layout
            border = BorderFactory.createCompoundBorder(
                BorderFactory.createMatteBorder(if (top) 1 else 0, 0, if (top) 0 else 1, 0, Color(38, 53, 68)),
                padding,
            )
        }

    private fun argbToColor(argb: Int): Color = Color(argb, true)
}

/**
 * The status card's lines from the controller's typed states: the OCR helper, the active engine's provider health
 * (a DeepL engine without a key reads as a setup step) and the hotkeys Windows did not accept. Only the engine and
 * whether the DeepL key is blank are read from the state, never the key itself. Emits only when a line changes.
 */
private fun healthLines(controller: DesktopCurtainController): Flow<HealthLines> {
    val engine = controller.state
        .map { it.engineType to (it.engineType == TranslationEngineType.DEEPL_API && it.deepLApiKey.isBlank()) }
        .distinctUntilChanged()
    return combine(engine, controller.ocrHealth, controller.providerHealth, controller.unavailableHotkeys) {
            (type, keyMissing), ocr, providers, hotkeys ->
        HealthStatusText.lines(ocr, type, providers[type], keyMissing, hotkeys)
    }.distinctUntilChanged()
}

/**
 * The panel's "Estado" card: one row each for the OCR helper, the translation engine and the global hotkeys, with a
 * dot coloured by its tone. It shows only the lines [HealthStatusText] built. Threading: EDT only.
 */
internal class HealthCard {
    private class Row(title: String) {
        val title: JLabel = subLabel(title).apply {
            preferredSize = Dimension(88, 18)
            iconTextGap = 6
            verticalAlignment = SwingConstants.TOP
        }
        val message = bodyText("", rows = 2, size = 11, tint = textPrimary)
        val panel: JPanel = object : JPanel(BorderLayout(8, 0)) {
            override fun getMaximumSize() = Dimension(Int.MAX_VALUE, preferredSize.height)
        }.apply {
            isOpaque = false
            alignmentX = JPanel.LEFT_ALIGNMENT
            add(this@Row.title, BorderLayout.WEST)
            add(message, BorderLayout.CENTER)
        }

        fun show(line: HealthLine) {
            if (message.text != line.text) message.text = line.text
            val dot = DOTS.getValue(line.tone)
            if (title.icon !== dot) title.icon = dot
        }
    }

    private val rows = listOf(Row("OCR"), Row("Traducción"), Row("Atajos"))

    val card: JPanel = createCard("Estado", Glyph.CHECK).apply {
        rows.forEachIndexed { index, row ->
            if (index != 0) add(Box.createVerticalStrut(6))
            add(row.panel)
        }
    }

    fun render(lines: HealthLines) {
        rows[0].show(lines.ocr)
        rows[1].show(lines.translation)
        rows[2].show(lines.hotkeys)
    }

    /** What each row shows, top to bottom. */
    internal val shown: List<String> get() = rows.map { it.message.text }
    /** Each row's dot, top to bottom. */
    internal val dots: List<Icon?> get() = rows.map { it.title.icon }

    private companion object {
        val DOTS: Map<HealthTone, Icon> = mapOf(
            HealthTone.OK to Glyph.DOT.icon(11, statusGreen),
            HealthTone.PENDING to Glyph.DOT.icon(11, accentBlue),
            HealthTone.WARNING to Glyph.DOT.icon(11, ControlTuning.HEALTH_WARNING),
            HealthTone.ERROR to Glyph.DOT.icon(11, ControlTuning.HEALTH_ERROR),
        )
    }
}

/** The shortcut card's name for each global hotkey; exhaustive, so a new hotkey cannot leave the window unbuilt. */
internal fun hotkeyPanelLabel(action: GlobalHotkeyAction): String = when (action) {
    GlobalHotkeyAction.TOGGLE_CURTAIN -> "Activar / detener"
    GlobalHotkeyAction.INVERT_DIRECTION -> "Invertir"
    GlobalHotkeyAction.TOGGLE_MINIMAL_LINE -> "Solo línea"
    GlobalHotkeyAction.FORCE_RESCAN -> "Reescanear"
    GlobalHotkeyAction.CAPTURE_MODE -> "Captura"
    GlobalHotkeyAction.CENTER_CURTAIN -> "Centrar"
    GlobalHotkeyAction.RECORD_VIEW -> "Grabar"
    GlobalHotkeyAction.DEBUG_PANEL -> "Depuración"
}
