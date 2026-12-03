package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.capture.ReadingScene
import com.curtaintranslator.desktop.util.PaintCostMeter
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.ClipRegion
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.CurtainLineColors
import com.curtaintranslator.shared.model.LineThickness
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.geom.Line2D
import java.awt.geom.Rectangle2D
import java.util.TreeSet
import javax.swing.JComponent
import javax.swing.JWindow
import javax.swing.SwingUtilities

/** Full-monitor click-through window. The headless component owns all logical-pixel damage. */
internal class DesktopCurtainCanvasWindow(initialMonitor: MonitorInfo) : JWindow(initialMonitor.device.defaultConfiguration) {
    private var monitor = initialMonitor
    private var scene: ReadingScene? = null
    private val canvas = CurtainCanvasComponent(initialMonitor.logicalHeight.toFloat())

    init {
        isAlwaysOnTop = true
        focusableWindowState = false
        background = Color(0, 0, 0, 0)
        contentPane = canvas
        bounds = initialMonitor.logicalBounds
    }

    fun attachToMonitor(newMonitor: MonitorInfo) {
        val changedSurface = monitor != newMonitor
        monitor = newMonitor
        bounds = newMonitor.logicalBounds
        if (changedSurface) canvas.repaint() // A new backing surface needs an initial full paint.
        if (isVisible) Win32OverlayBridge.applyClickThroughOverlay(this)
    }

    fun showOverlay() {
        bounds = monitor.logicalBounds
        isVisible = true
        Win32OverlayBridge.applyClickThroughOverlay(this)
        SwingUtilities.invokeLater { if (isVisible) Win32OverlayBridge.applyClickThroughOverlay(this) }
    }

    fun hideOverlay() { isVisible = false }

    fun renderTo(g: Graphics2D) {
        check(SwingUtilities.isEventDispatchThread())
        canvas.renderTo(g)
    }

    fun showScene(value: ReadingScene, positions: List<Int?>) {
        scene = value
        val frame = value.anchor.frame
        canvas.setPatches(value.patches, positions, frame.captureToLogicalX, frame.captureToLogicalY)
    }

    fun track(value: ReadingScene, positions: List<Int?>) {
        if (scene === value) showScene(value, positions)
    }

    fun clearBlocks() {
        scene = null
        canvas.setPatches(emptyList(), emptyList(), 1f, 1f)
    }

    fun updateCurtain(newCurtainY: Float, newDirection: CurtainDirection, newBandHeightPx: Float,
                      isMinimalLineOnly: Boolean, newLineColorArgb: Int, newLineThickness: LineThickness) =
        canvas.updateCurtain(newCurtainY, newDirection, newBandHeightPx, isMinimalLineOnly, newLineColorArgb, newLineThickness)
}

internal open class CurtainCanvasComponent(initialHeight: Float) : JComponent() {
    private data class Curtain(val y: Float, val direction: CurtainDirection, val band: Float,
                               val minimal: Boolean, val color: Int, val thickness: LineThickness) {
        fun clip(height: Int) = CurtainGeometry.computeTranslatedClip(y, height.toFloat(), direction, band)
        fun dividers(clip: ClipRegion) = when {
            direction == CurtainDirection.BAND_ONLY -> listOf(clip.topPx, clip.bottomPx)
            minimal -> emptyList()
            else -> listOf(y)
        }
    }
    private var curtain = Curtain(initialHeight * 0.48f, CurtainDirection.ABOVE_TRANSLATED, initialHeight * 0.24f,
        false, CurtainLineColors.PURPLE, LineThickness.MEDIUM)
    private data class Placed(val patch: ReadingPatch, val y: Int, val bounds: Rectangle)
    private var placed = emptyList<Placed?>()
    // Index in logical stripes, retaining scene order when overlapping sprites must be composited.
    private val stripes = HashMap<Int, MutableList<Int>>()
    private var patches = emptyList<ReadingPatch>()
    private var positions = emptyList<Int?>()
    private var sx = 1f
    private var sy = 1f
    private val paintCost = PaintCostMeter()

    init { isOpaque = false }

    private fun band(top: Float, bottom: Float) = Rectangle2D.Float(0f, top, width.toFloat(), bottom-top)
    private fun visible() = curtain.clip(height).let { band(it.topPx, it.bottomPx).bounds }
    private fun stripeRange(r: Rectangle) = Math.floorDiv(r.y, 64)..Math.floorDiv(r.y + r.height - 1, 64)

    private fun candidates(r: Rectangle): Set<Int> {
        val found = TreeSet<Int>()
        if (!r.isEmpty) for (s in stripeRange(r)) stripes[s]?.let { found.addAll(it) }
        return found
    }

