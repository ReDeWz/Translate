package com.curtaintranslator.desktop.service

import com.curtaintranslator.desktop.capture.Probe
import com.curtaintranslator.desktop.capture.ReadingScene
import com.curtaintranslator.desktop.capture.StripStamp
import com.curtaintranslator.desktop.overlay.ReadingPatch
import com.curtaintranslator.desktop.overlay.DesktopCurtainCanvasWindow
import com.curtaintranslator.desktop.telemetry.withTrace
import com.curtaintranslator.desktop.util.ReadingLog
import java.awt.Graphics
import java.awt.Rectangle
import javax.swing.JComponent
import javax.swing.JLayer
import javax.swing.plaf.LayerUI
import kotlin.math.ceil
import kotlin.math.floor

internal data class ScanPaint(val id: Long, val startNs: Long) { var painted = false }
/** [scanId]: the exposure whose tracking moved the line (null for strip-camera motion). */
internal class MotionPaint(val startNs: Long, val scanId: Long? = null) { var painted = false }
internal data class PaintTrace(val scan: ScanPaint?, val motion: MotionPaint? = null, val blockId: Any = Any(),
                              val sourceWords: List<Rectangle> = emptyList())

/** Attached to one installed scene. Only the actual Swing paint observer calls painted(). */
internal class DisplayUpdate(val scene: ReadingScene, val traces: Map<ReadingPatch,PaintTrace>,
                            val publication: String? = null, val scanStartNs: Long = 0,
                            private val evidence: StripStamp? = null) {
    private val boxes = scene.patches.map { it.box }
    fun motionIsCurrent() = evidence?.current(boxes) != false
    fun visibleBlocks(view: ReadingView): Int {
        val clip = view.clip
        val sy = scene.anchor.frame.captureToLogicalY
        return scene.patches.asSequence()
            .filter { it.box.y*sy < clip.bottomPx && it.box.maxY*sy > clip.topPx }
            .map { traces[it]?.blockId ?: it }.distinct().count()
    }

    fun painted(captureClip: Rectangle, nowNs: Long, event: (String) -> Unit) {
        for (p in scene.patches) {
            val trace = traces[p] ?: continue
            val scan = trace.scan
            val motion = trace.motion
            if (scan?.painted != false && motion?.painted != false) continue
            val area = captureClip.intersection(p.box)
            if (area.isEmpty || !(area.y until area.y+area.height).any { y ->
                (area.x until area.x+area.width).any { x ->
                    val pixel = p.pixels.getRGB(x-p.box.x,y-p.box.y)
                    (pixel ushr 24) != 0 && ((pixel xor scene.anchor.frame.image.getRGB(x,y)) and 0xffffff) != 0
                }
            }) continue
            // Paint events carry the scan id of the exposure they measure.
            if (scan != null && !scan.painted) {
                scan.painted = true
                withTrace(scan.id) { event("event=first_paint id=${scan.id} firstPaintMs=${(nowNs-scan.startNs)/1_000_000}") }
            }
            if (motion != null && !motion.painted) {
                motion.painted = true
                val line = "event=motion_paint motionToPaintMs=${(nowNs-motion.startNs)/1_000_000}"
                motion.scanId?.let { withTrace(it) { event(line) } } ?: event(line)
            }
        }
    }
}

/** Both live paint and recording must reject an installed scene overtaken by a probe. */
internal fun isReadingPaintFresh(update: DisplayUpdate?, state: DesktopCurtainState,
                                 readerIsCurrent: Boolean, matchesLatest: (Probe) -> Boolean): Boolean {
    val scene = update?.scene ?: return true
    return scene.context == state.route().context &&
        scene.anchor.frame.monitor.sameCaptureAs(state.selectedMonitor) &&
        (state.snipMode || (readerIsCurrent && matchesLatest(scene.anchor) && update.motionIsCurrent()))
}

/** Observe a completed Swing draw, not showScene()/repaint() (which only schedules one).
 * JLayer leaves the canvas and its damage/clip decisions intact. No native compositor claim. */
internal fun observeReadingPaint(window: DesktopCurtainCanvasWindow, current: () -> DisplayUpdate?,
                                 view: () -> ReadingView, validate: () -> Unit) {
    val canvas = window.contentPane as JComponent
    window.contentPane = JLayer(canvas, object : LayerUI<JComponent>() {
        override fun paint(g: Graphics, c: JComponent) {
            validate()
            super.paint(g,c)
            val update = current() ?: return
            if (!c.isShowing || update.traces.isEmpty()) return
            val f = update.scene.anchor.frame
            val clip = view().clip
            val dirty = g.clipBounds ?: Rectangle(0,0,c.width,c.height)
            val left = ceil(dirty.x / f.captureToLogicalX).toInt()
            val right = floor(dirty.maxX / f.captureToLogicalX).toInt()
            val top = ceil(maxOf(clip.topPx,dirty.y.toFloat()) / f.captureToLogicalY).toInt()
            val bottom = floor(minOf(clip.bottomPx,dirty.maxY.toFloat()) / f.captureToLogicalY).toInt()
            update.painted(Rectangle(left,top,right-left,bottom-top),System.nanoTime(),ReadingLog::event)
        }
    }).apply { isOpaque = false }
}

