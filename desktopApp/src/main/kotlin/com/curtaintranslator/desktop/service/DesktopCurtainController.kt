package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.IncrementalOcr
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import com.curtaintranslator.desktop.capture.OcrTextBlock
import com.curtaintranslator.desktop.overlay.PatchReuse
import com.curtaintranslator.desktop.overlay.ReadingPatch
import com.curtaintranslator.desktop.capture.Probe
import com.curtaintranslator.desktop.capture.ReadingScene
import com.curtaintranslator.desktop.overlay.ReadingPatchBuilder
import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.desktop.capture.DesktopScreenCapture
import com.curtaintranslator.desktop.capture.MonitorEnumerator
import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.capture.WindowsOcrEngine
import com.curtaintranslator.desktop.overlay.DesktopCurtainCanvasWindow
import com.curtaintranslator.desktop.overlay.DesktopHandleWindow
import com.curtaintranslator.desktop.overlay.DesktopLanguagePopup
import com.curtaintranslator.desktop.translation.DeepLTranslationProvider
import com.curtaintranslator.desktop.translation.DesktopLanguageHeuristic
import com.curtaintranslator.desktop.translation.FormLabels
import com.curtaintranslator.desktop.translation.FastWebTranslationProvider
import com.curtaintranslator.desktop.translation.OllamaTranslationProvider
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.win32.GlobalHotkeyAction
import com.curtaintranslator.desktop.win32.GlobalHotkeyManager
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.shared.model.ToolbarIconsConfig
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

