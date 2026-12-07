package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.ui.DebugSources
import com.curtaintranslator.desktop.ui.DebugPanelWindow
import com.curtaintranslator.desktop.capture.IncrementalOcr
import com.curtaintranslator.desktop.overlay.PatchReuse
import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.desktop.capture.DesktopScreenCapture
import com.curtaintranslator.desktop.capture.MonitorEnumerator
import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.capture.OcrHelperHealth
import com.curtaintranslator.desktop.capture.WindowsOcrEngine
import com.curtaintranslator.desktop.overlay.DesktopCurtainCanvasWindow
import com.curtaintranslator.desktop.overlay.DesktopHandleWindow
import com.curtaintranslator.desktop.overlay.DesktopLanguagePopup
import com.curtaintranslator.desktop.overlay.TypographyWarmup
import com.curtaintranslator.desktop.recording.OverlayCompositor
import com.curtaintranslator.desktop.recording.RecordingComposition
import com.curtaintranslator.desktop.recording.RecordingMetadata
import com.curtaintranslator.desktop.recording.RecordingSession
import com.curtaintranslator.desktop.recording.RecordingSpaceException
import com.curtaintranslator.desktop.recording.prepareRecordingAsync
import com.curtaintranslator.desktop.telemetry.CrashReporter
import com.curtaintranslator.desktop.translation.DeepLTranslationProvider
import com.curtaintranslator.desktop.translation.FastWebTranslationProvider
import com.curtaintranslator.desktop.translation.OllamaTranslationProvider
import com.curtaintranslator.desktop.translation.PersistentTranslationCache
import com.curtaintranslator.desktop.translation.ProviderHealth
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.translation.warmUp
import com.curtaintranslator.desktop.ui.ControlTuning
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import com.curtaintranslator.desktop.win32.GlobalHotkeyManager
import com.curtaintranslator.desktop.win32.ScrollIntentHook
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.shared.model.ToolbarIconsConfig
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.awt.Desktop
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.io.Closeable
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import javax.swing.SwingUtilities
import javax.swing.Timer

data class DesktopCurtainState(
    val isActive: Boolean = false,
    val isScanning: Boolean = false,
    val config: CurtainConfig = CurtainConfig(),
    val monitors: List<MonitorInfo> = emptyList(),
    val selectedMonitorIndex: Int = 0,
    val engineType: TranslationEngineType = TranslationEngineType.FAST_WEB,
    val ollamaModels: List<String> = emptyList(),
    val selectedOllamaModel: String = "",
    val deepLApiKey: String = "",
    val statusText: String = "Listo · Pulsa Activar Cortina o Alt+Shift+T",
    val lastOcrMs: Long = 0L,
    val lastTranslateMs: Long = 0L,
    val translatedBlockCount: Int = 0,
    val snipMode: Boolean = false,
    val excludeFromCaptureVerified: Boolean = false,
    internal val deepLRevision: Long = 0,
    val recordingSeconds: Int? = null,
    val recordingFinishing: Boolean = false,
    val lastRecordingFolder: Path? = null,
    val recordingMessage: String? = null,
    val recordingStarting: Boolean = false,
) {
    val selectedMonitor: MonitorInfo?
        get() = monitors.getOrNull(selectedMonitorIndex) ?: monitors.firstOrNull()
}

internal fun DesktopCurtainState.canRecordOn(monitor: MonitorInfo): Boolean =
    isActive && !snipMode && excludeFromCaptureVerified && monitor.sameCaptureAs(selectedMonitor)

internal fun DesktopCurtainState.activatePreparedRecording(
    monitor: MonitorInfo,
    prepared: Result<RecordingSession>,
    publish: (Result<RecordingSession>) -> Unit,
): Boolean {
    check(SwingUtilities.isEventDispatchThread())
    if (!canRecordOn(monitor)) return false
    val started = prepared.mapCatching { it.apply { startSampling() } }
    publish(started)
    return started.isSuccess
}

