package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.overlay.PatchReuse
import com.curtaintranslator.desktop.overlay.ReadingPatchBuilder
import com.curtaintranslator.desktop.translation.DesktopLanguageHeuristic
import com.curtaintranslator.desktop.translation.FormLabels
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.shared.translation.LanguageFilter
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.swing.Swing

internal fun DesktopCurtainState.route() = TranslationRoute(config.sourceLang, config.targetLang, engineType,
    if (engineType == TranslationEngineType.OLLAMA_LOCAL) selectedOllamaModel else "",
    if (engineType == TranslationEngineType.DEEPL_API) deepLRevision else 0)

internal fun DesktopCurtainState.readingView(): ReadingView {
    val h = selectedMonitor?.logicalHeight?.toFloat() ?: 0f
    return ReadingView(config.curtainFraction*h,h,config.direction,config.bandHeightFraction*h)
}

internal fun DesktopCurtainState.canDisplay(epoch: DesktopCurtainState): Boolean =
    isActive && !snipMode && excludeFromCaptureVerified && selectedMonitor == epoch.selectedMonitor && route() == epoch.route()

/** Windows adapters for one immutable scan epoch. Replacing it never replaces the native OCR mutex. */
internal class DesktopReadingSession(
    parent: CoroutineScope,
    val snapshot: DesktopCurtainState,
    private val state: () -> DesktopCurtainState,
    capture: DesktopScreenCapture,
    ocr: IncrementalOcr,
    ocrLanguage: () -> String,
    cache: PatchReuse,
    queue: TranslationQueue,
    provider: TranslationProvider,
    private val current: (DesktopReadingSession) -> Boolean,
    display: (DisplayUpdate) -> Unit,
    status: (Boolean, Recognition?) -> Unit,
    private val captureFailed: () -> Unit,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val monitor = checkNotNull(snapshot.selectedMonitor)
    private val route = snapshot.route()
    private val grab: suspend () -> Probe = {
        withContext(Dispatchers.IO) {
            val start = System.nanoTime()
            Probe(capture.captureMonitor(monitor),start)
        }
    }
    private var first = true
    private var ticker: Job? = null
    val coordinator: ScanCoordinator = ScanCoordinator(scope,route,queue,provider,
        recognize = { probe ->
            val frame = probe.frame
            val result = ocr.scan(frame,route.source,force = first)
            first = false
            val blocks = result.blocks.flatMap {
                ReadingPatchBuilder.separateInks(frame.image,it,frame.captureToLogicalX,frame.captureToLogicalY)
            }
            val labels = FormLabels.resolve(blocks,route.source,route.target)
            val eligible = blocks.mapNotNull { block ->
                val local = labels[block]
                val text = block.text.trim()
                if (local == null) {
                    if (!LanguageFilter.hasTranslatableText(text,route.source)) return@mapNotNull null
                    val lang = DesktopLanguageHeuristic.detect(text)
                    if (!LanguageFilter.shouldTranslate(lang.languageCode,lang.confidence,route.source,route.target,text))
                        return@mapNotNull null
                }
                Candidate(block,local)
            }
            ReadingLog.event("event=ocr_filter pair=${route.source}-${route.target} ocrLang=${ocrLanguage()} " +
                "ocrBlocks=${result.blocks.size} colorParts=${blocks.size} eligible=${eligible.size} localLabels=${labels.size}")
            Recognition(eligible,result.blocks.size,result.ocrLatencyMs,result.mode,ocrLanguage())
        },
        prepare = { probe,c,value ->
            val f = probe.frame
            val patch = ReadingPatchBuilder.build(f.image,c.block,value,f.captureToLogicalX,f.captureToLogicalY,
                cache,controlLabel = c.local != null) { why -> ReadingLog.event("event=patch_rejected reason=$why") }
            patch?.let { ReadingScene.linePatches(f,c.block,it) }.orEmpty()
        },
        view = { state().readingView() },
        show = { update ->
            withContext(Dispatchers.Swing) {
                if (current(this@DesktopReadingSession)) installIfFresh(update,display)
            }
        },
        status = { busy,page ->
            scope.launch(Dispatchers.Swing) {
                if (current(this@DesktopReadingSession)) status(busy,page)
            }
        },
        automatic = { state().config.autoScanEnabled },
    )

    private fun installIfFresh(update: DisplayUpdate, display: (DisplayUpdate) -> Unit) {
        if (coordinator.matchesLatest(update.scene.anchor)) display(update) else coordinator.deferDisplay()
    }

    fun captureFrames() {
        ticker?.cancel()
        ticker = scope.launch {
            do {
                try { coordinator.offer(grab()) }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    ReadingLog.error("capture",e)
                    withContext(Dispatchers.Swing) { if (current(this@DesktopReadingSession)) captureFailed() }
                    break
                }
                // Manual mode still verifies displayed pixels; only automatic mode schedules
                // recognition of newly exposed text. Snipping/stop cancels the entire session.
                delay(45)
            } while (isActive)
        }
    }

    fun close() { scope.cancel() }
}

