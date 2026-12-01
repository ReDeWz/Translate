package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.*
import com.curtaintranslator.desktop.overlay.FontFamilyVote
import com.curtaintranslator.desktop.overlay.PageTypography
import com.curtaintranslator.desktop.overlay.PatchContext
import com.curtaintranslator.desktop.overlay.PatchReuse
import com.curtaintranslator.desktop.overlay.ReadingPatchBuilder
import com.curtaintranslator.desktop.translation.DesktopLanguageHeuristic
import com.curtaintranslator.desktop.translation.FormLabels
import com.curtaintranslator.desktop.translation.TranslationEngineType
import com.curtaintranslator.desktop.util.ReadingLog
import com.curtaintranslator.shared.translation.LanguageFilter
import com.curtaintranslator.shared.translation.TranslationProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.swing.Swing

internal fun DesktopCurtainState.route() = TranslationRoute(config.sourceLang, config.targetLang, engineType,
    if (engineType == TranslationEngineType.OLLAMA_LOCAL) selectedOllamaModel else "",
    if (engineType == TranslationEngineType.DEEPL_API) deepLRevision else 0)

internal fun DesktopCurtainState.readingView(): ReadingView {
    val h = selectedMonitor?.logicalHeight?.toFloat() ?: 0f
    return ReadingView(config.curtainFraction*h,h,config.direction,config.bandHeightFraction*h)
}

internal fun MonitorInfo.sameCaptureAs(other: MonitorInfo?): Boolean =
    other != null && id == other.id && logicalBounds == other.logicalBounds &&
        scaleX == other.scaleX && scaleY == other.scaleY

internal fun DesktopCurtainState.canDisplay(epoch: DesktopCurtainState): Boolean =
    isActive && !snipMode && excludeFromCaptureVerified &&
        selectedMonitor?.sameCaptureAs(epoch.selectedMonitor) == true && route() == epoch.route()

/** Re-enumeration can reorder or relabel devices. Preserve the selected physical monitor, and
 * perform a real capture rebind only after the new geometry is the published state. */
internal fun MutableStateFlow<DesktopCurtainState>.refreshCaptureMonitors(
    monitors: List<MonitorInfo>, rebind: (MonitorInfo?) -> Unit,
) {
    while (true) {
        val old = value
        val selected = monitors.indexOfFirst { it.id == old.selectedMonitor?.id }
        val index = if (selected >= 0) selected else monitors.indexOfFirst { it.isPrimary }.coerceAtLeast(0)
        val next = old.copy(monitors = monitors,selectedMonitorIndex = index)
        if (!compareAndSet(old,next)) continue
        if (old.isActive && old.selectedMonitor?.sameCaptureAs(next.selectedMonitor) != true) rebind(next.selectedMonitor)
        return
    }
}

/** Candidates and local form context use the grouper's complete blocks, never colour runs. */
internal fun readingCandidates(blocks: List<OcrTextBlock>, source: String, target: String): List<Candidate> {
    val labels = FormLabels.resolve(blocks, source, target)
    return blocks.mapNotNull { block ->
        val local = labels[block]
        if (local == null) {
            val text = block.text.trim()
            if (!LanguageFilter.hasTranslatableText(text, source)) return@mapNotNull null
            val lang = DesktopLanguageHeuristic.detect(text)
            if (!LanguageFilter.shouldTranslate(lang.languageCode, lang.confidence, source, target, text))
                return@mapNotNull null
        }
        Candidate(block, local)
    }
}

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
            Probe(capture.captureMonitor(monitor),start,System.nanoTime())
        }
    }
    private var first = true
    private val families = FontFamilyVote()
    // Candidate.follow preserves token identity across motion. Keep the originating
    // family there, but never borrow a next-block position from a different frame.
    private class TypographyToken(val family: Lazy<String>)
    @Volatile private var pageTypography: Pair<Long, PageTypography>? = null
    private var ticker: Job? = null
    val coordinator: ScanCoordinator = ScanCoordinator(scope,route,queue,provider,
        recognize = { probe ->
            val frame = probe.frame
            val result = ocr.scan(frame,route.source,force = first)
            first = false
            val page = families.forPage(frame.image, result.blocks, frame.captureToLogicalX, frame.captureToLogicalY)
            pageTypography = probe.timeNs to page
            val eligible = readingCandidates(result.blocks, route.source, route.target)
                .map { it.copy(token = TypographyToken(page.family)) }
            ReadingLog.event("event=ocr_filter pair=${route.source}-${route.target} ocrLang=${ocrLanguage()} " +
                "ocrBlocks=${result.blocks.size} eligible=${eligible.size} localLabels=${eligible.count { it.local != null }}")
            Recognition(eligible,result.blocks.size,result.ocrLatencyMs,result.mode,ocrLanguage(),result.blocks)
        },
        prepare = { probe,c,value ->
            val f = probe.frame
            val typography = pageTypography?.takeIf { it.first == probe.timeNs }?.second?.contextFor(c.block)
                ?: PatchContext(family = (c.token as TypographyToken).family.value)
            val patch = ReadingPatchBuilder.build(f.image,c.block,value,f.captureToLogicalX,f.captureToLogicalY,
                typography, cache, controlLabel = c.local != null) { rejection -> ReadingLog.event(rejection.logEvent()) }
            // Tracking must also install, move and invalidate the block atomically.
            listOfNotNull(patch)
        },
        view = { state().readingView() },
        show = { update ->
            withContext(Dispatchers.Swing) {
                installIfFresh(update,display)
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
        val live = state()
        if (live.snipMode || !current(this)) return // Snip can freeze an installed update, never install a new one.
        if (isReadingPaintFresh(update,live,true,coordinator::matchesLatest)) display(update)
        else coordinator.deferDisplay()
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
                // Full exposures are paced by strip activity: quiet strips wait for the exact
                // check, strip motion wakes verification promptly.
                coordinator.awaitNextFullProbe()
            } while (isActive)
        }
    }

    fun close() { scope.cancel() }
}