internal fun desktopHotkeyHandler(
    toggleRecording: () -> Unit,
    toggleSnip: () -> Unit,
    toggleCurtain: () -> Unit,
    isActive: () -> Boolean,
    invert: () -> Unit,
    toggleMinimal: () -> Unit,
    rescan: () -> Unit,
    center: () -> Unit,
    toggleDebugPanel: () -> Unit = {},
): (GlobalHotkeyAction) -> Unit = fun(action: GlobalHotkeyAction) {
    when (action) {
        GlobalHotkeyAction.RECORD_VIEW -> toggleRecording()
        GlobalHotkeyAction.CAPTURE_MODE -> toggleSnip()
        GlobalHotkeyAction.TOGGLE_CURTAIN -> toggleCurtain()
        GlobalHotkeyAction.INVERT_DIRECTION -> if (isActive()) invert()
        GlobalHotkeyAction.TOGGLE_MINIMAL_LINE -> if (isActive()) toggleMinimal()
        GlobalHotkeyAction.FORCE_RESCAN -> if (isActive()) rescan()
        GlobalHotkeyAction.CENTER_CURTAIN -> if (isActive()) center()
        GlobalHotkeyAction.DEBUG_PANEL -> toggleDebugPanel()
    }
}

/**
 * The controller's scope. Threading: Dispatchers.Default unless a launch names another dispatcher.
 * A failure that escapes one of its coroutines is logged as `event=crash stage=controller` and the
 * others keep running.
 */
internal fun controllerScope(): CoroutineScope =
    CoroutineScope(SupervisorJob() + Dispatchers.Default + CrashReporter.coroutineHandler(ControlTuning.STAGE_CONTROLLER))

/**
 * One curtain epoch: the controller's job (cancelled with it) and dispatcher plus the scroll signal.
 * A failure that escapes one of its coroutines is logged as `event=crash stage=curtain_epoch`.
 */
internal fun curtainEpochScope(controller: CoroutineScope, scroll: CoroutineContext): CoroutineScope =
    CoroutineScope(controller.coroutineContext + scroll + CrashReporter.coroutineHandler(ControlTuning.STAGE_CURTAIN_EPOCH))

/**
 * App-launch warm starts (S2): each step is its own coroutine on [scope] in [context], so none runs on the caller
 * (the EDT) or delays showing the window, and a step that fails is logged by the scope's crash handler without
 * stopping the others. The steps log their own outcome.
 */
internal fun launchWarmStarts(scope: CoroutineScope, context: CoroutineContext, vararg steps: suspend () -> Unit): List<Job> =
    steps.map { step -> scope.launch(context) { step() } }

/**
 * Picks each reading session's provider and decides when a provider stopped by a final failure (auth, quota,
 * missing model) may try again (L8 F2): Fast Web is one instance for the app's lifetime, so without these resets
 * such a failure would last until a restart. The first session after a curtain start warms its provider's
 * connection (S2); DeepL and Ollama keep their per-session instances, so the warm-up targets the instance in use.
 * Threading: callable from any thread (the controller calls it on the EDT); the warm-up runs on [scope] in
 * [warmContext] (Dispatchers.IO), never on the caller.
 */
internal class SessionProviders(
    private val scope: CoroutineScope,
    private val queue: TranslationQueue,
    private val fastWeb: TranslationProvider = FastWebTranslationProvider(),
    private val warmContext: CoroutineContext = Dispatchers.IO,
) {
    private val warmNext = AtomicBoolean(false)

    /** The curtain started: stopped providers may try again, and the next session's provider is warmed. */
    fun curtainStarted() {
        queue.resetHealth()
        warmNext.set(true)
    }

    /** The user forced a rescan or changed the DeepL key or the Ollama model: stopped providers may try again. */
    fun retryStopped() = queue.resetHealth()

    /** The provider of a new reading session for [state]'s engine. */
    fun forSession(state: DesktopCurtainState): TranslationProvider {
        val provider = when (state.engineType) {
            TranslationEngineType.FAST_WEB -> fastWeb
            TranslationEngineType.OLLAMA_LOCAL -> OllamaTranslationProvider(modelNameProvider = { state.selectedOllamaModel })
            TranslationEngineType.DEEPL_API -> DeepLTranslationProvider(apiKeyProvider = { state.deepLApiKey })
        }
        if (warmNext.getAndSet(false)) scope.launch(warmContext) { provider.warmUp() }
        return provider
    }
}

/**
 * Coordinates screen capture, native Windows OCR, `:shared` geometry/caching/filtering,
 * Win32 overlay windows (A/B/C), and global hotkeys on Windows 11.
 */
class DesktopCurtainController : Closeable {

    private val scope = controllerScope()
    @Volatile private var patchCache = PatchReuse()
    private val ocrEngine = WindowsOcrEngine()
    private val nativeOcr = Mutex()

    private val _state = MutableStateFlow(DesktopCurtainState(config = DesktopReadingLanguages.load()))
    val state: StateFlow<DesktopCurtainState> = _state.asStateFlow()