    fun setPatches(next: List<ReadingPatch>, offsets: List<Int?>, scaleX: Float, scaleY: Float) {
        val sameScale = sx == scaleX && sy == scaleY
        if (sameScale && patches === next && positions == offsets) return
        val fresh = next.mapIndexed { i, patch -> offsets.getOrNull(i)?.let { dy ->
            val r = patch.box
            val y = r.y + dy
            val bounds = Rectangle2D.Double(r.x * scaleX.toDouble(), y * scaleY.toDouble(),
                r.width * scaleX.toDouble(), r.height * scaleY.toDouble()).bounds
            Placed(patch, y, bounds)
        } }
        val clip = visible()
        var dirty: Rectangle? = null
        fun damage(p: Placed?) {
            val r = p?.bounds?.intersection(clip) ?: return
            if (!r.isEmpty) dirty = dirty?.union(r) ?: r
        }
        for (i in 0 until maxOf(placed.size, fresh.size)) {
            val old = placed.getOrNull(i); val now = fresh.getOrNull(i)
            if (sameScale && old != null && now != null && old.patch.pixels === now.patch.pixels &&
                old.patch.box.x == now.patch.box.x && old.y == now.y && old.bounds == now.bounds) continue
            damage(old); damage(now)
        }
        patches = next; positions = offsets.toList(); sx = scaleX; sy = scaleY
        placed = fresh
        stripes.clear()
        for ((i, p) in fresh.withIndex()) if (p != null) {
            for (s in stripeRange(p.bounds)) stripes.getOrPut(s) { ArrayList() }.add(i)
        }
        dirty?.let { repaint(it) }
    }

    fun updateCurtain(y: Float, direction: CurtainDirection, bandHeight: Float, minimal: Boolean, color: Int, thickness: LineThickness) {
        val old = curtain
        curtain = Curtain(y, direction, bandHeight, minimal, color, thickness)
        if (curtain == old) return
        val before = old.clip(height); val after = curtain.clip(height)
        var dirty: Rectangle? = null
        fun damage(r: Rectangle) { if (!r.isEmpty) dirty = dirty?.union(r) ?: r }
        fun changedStrip(top: Float, bottom: Float) {
            if (top >= bottom) return
            val r = band(top, bottom).bounds
            for (i in candidates(r)) damage(placed[i]!!.bounds.intersection(r))
        }
        // Symmetric difference of the translated regions, including fractional-DPI edge pixels.
        changedStrip(before.topPx, minOf(before.bottomPx, after.topPx))
        changedStrip(maxOf(before.topPx, after.bottomPx), before.bottomPx)
        changedStrip(after.topPx, minOf(after.bottomPx, before.topPx))
        changedStrip(maxOf(after.topPx, before.bottomPx), after.bottomPx)
        val from = old.dividers(before); val to = curtain.dividers(after)
        if (from != to || color != old.color || thickness != old.thickness) {
            fun divider(line: Float, weight: LineThickness) {
                val pad = (weight.dp + 3.2f)/2 + 1
                damage(band(line-pad, line+pad).bounds)
            }
            from.forEach { divider(it, old.thickness) }
            to.forEach { divider(it, thickness) }
        }
        dirty?.intersection(Rectangle(0, 0, width, height))?.takeUnless { it.isEmpty }?.let { repaint(it) }
    }

    override fun paintComponent(g: Graphics) = renderTo(g as Graphics2D, measurePaint = true)

    fun renderTo(g: Graphics2D) = renderTo(g, measurePaint = false)

    private fun renderTo(g: Graphics2D, measurePaint: Boolean) {
        val start = if (measurePaint) System.nanoTime() else 0L
        val g2 = g.create() as Graphics2D
        var areaPx = 0L
        try {
            val damage = g2.clipBounds ?: Rectangle(0, 0, width, height)
            if (measurePaint) {
                // Include the area cleared on this pass, not just the translated sprites.
                val w = (minOf(width, damage.x + damage.width) - maxOf(0, damage.x)).coerceAtLeast(0)
                val h = (minOf(height, damage.y + damage.height) - maxOf(0, damage.y)).coerceAtLeast(0)
                areaPx = w.toLong() * h
            }
            g2.composite = AlphaComposite.Clear
            g2.fill(damage)
            g2.composite = AlphaComposite.SrcOver
            val clip = curtain.clip(height)
            val region = band(clip.topPx, clip.bottomPx)
            val area = damage.intersection(region.bounds)
            if (!area.isEmpty) {
                val paper = g2.create() as Graphics2D
                try {
                    paper.clip(region)
                    paper.scale(sx.toDouble(), sy.toDouble())
                    for (i in candidates(area)) {
                        val p = placed[i]!!
                        if (area.intersects(p.bounds)) paper.drawImage(p.patch.pixels, p.patch.box.x, p.y, null)
                    }
                } finally { paper.dispose() }
            }
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val color = Color(curtain.color)
            for (y in curtain.dividers(clip)) {
                val line = Line2D.Float(0f, y, width.toFloat(), y)
                g2.color = Color(color.red, color.green, color.blue, 58)
                g2.stroke = BasicStroke(curtain.thickness.dp + 3.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER)
                g2.draw(line)
                g2.color = color
                g2.stroke = BasicStroke(curtain.thickness.dp, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER)
                g2.draw(line)
            }
        } finally {
            g2.dispose()
            if (measurePaint) {
                val end = System.nanoTime()
                paintCost.record(end, end - start, areaPx)
            }
        }
    }
}
