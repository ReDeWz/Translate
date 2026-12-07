package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.service.DesktopCurtainController
import com.curtaintranslator.desktop.telemetry.CrashReporter
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import com.curtaintranslator.shared.model.CurtainDirection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
        val labels = mapOf(
            GlobalHotkeyAction.TOGGLE_CURTAIN to "Activar / detener",
            GlobalHotkeyAction.INVERT_DIRECTION to "Invertir",
            GlobalHotkeyAction.TOGGLE_MINIMAL_LINE to "Solo línea",
            GlobalHotkeyAction.FORCE_RESCAN to "Reescanear",
            GlobalHotkeyAction.CAPTURE_MODE to "Captura",
            GlobalHotkeyAction.CENTER_CURTAIN to "Centrar",
            GlobalHotkeyAction.RECORD_VIEW to "Grabar",
        )
        add(JPanel(GridLayout(0, 2, 7, 5)).apply {
            isOpaque = false
            alignmentX = LEFT_ALIGNMENT
            GlobalHotkeyAction.entries.forEach { action ->
                add(glassPanel(Color(14, 21, 28, 158), borderSubtle, 7).apply {
                    layout = BorderLayout(3, 0)
                    border = EmptyBorder(4, 7, 4, 7)
                    add(JLabel(labels.getValue(action)).apply {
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