    private var canvasWindow: DesktopCurtainCanvasWindow? = null
    private var handleWindow: DesktopHandleWindow? = null
    private var languagePopup: DesktopLanguagePopup? = null

    private val diskTranslations = PersistentTranslationCache(
        Path.of(System.getenv("LOCALAPPDATA") ?: System.getProperty("java.io.tmpdir"), "CurtainTranslator", "cache"),
    )
    private val translations = TranslationQueue(scope, batchTime = { route, ms ->
        _state.update { if (it.isActive && it.route() == route) it.copy(lastTranslateMs = ms) else it }
    }, diskCache = diskTranslations)
    private val providers = SessionProviders(scope, translations)
    @Volatile private var session: DesktopReadingSession? = null
    private val scrollIntentHook = ScrollIntentHook()
    private var displayed: DisplayUpdate? = null
    private var installedView: ReadingView? = null
    private val closed = AtomicBoolean(false)
    private val recordingLock = Any()
    private var recordingStart: Any? = null
    private var recordingSession: RecordingSession? = null
    private val recordingTimer = Timer(200) { refreshRecordingStatus() }

    private var curtainYLocal: Float = 500f

    private val handleGlobalHotkey = desktopHotkeyHandler(
        toggleRecording = ::toggleRecording,
        toggleSnip = ::toggleCaptureMode,
        toggleCurtain = ::toggleCurtain,
        isActive = { _state.value.isActive },
        invert = ::cycleDirection,
        toggleMinimal = { setMinimalLineOnly(!_state.value.config.minimalLineOnly) },
        rescan = { triggerScan(force = true) },
        center = ::centerCurtain,
        toggleDebugPanel = ::toggleDebugPanel,
    )

    private val hotkeyManager = GlobalHotkeyManager { action ->
        scope.launch(Dispatchers.Swing) {
            handleGlobalHotkey(action)
        }
    }

    // Health for the panel (S1). Thread-safe state flows; the panel collects them on the EDT.
    /** The OCR helper: idle, starting, ready with its language, or failed with a stable code. */
    val ocrHealth: StateFlow<OcrHelperHealth> get() = ocrEngine.health
    /** Each engine's provider health as the translation queue last saw it. */
    val providerHealth: StateFlow<Map<TranslationEngineType, ProviderHealth>> get() = translations.health
    /** Labels (such as "Alt+Shift+T") of global hotkeys Windows did not accept. */
    val unavailableHotkeys: StateFlow<Set<String>> get() = hotkeyManager.unavailable

    init {
        refreshMonitors()
        refreshOllamaModelsAsync()
        hotkeyManager.start()
    }

    /** EDT only. Created on the first Alt+Shift+D and closed with the controller. */
    private var debugPanel: DebugPanelWindow? = null

    /** Alt+Shift+D (S1): shows or hides the live debug panel; works with the curtain stopped too. EDT only. */
    private fun toggleDebugPanel() {
        check(SwingUtilities.isEventDispatchThread())
        if (closed.get()) return
        val panel = debugPanel ?: DebugPanelWindow(
            DebugSources(
                translationQueue = { translations.stats() },
                providerHealth = { translations.health.value },
                ocrHealth = { ocrEngine.health.value },
                unavailableHotkeys = { hotkeyManager.unavailable.value },
            ),
        ).also { debugPanel = it }
        panel.toggle()
    }

    /**
     * App-launch warm starts (S2), off the EDT; call once the control window is visible. The disk translation cache
     * starts loading, the glyph masks start rendering and the OCR helper starts with the source language, so the
     * first curtain start pays none of them. Each logs its own outcome; none throws a helper or disk failure.
     */
    fun startWarmUps() {
        launchWarmStarts(scope, Dispatchers.IO,
            { diskTranslations.preload() },
            { TypographyWarmup.start() },
            { ocrEngine.warmUp(_state.value.config.sourceLang) },
        )
    }

    fun refreshMonitors() {
        _state.refreshCaptureMonitors(MonitorEnumerator.listMonitors(),::rebindMonitor)
        val monitor = _state.value.selectedMonitor ?: return
        curtainYLocal = CurtainGeometry.fractionToY(_state.value.config.curtainFraction, monitor.logicalHeight.toFloat())
    }