/** One request in flight. Preview only committed values while the next group waits for I/O. */
internal suspend fun <T> loadWhileShowingPreview(load: suspend () -> T, preview: suspend () -> Unit): T =
    coroutineScope {
        val request = async(Dispatchers.IO) { load() }
        preview()
        request.await()
    }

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
    @Volatile private var patchCache = PatchReuse()
    private val screenCapture = DesktopScreenCapture()
    private val ocrEngine = WindowsOcrEngine()
    @Volatile private var incrementalOcr = IncrementalOcr(ocrEngine::recognizeFrame)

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

    private val _state = MutableStateFlow(DesktopCurtainState(config = DesktopReadingLanguages.load()))
    val state: StateFlow<DesktopCurtainState> = _state.asStateFlow()

    private var canvasWindow: DesktopCurtainCanvasWindow? = null
    private var handleWindow: DesktopHandleWindow? = null
    private var languagePopup: DesktopLanguagePopup? = null

    private val autoScanJob = AtomicReference<Job?>(null)
    private val scanJob = AtomicReference<Job?>(null)
    private val scanEpoch = AtomicInteger(0)
    private val runningEpoch = AtomicInteger(0)
    private val closed = AtomicBoolean(false)

    private data class ScanStamp(val signature: IntArray, val capturedNs: Long, val retryMs: Long = 0)
    @Volatile private var lastScan: ScanStamp? = null
    @Volatile private var displayScene: ReadingScene? = null
    @Volatile private var latestProbe: Probe? = null

    private suspend fun capture(monitor: MonitorInfo): Probe = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        Probe(screenCapture.captureMonitor(monitor), start)
    }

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

    private var snipTimer: javax.swing.Timer? = null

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
            synchronized(this) {
                _state.update { it.copy(snipMode = true, isScanning = false, excludeFromCaptureVerified = false) }
                scanEpoch.incrementAndGet()
                runningEpoch.set(0)
                autoScanJob.getAndSet(null)?.cancel()
                scanJob.getAndSet(null)?.cancel()
            }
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
            restartAutoScanLoop()
            triggerScan(force = true)
        }
    }

    fun startCurtain() {
        val monitor = _state.value.selectedMonitor ?: run {
            refreshMonitors()
            _state.value.selectedMonitor ?: return
        }

        scope.launch(Dispatchers.Swing) {
            if (_state.value.isActive) return@launch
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
            restartAutoScanLoop()
            triggerScan(force = true)
        }
    }

    fun stopCurtain() {
        scanEpoch.incrementAndGet()
        runningEpoch.set(0)
        autoScanJob.getAndSet(null)?.cancel()
        scanJob.getAndSet(null)?.cancel()
        lastScan = null
        displayScene = null
        latestProbe = null
        patchCache = PatchReuse()
        incrementalOcr = IncrementalOcr(ocrEngine::recognizeFrame)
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

        scope.launch(Dispatchers.Swing) {
            languagePopup?.hidePopup()
            handleWindow?.hideHandle()
            canvasWindow?.clearBlocks()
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

    fun triggerScan(force: Boolean = true) = startScan(force, null)

    @Synchronized
    private fun startScan(force: Boolean, probe: Probe?) {
        if (!_state.value.isActive || _state.value.snipMode) return
        val monitor = _state.value.selectedMonitor ?: return

        val epoch: Int = if (force) {
            val next = scanEpoch.incrementAndGet()
            runningEpoch.set(next)
            lastScan = null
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
                performScanPipeline(monitor, epoch, probe)
            } catch (_: CancellationException) {
                // Superseded by newer manual scan or stop
            } catch (t: Exception) {
                ReadingLog.error("scan_$epoch", t)
                if (scanEpoch.get() == epoch) {
                    if (probe != null) lastScan = ScanStamp(screenCapture.computeScreenSignature(probe.frame), System.nanoTime(), 2000)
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

    private suspend fun performScanPipeline(monitor: MonitorInfo, epoch: Int, probe: Probe?) {
        _state.update { it.copy(isScanning = true) }
        withContext(Dispatchers.Swing) { syncOverlayWindowsOnEdt() }
        val anchor = probe ?: capture(monitor)
        val frame = anchor.frame
        if (frame.monitor.id != monitor.id || epoch != scanEpoch.get() || !_state.value.isActive) return
        val cfg = _state.value.config
        val sig = screenCapture.computeScreenSignature(frame)
        val ocrStart = System.nanoTime()
        val ocrResult = incrementalOcr.scan(frame, cfg.sourceLang, force = probe == null)
        if (epoch != scanEpoch.get() || !_state.value.isActive) return
        val ocrWallMs = (System.nanoTime() - ocrStart) / 1_000_000

        val colorBlocks = ocrResult.blocks.flatMap { ReadingPatchBuilder.separateInks(frame.image, it, frame.captureToLogicalX, frame.captureToLogicalY) }
        val localLabels = FormLabels.resolve(colorBlocks, cfg.sourceLang, cfg.targetLang)
        val filteredBlocks = colorBlocks.filter { block ->
            if (block in localLabels) return@filter true
            val trimmed = block.text.trim()
            if (!LanguageFilter.hasTranslatableText(trimmed, cfg.sourceLang)) return@filter false
            val detected = DesktopLanguageHeuristic.detect(trimmed)
            LanguageFilter.shouldTranslate(
                detectedLang = detected.languageCode,
                confidence = detected.confidence,
                sourceLang = cfg.sourceLang,
                targetLang = cfg.targetLang,
                sampleText = trimmed,
            )
        }

        // Assemble cached paragraphs independently of new/slow provider requests. Reuse their sprites at final publication.
        val renderContext = "${cfg.sourceLang}:${cfg.targetLang}:${_state.value.engineType}:${_state.value.selectedOllamaModel}"
        val reuse = patchCache
        val previousHits = reuse.hits.get()
        val rejects = mutableMapOf<String, Int>()
        val prepared = HashMap<OcrTextBlock, ReadingPatch?>()
        fun prepare(values: Map<String, String>): List<ReadingPatch> = filteredBlocks.mapNotNull { block ->
            val translated = localLabels[block] ?: values[block.text] ?: return@mapNotNull null
            if (translated.trim().equals(block.text.trim(), ignoreCase = true)) return@mapNotNull null
            if (!prepared.containsKey(block)) prepared[block] = ReadingPatchBuilder.build(
                frame.image, block, translated, frame.captureToLogicalX, frame.captureToLogicalY, reuse, controlLabel = block in localLabels) { why -> rejects[why] = (rejects[why] ?: 0) + 1 }
            prepared[block]
        }

        // Preview and provider work may overlap: measure each independently.
        var previewNs = 0L
        val height = monitor.logicalHeight.toFloat()
        val clip = CurtainGeometry.computeTranslatedClip(cfg.curtainFraction*height, height, cfg.direction, height*cfg.bandHeightFraction)
        val engineTexts = filteredBlocks.filterNot { it in localLabels }.sortedBy { !CurtainGeometry.intersectsClip(it.bounds, clip) }
        var previewCount = 0
        val batch = translateWithSnapshotCache(
            cache = activeCache, texts = engineTexts.map { it.text },
            sourceLang = cfg.sourceLang, targetLang = cfg.targetLang,
        ) { hits ->
            val start = System.nanoTime()
            val patches = prepare(hits)
            if (patches.size > previewCount) {
                previewCount = patches.size
                publishScene(ReadingScene(anchor, patches, renderContext).keepingVerified(displayScene), epoch) { safe ->
                    ReadingLog.event("event=partial_preview id=$epoch aligned=${safe.count { it != null }} ageMs=${(System.nanoTime()-anchor.timeNs)/1_000_000}")
                }
            }
            previewNs += System.nanoTime() - start
        }
        val translateMs = batch.providerMs
        if (epoch != scanEpoch.get() || !_state.value.isActive) return

        val layoutStart = System.nanoTime()
        val patches = prepare(batch.values)
        val unchanged = filteredBlocks.count { (localLabels[it] ?: batch.values[it.text])?.trim()?.equals(it.text.trim(), ignoreCase = true) == true }
        val protected = prepared.values.count { it == null }
        val layoutMs = (System.nanoTime() - layoutStart) / 1_000_000
        publishScene(ReadingScene(anchor, patches, renderContext).keepingVerified(displayScene), epoch) { safe ->
            val previous = lastScan
            val retryMs = if (batch.missing == 0 && ocrResult.blocks.isNotEmpty()) 0L else if (previous != null &&
                !screenCapture.hasScreenChanged(previous.signature, sig)) (previous.retryMs * 2).coerceIn(1000, 15000) else 1000L
            lastScan = ScanStamp(sig, System.nanoTime(), retryMs)
            val langNote = if (ocrEngine.activeLanguage.substringBefore('-') != cfg.sourceLang)
                " · OCR ${ocrEngine.activeLanguage} (falta ${cfg.sourceLang})" else ""
            val missingNote = if (batch.missing > 0) " · ${batch.missing} pendientes del motor" else ""
            val protectedNote = if (protected > 0) " · $protected sobre imagen sin pintar" else ""
            val shown = checkNotNull(displayScene)
            val current = _state.value.config
            val currentClip = CurtainGeometry.computeTranslatedClip(curtainYLocal, height, current.direction, height*current.bandHeightFraction)
            val visible = safe.indices.count { i ->
                val dy = safe[i] ?: return@count false
                val box = shown.patches[i].box
                (box.y + dy) * frame.captureToLogicalY < currentClip.bottomPx &&
                    (box.y + box.height + dy) * frame.captureToLogicalY > currentClip.topPx
            }
            val hint = when {
                visible > 0 -> ""
                safe.any { it != null } -> " · Mueve la cortina para verlos"
                ocrResult.blocks.isEmpty() -> " · OCR sin texto reconocido"
                filteredBlocks.isEmpty() && ocrResult.blocks.isNotEmpty() -> " · Comprueba el idioma de origen"
                else -> ""
            }
            val summary = "$visible visibles al escanear · ${cfg.sourceLang.uppercase()} → ${cfg.targetLang.uppercase()} · OCR ${ocrResult.ocrLatencyMs} ms · Trad ${translateMs} ms$langNote$missingNote$protectedNote$hint"
            _state.update { it.copy(isScanning = false, lastOcrMs = ocrResult.ocrLatencyMs,
                lastTranslateMs = translateMs, translatedBlockCount = visible, statusText = summary) }
            ReadingLog.event("event=scan id=$epoch pair=${cfg.sourceLang}-${cfg.targetLang} engine=${_state.value.engineType} " +
                "ocrLang=${ocrEngine.activeLanguage} ocrBlocks=${ocrResult.blocks.size} colorParts=${colorBlocks.size} eligible=${filteredBlocks.size} " +
                "localLabels=${localLabels.size} cacheHits=${batch.hits} missing=${batch.missing} unchanged=$unchanged artwork=$protected " +
                "visible=$visible noPaper=${rejects["paper"] ?: 0} noInk=${rejects["ink"] ?: 0} mixedInk=${rejects["mixedInk"] ?: 0} " +
                "renderHits=${reuse.hits.get() - previousHits} bold=${patches.count { it.font.isBold }} condensed=${patches.count { it.minWidthScale < 0.65 }} " +
                "prepared=${patches.size} retained=${safe.size-patches.size} aligned=${safe.count { it != null }} retryMs=$retryMs " +
                "captureMs=${anchor.captureMs} ocrMs=$ocrWallMs ocrMode=${ocrResult.mode} providerMs=$translateMs layoutMs=$layoutMs " +
                "previewMs=${previewNs / 1_000_000} ageMs=${(System.nanoTime() - anchor.timeNs) / 1_000_000}")
            syncOverlayWindowsOnEdt()
        }
    }

    /** Validate against a recent frame before the first paint, not one repaint later. */
    private suspend fun publishScene(scene: ReadingScene, epoch: Int, published: (List<Int?>) -> Unit) {
        val anchor = scene.anchor
        val monitor = anchor.frame.monitor
        if (epoch != scanEpoch.get() || !_state.value.isActive) return
        var check = latestProbe?.takeIf { it.timeNs >= anchor.timeNs && it.frame.monitor.id == monitor.id &&
            System.nanoTime() - it.timeNs < 150_000_000 } ?: capture(monitor)
        // A probe can overtake layout even on a completely static page. Retry once. If still
        // overtaken, recheck just the proposed rectangles, not another full scroll search on Swing.
        repeat(2) { attempt ->
            val positions = scene.positions(check)
            val newer = withContext(Dispatchers.Swing) {
                if (epoch != scanEpoch.get() || !_state.value.isActive || _state.value.selectedMonitor?.id != monitor.id)
                    return@withContext null
                val latest = latestProbe?.takeIf { it.timeNs > check.timeNs && _state.value.config.autoScanEnabled }
                if (attempt == 0 && latest != null) return@withContext latest
                val safe = if (latest == null) positions else scene.verifyOffsets(latest, positions)
                displayScene = scene
                canvasWindow?.showScene(scene, safe)
                published(safe)
                null
            } ?: return
            check = newer
        }
    }

    private fun restartAutoScanLoop() {
        autoScanJob.getAndSet(null)?.cancel()
        if (!_state.value.config.autoScanEnabled || _state.value.snipMode) return
        val loop = scope.launch {
            var reportAt = System.nanoTime()
            var nextExactCheck = reportAt
            var probes = 0
            var hidden = 0
            var moved = 0
            while (isActive && _state.value.isActive && _state.value.config.autoScanEnabled) {
                delay(45)
                val monitor = _state.value.selectedMonitor ?: continue
                try {
                    val probe = capture(monitor)
                    if (monitor.id != _state.value.selectedMonitor?.id) continue
                    latestProbe = probe
                    var displaced = false
                    val scene = displayScene
                    if (scene != null && probe.timeNs >= scene.anchor.timeNs) {
                        val positions = scene.positions(probe)
                        displaced = positions.any { it != 0 }
                        hidden += positions.count { it == null }
                        moved += positions.count { it != null && it != 0 }
                        withContext(Dispatchers.Swing) { canvasWindow?.track(scene, positions) }
                    }
                    probes++
                    val now = System.nanoTime()
                    if (now - reportAt >= 5_000_000_000L) {
                        ReadingLog.event("event=tracking probes=$probes hiddenSamples=$hidden movedSamples=$moved windowMs=${(now - reportAt)/1_000_000}")
                        reportAt = now; probes = 0; hidden = 0; moved = 0
                    }
                    if (runningEpoch.get() != 0) continue
                    val last = lastScan
                    val sig = screenCapture.computeScreenSignature(probe.frame)
                    val exactCheck = now >= nextExactCheck && last != null && scene != null && last.retryMs == 0L &&
                        now - last.capturedNs >= 900_000_000L
                    if (exactCheck) nextExactCheck = now + 900_000_000L
                    if (last == null || (displaced && scene === displayScene && last.retryMs == 0L &&
                            now - last.capturedNs >= 100_000_000L) || screenCapture.hasScreenChanged(last.signature, sig) ||
                        (last.retryMs > 0 && now - last.capturedNs >= last.retryMs * 1_000_000) ||
                        // Sparse signatures can miss small edits on an otherwise static page.
                        (exactCheck &&
                            screenCapture.hasPixelChanges(scene.anchor.frame, probe.frame))) startScan(false, probe)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ReadingLog.error("tracking", e)
                    withContext(Dispatchers.Swing) { canvasWindow?.clearBlocks(); displayScene = null; lastScan = null }
                    delay(1000)
                }
            }
        }
        autoScanJob.set(loop)
    }

    private data class Batch(val values: Map<String, String>, val hits: Int, val missing: Int, val providerMs: Long = 0)

    /**
     * Looks up cached translations under a short lock, runs network/LLM provider I/O completely
     * lock-free so engine switches never stall, and commits only real non-empty translations back.
     */
    private suspend fun translateWithSnapshotCache(
        cache: TranslationCache,
        texts: List<String>,
        sourceLang: String,
        targetLang: String,
        onPartialHits: suspend (Map<String, String>) -> Unit,
    ): Batch {
        if (texts.isEmpty()) return Batch(emptyMap(), 0, 0)
        if (sourceLang == targetLang) return Batch(texts.associateWith { it }, 0, 0)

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
        val hitCount = texts.size - misses.size
        if (misses.isEmpty()) return Batch(hits, hitCount, 0)


        val provider = when (_state.value.engineType) {
            TranslationEngineType.FAST_WEB -> fastWebProvider
            TranslationEngineType.OLLAMA_LOCAL -> ollamaProvider
            TranslationEngineType.DEEPL_API -> deepLProvider
        }
        // Run provider + dedupe through :shared's CachedTranslationPipeline using a scratch cache (lock-free!)
        val scratchCache = TranslationCache(maxEntries = misses.size.coerceAtLeast(16))
        val pipeline = CachedTranslationPipeline(provider, scratchCache)
        // Match the provider's normal batch size. Paint the visible side first while the next batch runs.
        val groups = when (provider) {
            fastWebProvider -> FastWebTranslationProvider.partitionIntoBatches(misses.distinct())
            deepLProvider -> misses.distinct().chunked(40)
            else -> misses.distinct().chunked(12)
        }
        var providerNs = 0L
        for (group in groups) {
            val (translated, elapsed) = loadWhileShowingPreview({
                val start = System.nanoTime()
                pipeline.translateAll(group, sourceLang, targetLang) to (System.nanoTime() - start)
            }) { onPartialHits(hits) }
            providerNs += elapsed
            synchronized(cacheReadWriteLock) {
                for ((raw, value) in translated) {
                    if (scratchCache.get(sourceLang, targetLang, raw) != null) {
                        hits[raw] = value
                        cache.put(sourceLang, targetLang, raw, value)
                    }
                }
            }
        }
        return Batch(hits, hitCount, texts.count { it !in hits }, providerNs / 1_000_000)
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
        incrementalOcr = IncrementalOcr(ocrEngine::recognizeFrame)
        displayScene = null
        latestProbe = null
        lastScan = null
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
            GlobalHotkeyAction.CAPTURE_MODE -> toggleCaptureMode()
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
