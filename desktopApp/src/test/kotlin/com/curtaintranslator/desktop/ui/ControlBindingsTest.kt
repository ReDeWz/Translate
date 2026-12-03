package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.service.DesktopCurtainState
import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.CurtainLineColors
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.shared.model.SupportedLanguages
import java.awt.Component
import java.awt.Container
import javax.swing.AbstractButton
import javax.swing.JLabel
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue
import kotlin.test.assertSame

class ControlBindingsTest {
    @Test
    fun curtainMotionLeavesOptionWidgetsAndBordersUntouched() = onEdt {
        val controls = ControlBindings()
        val initial = DesktopCurtainState()
        controls.render(initial)
        val options: List<AbstractButton> =
            controls.colorButtons.values + controls.directionButtons.values +
                controls.thicknessButtons.values + controls.toolbarChecks
        val borders = options.map { it.border }
        val buttons = controls.colorButtons.values.toList()
        val combos = listOf(
            controls.sourceLangCombo, controls.targetLangCombo, controls.engineCombo,
            controls.monitorCombo, controls.ollamaModelCombo,
        )
        val models = combos.map { it.model }
        var comboEvents = 0
        combos.forEach { it.addActionListener { comboEvents++ } }
        var borderWrites = 0
        options.forEach { it.addPropertyChangeListener("border") { borderWrites++ } }

        controls.render(initial.copy(config = initial.config.copy(curtainFraction = 0.8f)))

        options.zip(borders).forEach { (button, border) -> assertSame(border, button.border) }
        buttons.zip(controls.colorButtons.values).forEach { (before, after) -> assertSame(before, after) }
        assertEquals(0, borderWrites)
        combos.zip(models).forEach { (combo, model) -> assertSame(model, combo.model) }
        assertEquals(0, comboEvents)
    }

    @Test
    fun controlStatesStillDistinguishActivePausedAndSelectedOptions() = onEdt {
        val controls = ControlBindings()
        val idle = DesktopCurtainState()
        controls.render(idle)
        val play = controls.toggleBtn.icon
        assertEquals("Activar cortina", controls.toggleBtn.text)
        assertFalse(controls.centerBtn.isEnabled)
        assertFalse(controls.rescanBtn.isEnabled)

        val active = idle.copy(
            isActive = true,
            excludeFromCaptureVerified = true,
            config = idle.config.copy(
                direction = CurtainDirection.BAND_ONLY,
                lineThickness = LineThickness.THICK,
                lineColorArgb = CurtainLineColors.CYAN,
            ),
        )
        controls.render(active)
        assertEquals("Detener cortina", controls.toggleBtn.text)
        assertNotSame(play, controls.toggleBtn.icon)
        assertTrue(controls.rescanBtn.isEnabled)
        assertTrue(controls.recordBtn.isEnabled)
        assertEquals(listOf(CurtainDirection.BAND_ONLY), controls.directionButtons.filterValues { it.isSelected }.keys.toList())
        assertEquals(listOf(LineThickness.THICK), controls.thicknessButtons.filterValues { it.isSelected }.keys.toList())
        assertEquals(listOf(CurtainLineColors.CYAN), controls.colorButtons.filterValues { it.isSelected }.keys.toList())

        controls.render(active.copy(snipMode = true))
        assertEquals("Terminar recorte", controls.snipBtn.text)
        assertFalse(controls.rescanBtn.isEnabled)
        assertFalse(controls.recordBtn.isEnabled)
    }