    fun refreshOllamaModelsAsync() {
        scope.launch(Dispatchers.IO) {
            val discovered = OllamaTranslationProvider.listInstalledModels()
            withContext(Dispatchers.Swing) {
                val cur = _state.value
                val preferred = cur.selectedOllamaModel.takeIf { it in discovered }
                    ?: discovered.firstOrNull { it.startsWith("qwen3.5:9b") && !it.contains("ctx") }
                    ?: discovered.firstOrNull { !it.contains("ctx") }
                    ?: discovered.firstOrNull().orEmpty()
                _state.update { it.copy(ollamaModels = discovered) }
                setSelectedOllamaModel(preferred)
            }
        }
    }

    fun selectMonitor(index: Int) {
        val monitors = _state.value.monitors
        if (index !in monitors.indices) return
        val previous = _state.value.selectedMonitor
        _state.update { it.copy(selectedMonitorIndex = index) }
        val monitor = monitors[index]
        curtainYLocal = CurtainGeometry.fractionToY(_state.value.config.curtainFraction, monitor.logicalHeight.toFloat())

        if (_state.value.isActive && !monitor.sameCaptureAs(previous)) rebindMonitor(monitor)
    }

    private fun rebindMonitor(monitor: MonitorInfo?) {
        scope.launch(Dispatchers.Swing) {
            val current = _state.value
            if (!current.isActive) return@launch
            if (monitor == null) {
                if (current.selectedMonitor == null) stopCurtain()
                return@launch
            }
            if (!monitor.sameCaptureAs(current.selectedMonitor)) return@launch
            stopRecording()
            curtainYLocal = CurtainGeometry.fractionToY(current.config.curtainFraction, monitor.logicalHeight.toFloat())
            languagePopup?.hidePopup()
            canvasWindow?.attachToMonitor(monitor)
            handleWindow?.attachToMonitor(monitor)
            languagePopup?.attachToMonitor(monitor)
            clearOverlayBlocks()
            syncOverlayWindowsOnEdt()
            scan(force = true)
        }
    }

    fun setEngineType(engine: TranslationEngineType) {
        if (_state.value.engineType == engine) return
        _state.update { it.copy(engineType = engine) }
        if (_state.value.isActive) scan(force = true)
    }

    fun setSelectedOllamaModel(model: String) {
        if (model.startsWith("(") || model == _state.value.selectedOllamaModel) return
        _state.update { it.copy(selectedOllamaModel = model) }
        providers.retryStopped()
        if (_state.value.isActive && _state.value.engineType == TranslationEngineType.OLLAMA_LOCAL) scan(force = true)
    }

    fun setDeepLApiKey(key: String) {
        val trimmed = key.trim()
        if (_state.value.deepLApiKey == trimmed) return
        _state.update { it.copy(deepLApiKey = trimmed,deepLRevision = it.deepLRevision+1) }
        providers.retryStopped()
        if (_state.value.isActive && _state.value.engineType == TranslationEngineType.DEEPL_API) scan(force = true)
    }

    private var snipTimer: javax.swing.Timer? = null

    fun toggleRecording() {
        if (!SwingUtilities.isEventDispatchThread()) { SwingUtilities.invokeLater { toggleRecording() }; return }
        val existing = synchronized(recordingLock) { recordingSession }
        if (existing != null) {
            existing.stop()
            refreshRecordingStatus()
            return
        }

        val snap = _state.value
        val monitor = snap.selectedMonitor ?: return
        val localData = System.getenv("LOCALAPPDATA")
        val request = Any()
        synchronized(recordingLock) {
            if (recordingStart != null) {
                recordingStart = null
                _state.update { it.copy(recordingStarting = false) }
                return
            }
            if (closed.get() || !_state.value.canRecordOn(monitor)) return
            if (localData.isNullOrBlank()) {
                _state.update { it.copy(recordingMessage = "No se encontró la carpeta de datos locales de Windows.") }
                return
            }
            recordingStart = request
            _state.update { it.copy(recordingStarting = true, recordingMessage = null) }
        }

        prepareRecordingAsync(scope, prepare = {
            val capture = DesktopScreenCapture()
            RecordingSession(
                root = Path.of(localData, "CurtainTranslator", "recordings"),
                metadata = RecordingMetadata(
                    monitor.id, Rectangle(monitor.logicalBounds), monitor.scaleX, monitor.scaleY,
                    snap.config.sourceLang, snap.config.targetLang, snap.engineType.name, snap.config.direction.name,
                ),
                capture = { capture.captureMonitor(monitor).image },
                compose = { image -> composeRecordingFrame(monitor, image) },
            )
        }) { prepared ->
            synchronized(recordingLock) {
                if (recordingStart !== request) return@synchronized false
                recordingStart = null
                _state.update { it.copy(recordingStarting = false) }
                if (closed.get()) return@synchronized false
                _state.value.activatePreparedRecording(monitor, prepared) { started ->
                    started.onSuccess { recorder ->
                        recordingSession = recorder
                        recordingTimer.start()
                        refreshRecordingStatus()
                    }.onFailure { error ->
                        val message = if (error is RecordingSpaceException) "Se necesita al menos 1 GB libre para grabar."
                            else "No se pudo iniciar la grabación."
                        _state.update { it.copy(recordingMessage = message) }
                    }
                }
            }
        }
    }

