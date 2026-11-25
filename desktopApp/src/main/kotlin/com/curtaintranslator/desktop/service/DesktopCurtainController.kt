package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.CapturedFrame
import com.curtaintranslator.desktop.capture.DesktopScreenCapture
import com.curtaintranslator.desktop.capture.MonitorEnumerator
import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.capture.WindowsOcrEngine
import com.curtaintranslator.desktop.overlay.DesktopCurtainCanvasWindow
import com.curtaintranslator.desktop.overlay.DesktopHandleWindow
import com.curtaintranslator.desktop.overlay.DesktopLanguagePopup
import com.curtaintranslator.desktop.translation.DeepLTranslationProvider
import com.curtaintranslator.desktop.translation.DesktopLanguageHeuristic
import com.curtaintranslator.desktop.translation.FastWebTranslationProvider
import com.curtaintranslator.desktop.translation.OllamaTranslationProvider
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import com.curtaintranslator.desktop.win32.GlobalHotkeyManager
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import com.curtaintranslator.shared.diff.FrameDiffDetector
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.shared.model.ToolbarIconsConfig
import com.curtaintranslator.shared.model.TranslatedBlock
import com.curtaintranslator.shared.translation.CachedTranslationPipeline
import com.curtaintranslator.shared.translation.LanguageFilter
import com.curtaintranslator.shared.translation.TranslationCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.swing.Swing
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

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
    val excludeFromCaptureVerified: Boolean = false,
) {
    val selectedMonitor: MonitorInfo?
        get() = monitors.getOrNull(selectedMonitorIndex) ?: monitors.firstOrNull()
}

/**
 * Coordinates screen capture, native Windows OCR, `:shared` geometry/caching/filtering,
 * Win32 overlay windows (A/B/C), and global hotkeys on Windows 11.
 */