    @Test
    fun appearanceButtonsSendTheSameConfigChanges() = onEdt {
        val controls = ControlBindings()
        var config = CurtainConfig(direction = CurtainDirection.BAND_ONLY, lineColorArgb = 0xFF123456.toInt())
        controls.bindOptions(
            currentConfig = { config },
            setLanguages = { source, target -> config = config.copy(sourceLang = source, targetLang = target) },
            setDirection = { config = config.copy(direction = it) },
            setLineColor = { config = config.copy(lineColorArgb = it) },
            setLineThickness = { config = config.copy(lineThickness = it) },
            updateToolbarIcons = { config = config.copy(toolbarIcons = it(config.toolbarIcons)) },
        )
        controls.render(DesktopCurtainState(config = config))

        listOf(
            "Arriba" to CurtainDirection.ABOVE_TRANSLATED,
            "Abajo" to CurtainDirection.BELOW_TRANSLATED,
            "Banda" to CurtainDirection.BAND_ONLY,
        ).forEach { (label, direction) ->
            val before = config
            controls.directionButtons.values.single { it.text == label }.doClick(0)
            assertEquals(before.copy(direction = direction), config)
        }
        CurtainLineColors.presets.forEach { preset ->
            val before = config
            controls.colorButtons.values.single { it.toolTipText == preset.name }.doClick(0)
            assertEquals(before.copy(lineColorArgb = preset.argb), config)
        }
        LineThickness.entries.forEach { thickness ->
            val before = config
            controls.thicknessButtons.values.single { it.text == thickness.label }.doClick(0)
            assertEquals(before.copy(lineThickness = thickness), config)
        }
        val icons = config.toolbarIcons
        listOf(
            "Idioma" to icons.copy(showLanguagePicker = false),
            "Invertir ↑↓" to icons.copy(showDirectionButton = false),
            "Escanear R" to icons.copy(showScanButton = false),
            "Auto A" to icons.copy(showAutoToggle = false),
            "Solo línea —" to icons.copy(showMinimalToggle = false),
            "Cerrar ×" to icons.copy(showCloseButton = false),
        ).forEach { (label, expected) ->
            val before = config
            val check = controls.toolbarChecks.single { it.text == label }
            check.doClick(0)
            assertEquals(before.copy(toolbarIcons = expected), config)
            check.doClick(0)
            assertEquals(before, config)
        }
    }

    @Test
    fun languageSelectionsSwapOnCollisionAndRenderingDoesNotSendCommands() = onEdt {
        val controls = ControlBindings()
        var config = CurtainConfig()
        val changes = mutableListOf<Pair<String, String>>()
        controls.bindOptions(
            currentConfig = { config },
            setLanguages = { source, target ->
                changes += source to target
                config = config.copy(sourceLang = source, targetLang = target)
            },
            setDirection = {},
            setLineColor = {},
            setLineThickness = {},
            updateToolbarIcons = {},
        )

        fun render() = controls.render(DesktopCurtainState(config = config))
        fun language(code: String) = SupportedLanguages.all.single { it.code == code }

        render()
        controls.sourceLangCombo.selectedItem = language("es")
        render()
        controls.targetLangCombo.selectedItem = language("es")
        render()
        controls.sourceLangCombo.selectedItem = language("fr")
        render()
        controls.targetLangCombo.selectedItem = language("de")
        render()

        assertEquals(listOf("es" to "en", "en" to "es", "fr" to "es", "fr" to "de"), changes)
        assertEquals(language("fr"), controls.sourceLangCombo.selectedItem)
        assertEquals(language("de"), controls.targetLangCombo.selectedItem)
    }
}

class ReadingExamplesTest {
    @Test
    fun sampleCardsContainTheirOriginalReadingTexts() = onEdt {
        val dark = ReadingExamples.obsidian().descendants().toList()
        assertEquals(
            listOf("Prueba de lectura · tema oscuro", "Smart Connections", "Extended Graph", "Waypoint", "Contribution Graph"),
            dark.filterIsInstance<JLabel>().map { it.text },
        )
        assertEquals(
            listOf(
                "Find related notes and excerpts while writing. Your AI link building assistant works directly inside your local vault.",
                "Extends the features of the core Graph view, display images, manage tags, and filter connections interactively.",
                "Easily generate dynamic tables of contents in your folder notes using automatic waypoints that update as you organize.",
                "Generate an interactive heatmap to visualize and track your daily writing progress and study consistency.",
            ),
            dark.filterIsInstance<JTextArea>().map { it.text },
        )
        val light = ReadingExamples.lightPaper().descendants().toList()
        assertEquals(
            listOf("Prueba de lectura · tema claro", "Chapter 1 — Learning Languages Through Immersive Reading"),
            light.filterIsInstance<JLabel>().map { it.text },
        )
        assertEquals(
            "Drag the translucent curtain down over this paragraph whenever you encounter an unfamiliar expression. " +
                "Everything above the line adapts to the exact paper background and ink color while everything below stays in the original English text so your brain learns naturally.",
            light.filterIsInstance<JTextArea>().single().text,
        )
    }

    private fun Component.descendants(): Sequence<Component> = sequence {
        yield(this@descendants)
        if (this@descendants is Container) {
            for (child in this@descendants.components) yieldAll(child.descendants())
        }
    }
}

private fun onEdt(action: () -> Unit) {
    SwingUtilities.invokeAndWait { action() }
}