    fun openRecordingFolder() {
        val folder = _state.value.lastRecordingFolder ?: return
        scope.launch(Dispatchers.IO) {
            try {
                Desktop.getDesktop().open(folder.toFile())
            } catch (_: Exception) {
                _state.update { it.copy(recordingMessage = "No se pudo abrir la carpeta de grabación.") }
            }
        }
    }

    private fun stopRecording() {
        synchronized(recordingLock) {
            if (recordingStart != null) {
                recordingStart = null
                _state.update { it.copy(recordingStarting = false) }
            }
            recordingSession?.stop()
        }
    }

    private fun refreshRecordingStatus() {
        val current = synchronized(recordingLock) { recordingSession } ?: return
        current.stopIfExpired()
        val result = current.result
        if (result != null) {
            synchronized(recordingLock) { recordingSession = null }
            recordingTimer.stop()
            _state.update {
                it.copy(recordingSeconds = null, recordingFinishing = false, lastRecordingFolder = result.folder,
                    recordingMessage = if (result.failed) "La grabación se interrumpió por un error." else null)
            }
        } else {
            val seconds = current.elapsedSeconds
            val active = current.isRecording
            _state.update { it.copy(recordingSeconds = seconds.takeIf { active }, recordingFinishing = !active) }
        }
    }

    private fun isInstalledReadingPaintFresh(view: DesktopCurtainState, reader: DesktopReadingSession?): Boolean =
        isReadingPaintFresh(displayed, view, reader != null && isCurrent(reader)) {
            reader?.coordinator?.matchesLatest(it) == true
        }

    private fun composeRecordingFrame(monitor: MonitorInfo, image: BufferedImage): RecordingComposition {
        val compositor = OverlayCompositor(monitor.logicalBounds, image.width, image.height)
        return compositor.composeOnEdt(image, eligible = { !closed.get() && _state.value.canRecordOn(monitor) },
            fresh = { isInstalledReadingPaintFresh(_state.value, session) }) {
            val canvas = canvasWindow?.takeIf { it.isShowing && it.bounds == monitor.logicalBounds }
                ?: return@composeOnEdt null
            val handle = handleWindow?.takeIf { it.isShowing } ?: return@composeOnEdt null
            listOfNotNull(
                renderLayer(canvas.bounds, canvas::renderTo),
                renderLayer(handle.bounds, handle::renderTo),
            )
        }
    }

    /** Freeze before exposing the two overlay windows; resume only after BOTH are protected. */
    fun toggleCaptureMode() {
        if (!SwingUtilities.isEventDispatchThread()) { SwingUtilities.invokeLater { toggleCaptureMode() }; return }
        val state = _state.value
        if (!state.isActive) return
        val canvas = canvasWindow ?: return
        val handle = handleWindow ?: return
        val entering = !state.snipMode
        snipTimer?.stop()
        if (entering) {
            stopRecording()
            _state.update { it.copy(snipMode = true, isScanning = false, excludeFromCaptureVerified = false) }
            endSession()
            languagePopup?.hidePopup()
        }
        val canvasOk = Win32OverlayBridge.setSnipVisible(canvas, entering)
        val handleOk = Win32OverlayBridge.setSnipVisible(handle, entering)
        ReadingLog.event("event=snip enabled=$entering canvas=$canvasOk handle=$handleOk")
        if (!canvasOk || !handleOk) {
            stopCurtain()
            _state.update { it.copy(statusText = "Windows no pudo cambiar el modo de captura. Cortina detenida.") }
            return
        }
        if (entering) {
            _state.update { it.copy(statusText = "Cortina visible en capturas durante 30 s · Usa Win+Mayús+S · OCR en pausa") }
            snipTimer = javax.swing.Timer(30_000) { if (_state.value.snipMode) toggleCaptureMode() }.apply {
                isRepeats = false; start()
            }
        } else {
            // The user may have scrolled behind the frozen curtain. Invalidate it before showing new results.
            clearOverlayBlocks()
            _state.update { it.copy(snipMode = false, excludeFromCaptureVerified = true, statusText = "Lectura reanudada") }
            scan(force = true)
        }
    }