class DesktopCurtainController : Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val screenCapture = DesktopScreenCapture()
    private val ocrEngine = WindowsOcrEngine()

    @Volatile
    private var activeCache = TranslationCache(maxEntries = 1200)
    private val cacheReadWriteLock = Any()
    private val fastWebProvider = FastWebTranslationProvider()
    private val ollamaProvider = OllamaTranslationProvider(
        modelNameProvider = { _state.value.selectedOllamaModel },
    )
    private val deepLProvider = DeepLTranslationProvider(
        apiKeyProvider = { _state.value.deepLApiKey },
    )

    private val _state = MutableStateFlow(DesktopCurtainState())
    val state: StateFlow<DesktopCurtainState> = _state.asStateFlow()

    private var canvasWindow: DesktopCurtainCanvasWindow? = null
    private var handleWindow: DesktopHandleWindow? = null
    private var languagePopup: DesktopLanguagePopup? = null

    private val autoScanJob = AtomicReference<Job?>(null)
    private val scanJob = AtomicReference<Job?>(null)
    private val scanEpoch = AtomicInteger(0)
    private val runningEpoch = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    @Volatile
    private var lastSignature: IntArray? = null

    @Volatile
    private var lastPublishedBlocks: List<TranslatedBlock> = emptyList()

    private var curtainYLocal: Float = 500f

    private val hotkeyManager = GlobalHotkeyManager { action ->
        scope.launch(Dispatchers.Swing) {
            handleGlobalHotkey(action)
        }
    }

    init {
        refreshMonitors()
        refreshOllamaModelsAsync()
        hotkeyManager.start()
    }

    fun refreshMonitors() {
        val list = MonitorEnumerator.listMonitors()
        val primaryIdx = list.indexOfFirst { it.isPrimary }.coerceAtLeast(0)
        _state.update { cur ->
            val nextIdx = if (cur.monitors.isEmpty()) primaryIdx else cur.selectedMonitorIndex.coerceIn(0, (list.size - 1).coerceAtLeast(0))
            cur.copy(monitors = list, selectedMonitorIndex = nextIdx)
        }
        val monitor = _state.value.selectedMonitor ?: return
        curtainYLocal = CurtainGeometry.fractionToY(_state.value.config.curtainFraction, monitor.logicalHeight.toFloat())
    }

    fun refreshOllamaModelsAsync() {
        scope.launch(Dispatchers.IO) {
            val discovered = OllamaTranslationProvider.listInstalledModels()
            _state.update { cur ->
                val preferred = cur.selectedOllamaModel.takeIf { it in discovered }
                    ?: discovered.firstOrNull { it.startsWith("qwen3.5:9b") && !it.contains("ctx") }
                    ?: discovered.firstOrNull { !it.contains("ctx") }
                    ?: discovered.firstOrNull()
                    ?: ""
                cur.copy(
                    ollamaModels = discovered,
                    selectedOllamaModel = preferred,
                )
            }
        }
    }

    fun selectMonitor(index: Int) {
        val monitors = _state.value.monitors
        if (index !in monitors.indices) return
        val wasActive = _state.value.isActive
        _state.update { it.copy(selectedMonitorIndex = index) }
        val monitor = monitors[index]
        curtainYLocal = CurtainGeometry.fractionToY(_state.value.config.curtainFraction, monitor.logicalHeight.toFloat())

        if (wasActive) {
            scope.launch(Dispatchers.Swing) {
                languagePopup?.hidePopup()
                canvasWindow?.attachToMonitor(monitor)
                handleWindow?.attachToMonitor(monitor)
                languagePopup?.attachToMonitor(monitor)
                clearOverlayBlocks()
                syncOverlayWindowsOnEdt()
                triggerScan(force = true)
            }
        }
    }

    fun setEngineType(engine: TranslationEngineType) {
        if (_state.value.engineType == engine) return
        _state.update { it.copy(engineType = engine) }
        resetCacheAndRescan(rescan = _state.value.isActive && (engine != TranslationEngineType.DEEPL_API || _state.value.deepLApiKey.isNotBlank()))
    }

    fun setSelectedOllamaModel(model: String) {
        if (model.startsWith("(")) return
        if (_state.value.selectedOllamaModel == model) return
        _state.update { it.copy(selectedOllamaModel = model) }
        if (_state.value.isActive && _state.value.engineType == TranslationEngineType.OLLAMA_LOCAL) {
            resetCacheAndRescan(rescan = true)
        }
    }

    fun setDeepLApiKey(key: String) {
        val trimmed = key.trim()
        val changed = _state.value.deepLApiKey != trimmed
        _state.update { it.copy(deepLApiKey = trimmed) }
        if (changed) {
            synchronized(cacheReadWriteLock) {
                activeCache = TranslationCache(maxEntries = 1200)
            }
        }
    }

    private fun resetCacheAndRescan(rescan: Boolean) {
        scanEpoch.incrementAndGet()
        runningEpoch.set(0)
        scanJob.getAndSet(null)?.cancel()
        synchronized(cacheReadWriteLock) {
            activeCache = TranslationCache(maxEntries = 1200)
        }
        if (rescan) {
            triggerScan(force = true)
        }
    }

    fun startCurtain() {
        val monitor = _state.value.selectedMonitor ?: run {
            refreshMonitors()
            _state.value.selectedMonitor ?: return
        }

        scope.launch(Dispatchers.Swing) {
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
            val excludedOk = canvasWindow?.let { Win32OverlayBridge.excludeFromCapture(it) } ?: false
            _state.update { it.copy(excludeFromCaptureVerified = excludedOk) }

            syncOverlayWindowsOnEdt()
            restartAutoScanLoop()
            triggerScan(force = true)
        }
    }

    fun stopCurtain() {
        scanEpoch.incrementAndGet()
        runningEpoch.set(0)
        autoScanJob.getAndSet(null)?.cancel()
        scanJob.getAndSet(null)?.cancel()
        lastSignature = null
        lastPublishedBlocks = emptyList()
        _state.update {
            it.copy(
                isActive = false,
                isScanning = false,
                translatedBlockCount = 0,
                statusText = "Cortina detenida · Pulsa Activar o Alt+Shift+T",
            )
        }

        scope.launch(Dispatchers.Swing) {
            languagePopup?.hidePopup()
            handleWindow?.hideHandle()
            canvasWindow?.clearBlocks()
            canvasWindow?.hideOverlay()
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
        updateConfig { it.copy(sourceLang = sourceLang, targetLang = targetLang) }
        if (changed && _state.value.isActive) {
            scope.launch(Dispatchers.IO) {
                ocrEngine.setLanguageHint(sourceLang)
            }
            clearOverlayBlocks()
            triggerScan(force = true)
        }
    }

    fun swapLanguages() {
        val cfg = _state.value.config
        setLanguages(cfg.targetLang, cfg.sourceLang)
    }

    fun setAutoScanEnabled(enabled: Boolean) {
        updateConfig { it.copy(autoScanEnabled = enabled) }
        if (_state.value.isActive) {
            if (enabled) restartAutoScanLoop() else {
                autoScanJob.getAndSet(null)?.cancel()
            }
        }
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

    fun triggerScan(force: Boolean = true) {
        if (!_state.value.isActive) return
        val monitor = _state.value.selectedMonitor ?: return

        val epoch: Int = if (force) {
            val next = scanEpoch.incrementAndGet()
            runningEpoch.set(next)
            lastSignature = null
            scanJob.getAndSet(null)?.cancel()
            next
        } else {
            if (runningEpoch.get() != 0) return
            val next = scanEpoch.incrementAndGet()
            if (!runningEpoch.compareAndSet(0, next)) return
            next
        }

        val launched = scope.launch {
            try {
                performScanPipeline(monitor, epoch, force)
            } catch (_: CancellationException) {
                // Superseded by newer manual scan or stop
            } catch (t: Throwable) {
                if (scanEpoch.get() == epoch) {
                    _state.update {
                        it.copy(
                            isScanning = false,
                            statusText = "Error al escanear: ${t.message ?: t.javaClass.simpleName}",
                        )
                    }
                }
            } finally {
                // Only clear runningEpoch if we are still the latest active scan (never clobber a replacement scan!)
                if (runningEpoch.compareAndSet(epoch, 0)) {
                    _state.update { it.copy(isScanning = false) }
                }
                withContext(Dispatchers.Swing) {
                    syncOverlayWindowsOnEdt()
                }
            }
        }
        scanJob.set(launched)
    }

    private suspend fun performScanPipeline(monitor: MonitorInfo, epoch: Int, force: Boolean) {
        _state.update { it.copy(isScanning = true) }
        withContext(Dispatchers.Swing) { syncOverlayWindowsOnEdt() }

        val frame: CapturedFrame = withContext(Dispatchers.IO) {
            screenCapture.captureMonitor(monitor)
        }
        if (epoch != scanEpoch.get() || !_state.value.isActive) return

        val sig = screenCapture.computeScreenSignature(frame)
        if (!force && !screenCapture.hasScreenChanged(lastSignature, sig)) {
            _state.update { it.copy(isScanning = false) }
            return
        }
        lastSignature = sig

        val ocrResult = ocrEngine.recognizeFrame(frame)
        if (epoch != scanEpoch.get() || !_state.value.isActive) return

        val cfg = _state.value.config
        val filteredBlocks = ocrResult.blocks.filter { block ->
            val trimmed = block.text.trim()
            if (trimmed.length < 2 || !trimmed.any { it.isLetter() }) return@filter false
            val detected = DesktopLanguageHeuristic.detect(trimmed)
            LanguageFilter.shouldTranslate(
                detectedLang = detected.languageCode,
                confidence = detected.confidence,
                sourceLang = cfg.sourceLang,
                targetLang = cfg.targetLang,
                sampleText = trimmed,
            )
        }

        val candidates = filteredBlocks.map { it.bounds to it.text }
        if (!force && !FrameDiffDetector.hasSignificantChange(lastPublishedBlocks, candidates)) {
            _state.update { it.copy(isScanning = false, lastOcrMs = ocrResult.ocrLatencyMs) }
            return
        }

        val translateStartNs = System.nanoTime()
        val cacheSnapshot = activeCache
        val translatedMap = translateWithSnapshotCache(
            cache = cacheSnapshot,
            texts = filteredBlocks.map { it.text },
            sourceLang = cfg.sourceLang,
            targetLang = cfg.targetLang,
        )
        val translateMs = (System.nanoTime() - translateStartNs) / 1_000_000L

        if (epoch != scanEpoch.get() || !_state.value.isActive) return

        val built = ArrayList<TranslatedBlock>(filteredBlocks.size)
        for ((idx, block) in filteredBlocks.withIndex()) {
            val translatedText = translatedMap[block.text]?.trim().orEmpty()
            if (translatedText.isEmpty() || translatedText.equals(block.text.trim(), ignoreCase = true)) {
                continue
            }
            val style = screenCapture.sampleStyle(frame, block.bounds, block.averageLineHeightPx)
            built.add(
                TranslatedBlock(
                    id = "blk-$idx-${block.bounds.left.toInt()}-${block.bounds.top.toInt()}",
                    bounds = block.bounds,
                    originalText = block.text,
                    translatedText = translatedText,
                    backgroundColorArgb = style.backgroundColorArgb,
                    textColorArgb = style.textColorArgb,
                    estimatedLineCount = block.lineCount,
                    averageLineHeightPx = block.averageLineHeightPx,
                    isBold = style.isBold,
                ),
            )
        }

        val translationFailed = filteredBlocks.isNotEmpty() && built.isEmpty()
        if (translationFailed) {
            // Allow automatic retry on next scan cycle rather than staying stuck on 0 blocks
            lastSignature = null
        }

        lastPublishedBlocks = built
        withContext(Dispatchers.Swing) {
            if (epoch == scanEpoch.get() && _state.value.isActive) {
                canvasWindow?.setTranslatedBlocks(built)
                handleWindow?.let { Win32OverlayBridge.raiseTopmost(it) }
                val summary = if (translationFailed) {
                    "Aviso: ${filteredBlocks.size} bloques detectados sin traducción (revisa red/motor) · OCR ${ocrResult.ocrLatencyMs} ms"
                } else {
                    "Traducidos ${built.size} bloques · OCR ${ocrResult.ocrLatencyMs} ms · Trad ${translateMs} ms"
                }
                _state.update {
                    it.copy(
                        isScanning = false,
                        lastOcrMs = ocrResult.ocrLatencyMs,
                        lastTranslateMs = translateMs,
                        translatedBlockCount = built.size,
                        statusText = summary,
                    )
                }
                syncOverlayWindowsOnEdt()
            }
        }
    }

    private fun restartAutoScanLoop() {
        autoScanJob.getAndSet(null)?.cancel()
        if (!_state.value.config.autoScanEnabled) return

        val loop = scope.launch {
            while (isActive && _state.value.isActive && _state.value.config.autoScanEnabled) {
                delay(220L)
                if (runningEpoch.get() != 0) continue
                val monitor = _state.value.selectedMonitor ?: continue
                val probe = runCatching {
                    withContext(Dispatchers.IO) { screenCapture.captureMonitor(monitor) }
                }.getOrNull() ?: continue

                val sig = screenCapture.computeScreenSignature(probe)
                if (screenCapture.hasScreenChanged(lastSignature, sig)) {
                    // Brief scroll-settle debounce so wheel scrolling stops before OCR fires
                    delay(120L)
                    if (isActive && _state.value.isActive && _state.value.config.autoScanEnabled) {
                        triggerScan(force = false)
                    }
                }
            }
        }
        autoScanJob.set(loop)
    }

    /**
     * Looks up cached translations under a short lock, runs network/LLM provider I/O completely
     * lock-free so engine switches never stall, and commits only real non-empty translations back.
     */
    private suspend fun translateWithSnapshotCache(
        cache: TranslationCache,
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
    ): Map<String, String> {
        if (texts.isEmpty()) return emptyMap()
        if (sourceLang == targetLang) return texts.associateWith { it }

        val hits = LinkedHashMap<String, String>(texts.size)
        val misses = mutableListOf<String>()
        synchronized(cacheReadWriteLock) {
            for (raw in texts) {
                val cached = cache.get(sourceLang, targetLang, raw)
                if (cached != null) {
                    hits[raw] = cached
                } else {
                    misses.add(raw)
                }
            }
        }
        if (misses.isEmpty()) return hits

        val provider = when (_state.value.engineType) {
            TranslationEngineType.FAST_WEB -> fastWebProvider
            TranslationEngineType.OLLAMA_LOCAL -> ollamaProvider
            TranslationEngineType.DEEPL_API -> deepLProvider
        }
        // Run provider + dedupe through :shared's CachedTranslationPipeline using a scratch cache (lock-free!)
        val scratchCache = TranslationCache(maxEntries = misses.size.coerceAtLeast(16))
        val freshlyTranslated = CachedTranslationPipeline(provider, scratchCache)
            .translateAll(misses, sourceLang, targetLang)

        synchronized(cacheReadWriteLock) {
            for ((raw, translated) in freshlyTranslated) {
                hits[raw] = translated
                // Only promote genuine cache entries written into scratchCache (never transient fallbacks)
                if (scratchCache.get(sourceLang, targetLang, raw) != null) {
                    cache.put(sourceLang, targetLang, raw, translated)
                }
            }
        }
        return hits
    }

    private fun ensureOverlayWindows(monitor: MonitorInfo) {
        if (canvasWindow == null) {
            canvasWindow = DesktopCurtainCanvasWindow(monitor)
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
        lastPublishedBlocks = emptyList()
        lastSignature = null
        scope.launch(Dispatchers.Swing) {
            canvasWindow?.clearBlocks()
        }
    }

    private fun updateConfig(transform: (CurtainConfig) -> CurtainConfig) {
        _state.update { it.copy(config = transform(it.config)) }
        scope.launch(Dispatchers.Swing) {
            if (_state.value.isActive) {
                syncOverlayWindowsOnEdt()
            }
        }
    }

    private fun handleGlobalHotkey(action: GlobalHotkeyAction) {
        when (action) {
            GlobalHotkeyAction.TOGGLE_CURTAIN -> toggleCurtain()
            GlobalHotkeyAction.INVERT_DIRECTION -> if (_state.value.isActive) cycleDirection()
            GlobalHotkeyAction.TOGGLE_MINIMAL_LINE -> if (_state.value.isActive) setMinimalLineOnly(!_state.value.config.minimalLineOnly)
            GlobalHotkeyAction.FORCE_RESCAN -> if (_state.value.isActive) triggerScan(force = true)
            GlobalHotkeyAction.CENTER_CURTAIN -> if (_state.value.isActive) centerCurtain()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        hotkeyManager.close()
        autoScanJob.getAndSet(null)?.cancel()
        scanJob.getAndSet(null)?.cancel()
        scope.cancel()
        runCatching { ocrEngine.close() }
        val disposeWindows = Runnable {
            runCatching { languagePopup?.dispose() }
            runCatching { handleWindow?.dispose() }
            runCatching { canvasWindow?.dispose() }
        }
        if (SwingUtilities.isEventDispatchThread()) {
            disposeWindows.run()
        } else {
            runCatching { SwingUtilities.invokeLater(disposeWindows) }
        }
    }
}
