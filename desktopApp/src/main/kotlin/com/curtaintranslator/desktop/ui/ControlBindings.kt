package com.curtaintranslator.desktop.ui

import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.service.DesktopCurtainController
import com.curtaintranslator.desktop.service.DesktopCurtainState
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.CurtainLineColors
import com.curtaintranslator.shared.model.LanguageOption
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.shared.model.SupportedLanguages
import com.curtaintranslator.shared.model.ToolbarIconsConfig
import java.awt.BorderLayout
import javax.swing.Icon
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JPasswordField
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener

/** Owns the control widgets and syncs them with the controller on the Swing event thread. */
internal class ControlBindings {
    val toggleBtn = JButton("Activar cortina")
    val centerBtn = JButton("Centrar")
    val snipBtn = JButton("Preparar recorte").apply {
        toolTipText = "Alt+Mayús+P: pausa el OCR durante 30 s para capturar con Win+Mayús+S"
    }
    val recordBtn = JButton("Grabar pantalla").apply {
        isEnabled = false
        toolTipText = "Graba el monitor activo con la cortina, sin pausar el OCR. Las imágenes se guardan solo en este equipo; no se suben."
    }
    val openRecordingBtn = JButton("Abrir carpeta de grabación").apply { isVisible = false }
    val recordingStatusLabel = JLabel().apply { isVisible = false }
    val rescanBtn = JButton("Escanear ya")
    val statusLabel = JLabel("Listo")
    val metricsLabel = JLabel("WDA_EXCLUDEFROMCAPTURE · Sin parpadeo · 100% opaco + click-through")

    val monitorCombo = JComboBox<MonitorInfo>()
    val engineCombo = JComboBox(TranslationEngineType.entries.toTypedArray())
    val ollamaPanel = JPanel(BorderLayout(8, 0)).apply { isVisible = false }
    val ollamaModelCombo = JComboBox<String>()
    val deepLPanel = JPanel(BorderLayout(8, 0)).apply { isVisible = false }
    val deepLKeyField = JPasswordField()

    val sourceLangCombo = JComboBox(SupportedLanguages.all.toTypedArray())
    val targetLangCombo = JComboBox(SupportedLanguages.all.toTypedArray())
    val directionButtons = linkedMapOf(
        CurtainDirection.ABOVE_TRANSLATED to JButton("Arriba"),
        CurtainDirection.BELOW_TRANSLATED to JButton("Abajo"),
        CurtainDirection.BAND_ONLY to JButton("Banda"),
    )
    val autoScanCheck = JCheckBox("Escaneo automático al desplazarte")
    val minimalLineCheck = JCheckBox("Solo línea (ocultar barra de herramientas)")
    val colorButtons = CurtainLineColors.presets.associate { preset ->
        preset.argb to JButton("").apply { toolTipText = preset.name }
    }
    val thicknessButtons = LineThickness.entries.associateWith { JButton(it.label) }

    private class ToolbarOption(
        label: String,
        val selected: (ToolbarIconsConfig) -> Boolean,
        val change: (ToolbarIconsConfig, Boolean) -> ToolbarIconsConfig,
    ) {
        val check = JCheckBox(label)
    }

    private val toolbarOptions = listOf(
        ToolbarOption("Idioma", ToolbarIconsConfig::showLanguagePicker) { icons, show -> icons.copy(showLanguagePicker = show) },
        ToolbarOption("Invertir ↑↓", ToolbarIconsConfig::showDirectionButton) { icons, show -> icons.copy(showDirectionButton = show) },
        ToolbarOption("Escanear R", ToolbarIconsConfig::showScanButton) { icons, show -> icons.copy(showScanButton = show) },
        ToolbarOption("Auto A", ToolbarIconsConfig::showAutoToggle) { icons, show -> icons.copy(showAutoToggle = show) },
        ToolbarOption("Solo línea —", ToolbarIconsConfig::showMinimalToggle) { icons, show -> icons.copy(showMinimalToggle = show) },
        ToolbarOption("Cerrar ×", ToolbarIconsConfig::showCloseButton) { icons, show -> icons.copy(showCloseButton = show) },
    )
    val toolbarChecks = toolbarOptions.map { it.check }

    private val playIcon: Icon = Glyph.PLAY.icon(16)
    private val stopIcon: Icon = Glyph.STOP.icon(16)
    private val idleDot: Icon = Glyph.DOT.icon(11, accentBlue)
    private val activeDot: Icon = Glyph.DOT.icon(11, statusGreen)
    private var syncingUi = false
    private var rendered: DesktopCurtainState? = null