    fun startCurtain() {
        val monitor = _state.value.selectedMonitor ?: run {
            refreshMonitors()
            _state.value.selectedMonitor ?: return
        }

        scope.launch(Dispatchers.Swing) {
            if (_state.value.isActive) return@launch
            // A new curtain gives providers stopped by a final failure another chance; its first session warms
            // its provider's connection off the EDT.
            providers.curtainStarted()
            ensureOverlayWindows(monitor)
            curtainYLocal = CurtainGeometry.clampCurtainY(
                rawY = CurtainGeometry.fractionToY(0.48f, monitor.logicalHeight.toFloat()),
                screenHeightPx = monitor.logicalHeight.toFloat(),
                minTopInsetPx = 40f,
                minBottomInsetPx = 48f,
            )
            _state.update { cur ->
                cur.copy(
                    isActive = true,
                    config = cur.config.copy(
                        curtainFraction = CurtainGeometry.yToFraction(curtainYLocal, monitor.logicalHeight.toFloat()),
                    ),
                    statusText = "Cortina activa en ${monitor.label} · Escaneando…",
                )
            }

            canvasWindow?.attachToMonitor(monitor)
            handleWindow?.attachToMonitor(monitor)
            languagePopup?.attachToMonitor(monitor)
            clearOverlayBlocks()

            canvasWindow?.showOverlay()
            handleWindow?.showHandle()
            handleWindow?.let { Win32OverlayBridge.raiseTopmost(it) }
            val cleanCanvas = canvasWindow?.let { Win32OverlayBridge.excludeFromCapture(it) } == true
            val cleanHandle = handleWindow?.let { Win32OverlayBridge.excludeFromCapture(it) } == true
            val excludedOk = cleanCanvas && cleanHandle
            _state.update { it.copy(excludeFromCaptureVerified = excludedOk) }
            ReadingLog.event("event=overlay captureExcluded=$excludedOk")
            if (!excludedOk) {
                stopCurtain()
                _state.update { it.copy(statusText = "Windows no pudo excluir la cortina de la captura. Se detuvo para no traducirse a sí misma.") }
                return@launch
            }

            syncOverlayWindowsOnEdt()
            scan(force = true)
        }
    }

    fun stopCurtain() {
        endSession()
        // The scroll hook lives as long as the curtain; stopping it only posts WM_QUIT.
        scrollIntentHook.stop()
        patchCache = PatchReuse()
        _state.update {
            it.copy(
                isActive = false,
                snipMode = false,
                excludeFromCaptureVerified = false,
                isScanning = false,
                translatedBlockCount = 0,
                statusText = "Cortina detenida · Pulsa Activar o Alt+Shift+T",
            )
        }
        stopRecording()

        scope.launch(Dispatchers.Swing) {
            languagePopup?.hidePopup()
            handleWindow?.hideHandle()
            clearOverlayBlocks()
            canvasWindow?.hideOverlay()
            snipTimer?.stop()
            listOfNotNull(canvasWindow, handleWindow).forEach { Win32OverlayBridge.setSnipVisible(it, false) }
        }
    }

    fun toggleCurtain() {
        if (_state.value.isActive) stopCurtain() else startCurtain()
    }

    fun centerCurtain() {
        val monitor = _state.value.selectedMonitor ?: return
        scope.launch(Dispatchers.Swing) {
            val targetY = CurtainGeometry.fractionToY(0.48f, monitor.logicalHeight.toFloat())
            updateCurtainYOnEdt(targetY)
        }
    }

    fun setDirection(direction: CurtainDirection) {
        updateConfig { it.copy(direction = direction) }
    }

    fun cycleDirection() {
        updateConfig { it.copy(direction = it.direction.next()) }
    }

    fun setLanguages(sourceLang: String, targetLang: String) {
        if (sourceLang == targetLang) return
        val changed = _state.value.config.sourceLang != sourceLang || _state.value.config.targetLang != targetLang
        if (changed) DesktopReadingLanguages.save(sourceLang, targetLang)
        updateConfig { it.copy(sourceLang = sourceLang, targetLang = targetLang) }
        if (changed && _state.value.isActive) {
            clearOverlayBlocks()
            scan(force = true)
        }
    }

    fun swapLanguages() {
        val cfg = _state.value.config
        setLanguages(cfg.targetLang, cfg.sourceLang)
    }

    fun setAutoScanEnabled(enabled: Boolean) {
        updateConfig { it.copy(autoScanEnabled = enabled) }
        if (enabled && _state.value.isActive) scan(force = true)
    }

    fun setMinimalLineOnly(enabled: Boolean) {
        updateConfig { it.copy(minimalLineOnly = enabled) }
        if (enabled) {
            scope.launch(Dispatchers.Swing) { languagePopup?.hidePopup() }
        }
    }

    fun setLineColor(argb: Int) {
        updateConfig { it.copy(lineColorArgb = argb) }
    }

    fun setLineThickness(thickness: LineThickness) {
        updateConfig { it.copy(lineThickness = thickness) }
    }

    fun updateToolbarIcons(transform: (ToolbarIconsConfig) -> ToolbarIconsConfig) {
        updateConfig { it.copy(toolbarIcons = transform(it.toolbarIcons)) }
    }

    /**
     * A scan the user asked for: the panel's "Escanear ya", the curtain's scan button or Alt+Shift+R. A forced one
     * also lets a provider stopped by a final failure (auth, quota, missing model) try again (L8 F2).
     */
    fun triggerScan(force: Boolean = true) {
        if (force) providers.retryStopped()
        scan(force)
    }

    /** Starts a new reading session (or, unforced, restarts the running session's capture loop). EDT. */
    private fun scan(force: Boolean) {
        if (!SwingUtilities.isEventDispatchThread()) { SwingUtilities.invokeLater { scan(force) }; return }
        val snap = _state.value
        if (!snap.isActive || snap.snipMode || !snap.excludeFromCaptureVerified || snap.selectedMonitor == null) return
        if (!force && session != null) { session?.captureFrames(); return }
        endSession()
        clearOverlayBlocks()
        val provider = providers.forSession(snap)
        // One native worker across epochs, but no screenshot retained in the controller after stop.
        val epochOcr = IncrementalOcr { frame, source -> nativeOcr.withLock { ocrEngine.recognizeFrame(frame,source) } }
        // Installed on the first scan of an active curtain; a rescan reuses the same hook.
        val epochScope = curtainEpochScope(scope, scrollIntentHook.start())
        val reading = DesktopReadingSession(epochScope,snap,{ _state.value },DesktopScreenCapture(),epochOcr,
            { ocrEngine.activeLanguage },patchCache,translations,provider,::isCurrent,::showScene,
            status = { scanning, result ->
                _state.update {
                    val warning = when {
                        result == null && !scanning -> "Error de OCR"
                        result == null -> it.statusText
                        snap.engineType == TranslationEngineType.DEEPL_API && snap.deepLApiKey.isBlank() ->
                            "Configura la clave de DeepL para traducir."
                        result.ocrBlocks == 0 -> "OCR sin texto reconocido"
                        result.candidates.isEmpty() -> "Comprueba el idioma de origen"
                        result.language.substringBefore('-') != snap.config.sourceLang ->
                            "OCR ${result.language} (falta ${snap.config.sourceLang})"
                        else -> "OCR ${result.ocrMs} ms · ${result.candidates.size} bloques de lectura"
                    }
                    it.copy(isScanning = scanning,lastOcrMs = result?.ocrMs ?: it.lastOcrMs,statusText = warning)
                }
                syncOverlayWindowsOnEdt()
            },
            captureFailed = {
                stopCurtain()
                _state.update { it.copy(statusText = "No se pudo capturar el monitor. Cortina detenida.") }
            })
        session = reading
        reading.captureFrames()
    }

    private fun isCurrent(reader: DesktopReadingSession): Boolean =
        reader === session && _state.value.canDisplay(reader.snapshot)

    private fun showScene(update: DisplayUpdate) {
        displayed = update
        val scene = update.scene
        canvasWindow?.showScene(scene,List(scene.patches.size) { 0 })
        val visible = update.visibleBlocks(installedView ?: _state.value.readingView())
        _state.update { it.copy(translatedBlockCount = visible) }
        update.publication?.let {
            ReadingLog.event("$it visible=$visible aligned=${scene.patches.size} ageMs=${(System.nanoTime()-update.scanStartNs)/1_000_000}")
        }
    }

    private fun endSession() {
        val previous = session
        session = null
        previous?.close()
    }