    fun bindController(controller: DesktopCurtainController) {
        toggleBtn.addActionListener { controller.toggleCurtain() }
        centerBtn.addActionListener { controller.centerCurtain() }
        snipBtn.addActionListener { controller.toggleCaptureMode() }
        recordBtn.addActionListener { controller.toggleRecording() }
        openRecordingBtn.addActionListener { controller.openRecordingFolder() }
        rescanBtn.addActionListener { controller.triggerScan(force = true) }
        monitorCombo.addActionListener {
            if (!syncingUi && monitorCombo.selectedIndex >= 0) {
                controller.selectMonitor(monitorCombo.selectedIndex)
            }
        }
        engineCombo.onSelection(controller::setEngineType)
        ollamaModelCombo.onSelection(controller::setSelectedOllamaModel)
        deepLKeyField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = syncKey()
            override fun removeUpdate(e: DocumentEvent?) = syncKey()
            override fun changedUpdate(e: DocumentEvent?) = syncKey()

            private fun syncKey() {
                if (!syncingUi) controller.setDeepLApiKey(String(deepLKeyField.password))
            }
        })
        autoScanCheck.addActionListener { controller.setAutoScanEnabled(autoScanCheck.isSelected) }
        minimalLineCheck.addActionListener { controller.setMinimalLineOnly(minimalLineCheck.isSelected) }
        bindOptions(
            currentConfig = { controller.state.value.config },
            setLanguages = controller::setLanguages,
            setDirection = controller::setDirection,
            setLineColor = controller::setLineColor,
            setLineThickness = controller::setLineThickness,
            updateToolbarIcons = controller::updateToolbarIcons,
        )
    }

    fun bindOptions(
        currentConfig: () -> CurtainConfig,
        setLanguages: (String, String) -> Unit,
        setDirection: (CurtainDirection) -> Unit,
        setLineColor: (Int) -> Unit,
        setLineThickness: (LineThickness) -> Unit,
        updateToolbarIcons: ((ToolbarIconsConfig) -> ToolbarIconsConfig) -> Unit,
    ) {
        bindLanguage(sourceLangCombo, true, currentConfig, setLanguages)
        bindLanguage(targetLangCombo, false, currentConfig, setLanguages)
        directionButtons.forEach { (direction, button) -> button.addActionListener { setDirection(direction) } }
        colorButtons.forEach { (argb, button) -> button.addActionListener { setLineColor(argb) } }
        thicknessButtons.forEach { (thickness, button) -> button.addActionListener { setLineThickness(thickness) } }
        toolbarOptions.forEach { option ->
            option.check.addActionListener {
                val selected = option.check.isSelected
                updateToolbarIcons { option.change(it, selected) }
            }
        }
    }

    private inline fun <reified T> JComboBox<T>.onSelection(crossinline action: (T) -> Unit) {
        addActionListener {
            if (!syncingUi) (selectedItem as? T)?.let { action(it) }
        }
    }

    private fun bindLanguage(
        combo: JComboBox<LanguageOption>,
        isSource: Boolean,
        currentConfig: () -> CurtainConfig,
        setLanguages: (String, String) -> Unit,
    ) {
        combo.onSelection { language ->
            val cfg = currentConfig()
            val current = if (isSource) cfg.sourceLang else cfg.targetLang
            val other = if (isSource) cfg.targetLang else cfg.sourceLang
            val paired = if (language.code == other) current else other
            if (language.code != paired) {
                if (isSource) setLanguages(language.code, paired) else setLanguages(paired, language.code)
            }
        }
    }

    fun render(state: DesktopCurtainState) {
        val previous = rendered
        syncingUi = true
        try {
            if (previous?.isActive != state.isActive) {
                toggleBtn.text = if (state.isActive) "Detener cortina" else "Activar cortina"
                toggleBtn.icon = if (state.isActive) stopIcon else playIcon
                statusLabel.icon = if (state.isActive) activeDot else idleDot
                centerBtn.isEnabled = state.isActive
                snipBtn.isEnabled = state.isActive
            }
            val canScan = state.isActive && !state.snipMode
            if (rescanBtn.isEnabled != canScan) rescanBtn.isEnabled = canScan
            if (previous?.snipMode != state.snipMode) {
                snipBtn.text = if (state.snipMode) "Terminar recorte" else "Preparar recorte"
            }
            renderRecording(state)
            if (statusLabel.text != state.statusText) {
                statusLabel.text = state.statusText
                statusLabel.toolTipText = state.statusText
            }
            if (previous == null || previous.snipMode != state.snipMode || previous.engineType != state.engineType ||
                previous.excludeFromCaptureVerified != state.excludeFromCaptureVerified
            ) {
                val captureTag = when {
                    state.snipMode -> "Visible en Recortes · OCR en pausa"
                    state.excludeFromCaptureVerified -> "Captura limpia (WDA_EXCLUDEFROMCAPTURE · OK)"
                    else -> "Windows 11 Click-Through"
                }
                val metrics = "$captureTag · Motor: ${state.engineType.label}"
                if (metricsLabel.text != metrics) metricsLabel.text = metrics
            }

            renderPickers(state, previous)
            renderOptions(state.config, previous?.config)
            rendered = state
        } finally {
            syncingUi = false
        }
    }

    private fun renderRecording(state: DesktopCurtainState) {
        val seconds = state.recordingSeconds
        val label = when {
            seconds != null -> "Detener grabación ($seconds s)"
            state.recordingStarting -> "Preparando grabación…"
            state.recordingFinishing -> "Guardando grabación…"
            else -> "Grabar pantalla"
        }
        if (recordBtn.text != label) recordBtn.text = label
        val busy = state.recordingStarting || state.recordingFinishing
        val canToggle = !busy && state.isActive && !state.snipMode && state.excludeFromCaptureVerified
        if (recordBtn.isEnabled != canToggle) recordBtn.isEnabled = canToggle
        val canOpen = state.lastRecordingFolder != null && seconds == null && !busy
        if (openRecordingBtn.isVisible != canOpen) openRecordingBtn.isVisible = canOpen
        val message = state.recordingMessage.orEmpty()
        if (recordingStatusLabel.text != message) recordingStatusLabel.text = message
        if (recordingStatusLabel.isVisible != message.isNotEmpty()) recordingStatusLabel.isVisible = message.isNotEmpty()
    }

    private fun renderPickers(state: DesktopCurtainState, previous: DesktopCurtainState?) {
        if (state.monitors != previous?.monitors) {
            monitorCombo.model = DefaultComboBoxModel(state.monitors.toTypedArray())
        }
        if (state.selectedMonitorIndex in 0 until monitorCombo.itemCount && monitorCombo.selectedIndex != state.selectedMonitorIndex) {
            monitorCombo.selectedIndex = state.selectedMonitorIndex
        }

        engineCombo.selectIfChanged(state.engineType)
        if (previous?.engineType != state.engineType) {
            val showOllama = state.engineType == TranslationEngineType.OLLAMA_LOCAL
            val showDeepL = state.engineType == TranslationEngineType.DEEPL_API
            if (ollamaPanel.isVisible != showOllama) ollamaPanel.isVisible = showOllama
            if (deepLPanel.isVisible != showDeepL) deepLPanel.isVisible = showDeepL
        }
        if (state.ollamaModels != previous?.ollamaModels) {
            val items = state.ollamaModels.ifEmpty { listOf("(Ollama sin modelos detectados)") }
            ollamaModelCombo.model = DefaultComboBoxModel(items.toTypedArray())
        }
        if (state.selectedOllamaModel.isNotEmpty()) ollamaModelCombo.selectIfChanged(state.selectedOllamaModel)
        sourceLangCombo.selectLanguage(state.config.sourceLang)
        targetLangCombo.selectLanguage(state.config.targetLang)
    }

    private fun renderOptions(config: CurtainConfig, previous: CurtainConfig?) {
        if (config.direction != previous?.direction) {
            directionButtons.forEach { (direction, button) -> button.selectIfChanged(direction == config.direction) }
        }
        autoScanCheck.checkIfChanged(config.autoScanEnabled)
        minimalLineCheck.checkIfChanged(config.minimalLineOnly)
        if (config.lineColorArgb != previous?.lineColorArgb) {
            colorButtons.forEach { (argb, button) ->
                button.selectIfChanged(argb == config.lineColorArgb)
            }
        }
        if (config.lineThickness != previous?.lineThickness) {
            thicknessButtons.forEach { (thickness, button) -> button.selectIfChanged(thickness == config.lineThickness) }
        }
        if (config.toolbarIcons != previous?.toolbarIcons) {
            toolbarOptions.forEach { it.check.checkIfChanged(it.selected(config.toolbarIcons)) }
        }
    }

    private fun JComboBox<LanguageOption>.selectLanguage(code: String) {
        if ((selectedItem as? LanguageOption)?.code != code) {
            selectIfChanged(SupportedLanguages.all.firstOrNull { it.code == code })
        }
    }

    private fun <T> JComboBox<T>.selectIfChanged(item: T?) {
        if (selectedItem != item) selectedItem = item
    }

    private fun JCheckBox.checkIfChanged(selected: Boolean) {
        if (isSelected != selected) isSelected = selected
    }

    private fun JButton.selectIfChanged(selected: Boolean) {
        if (isSelected != selected) isSelected = selected
    }
}