    private fun ensureOverlayWindows(monitor: MonitorInfo) {
        if (canvasWindow == null) {
            canvasWindow = DesktopCurtainCanvasWindow(monitor).also { window ->
                observeReadingPaint(window,{ displayed },{ installedView ?: _state.value.readingView() }) {
                    val reader = session
                    if (!isInstalledReadingPaintFresh(_state.value, reader)) {
                        reader?.coordinator?.deferDisplay()
                        clearOverlayBlocks()
                    }
                }
            }
        }
        if (handleWindow == null) {
            handleWindow = DesktopHandleWindow(
                initialMonitor = monitor,
                onDragCurtainY = { rawY -> updateCurtainYOnEdt(rawY) },
                onLanguageClick = { toggleLanguagePopupOnEdt() },
                onCycleDirection = { cycleDirection() },
                onForceScan = { triggerScan(force = true) },
                onToggleAutoScan = { setAutoScanEnabled(!_state.value.config.autoScanEnabled) },
                onToggleMinimalMode = { setMinimalLineOnly(!_state.value.config.minimalLineOnly) },
                onCloseCurtain = { stopCurtain() },
            )
        }
        if (languagePopup == null) {
            languagePopup = DesktopLanguagePopup(
                initialMonitor = monitor,
                onApply = { src, dst -> setLanguages(src, dst) },
                onDismiss = {},
            )
        }
    }

    private fun updateCurtainYOnEdt(rawLocalY: Float) {
        val monitor = _state.value.selectedMonitor ?: return
        val h = monitor.logicalHeight.toFloat()
        val clamped = CurtainGeometry.clampCurtainY(
            rawY = rawLocalY,
            screenHeightPx = h,
            minTopInsetPx = 22f,
            minBottomInsetPx = 44f,
        )
        curtainYLocal = clamped
        val fraction = CurtainGeometry.yToFraction(clamped, h)
        _state.update { it.copy(config = it.config.copy(curtainFraction = fraction)) }
        syncOverlayWindowsOnEdt()
    }

    private fun syncOverlayWindowsOnEdt() {
        val cur = _state.value
        val monitor = cur.selectedMonitor ?: return
        val cfg = cur.config
        val bandH = monitor.logicalHeight * cfg.bandHeightFraction
        installedView = ReadingView(curtainYLocal,monitor.logicalHeight.toFloat(),cfg.direction,bandH)
        session?.coordinator?.viewportChanged()

        canvasWindow?.updateCurtain(
            newCurtainY = curtainYLocal,
            newDirection = cfg.direction,
            newBandHeightPx = bandH,
            isMinimalLineOnly = cfg.minimalLineOnly,
            newLineColorArgb = cfg.lineColorArgb,
            newLineThickness = cfg.lineThickness,
        )
        handleWindow?.updateState(
            newConfig = cfg,
            newCurtainYLocal = curtainYLocal,
            scanning = cur.isScanning,
        )
    }

    private fun toggleLanguagePopupOnEdt() {
        if (_state.value.snipMode) return
        val popup = languagePopup ?: return
        val handle = handleWindow ?: return
        if (popup.isVisible) {
            popup.hidePopup()
        } else {
            val cfg = _state.value.config
            popup.showNear(handle.getAnchorScreenBounds(), cfg.sourceLang, cfg.targetLang)
        }
    }

    private fun clearOverlayBlocks() {
        if (!SwingUtilities.isEventDispatchThread()) { SwingUtilities.invokeLater { clearOverlayBlocks() }; return }
        displayed = null
        canvasWindow?.clearBlocks()
        _state.update { it.copy(translatedBlockCount = 0) }
    }

    private fun updateConfig(transform: (CurtainConfig) -> CurtainConfig) {
        _state.update { it.copy(config = transform(it.config)) }
        scope.launch(Dispatchers.Swing) {
            if (_state.value.isActive) {
                syncOverlayWindowsOnEdt()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // The encoder drains independently of the sampler and never calls Swing.
        val recording = synchronized(recordingLock) {
            recordingStart = null
            recordingSession
        }
        recording?.close()
        hotkeyManager.close()
        endSession()
        scrollIntentHook.close()
        scope.cancel()
        runBlocking { diskTranslations.flushAndClose() }
        runCatching { ocrEngine.close() }
        val disposeWindows = Runnable {
            recordingTimer.stop()
            runCatching { languagePopup?.dispose() }
            runCatching { handleWindow?.dispose() }
            runCatching { canvasWindow?.dispose() }
            runCatching { debugPanel?.close() }
        }
        if (SwingUtilities.isEventDispatchThread()) {
            disposeWindows.run()
        } else {
            runCatching { SwingUtilities.invokeLater(disposeWindows) }
        }
    }
}
