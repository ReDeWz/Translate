package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.CurtainLineColors
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.desktop.capture.ReadingScene
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Line2D
import java.awt.geom.Rectangle2D
import javax.swing.JComponent
import javax.swing.JWindow
import javax.swing.SwingUtilities

/**
 * Window A: Full-monitor, 100%-opaque seamless typography overlay with 100% click-through &
 * scroll-through (`WS_EX_LAYERED | WS_EX_TRANSPARENT`) and `WDA_EXCLUDEFROMCAPTURE`.
 *
 * Paints only precomputed, locally verified transparent sprites, so dragging
 * the curtain line up and down renders smoothly with zero layout churn.
 */
internal class DesktopCurtainCanvasWindow(
    initialMonitor: MonitorInfo,
) : JWindow(initialMonitor.device.defaultConfiguration) {

    private var monitor = initialMonitor
    private var scene: ReadingScene? = null
    private var offsets = emptyList<Int?>()

    private var curtainY: Float = initialMonitor.logicalHeight * 0.48f
    private var direction: CurtainDirection = CurtainDirection.ABOVE_TRANSLATED
    private var bandHeightPx: Float = initialMonitor.logicalHeight * 0.24f
    private var minimalLineOnly: Boolean = false
    private var lineColorArgb: Int = CurtainLineColors.PURPLE
    private var lineThickness: LineThickness = LineThickness.MEDIUM

    private val canvas = CurtainCanvasComponent()

    init {
        isAlwaysOnTop = true
        focusableWindowState = false
        background = Color(0, 0, 0, 0)
        contentPane = canvas
        bounds = initialMonitor.logicalBounds
    }

    fun attachToMonitor(newMonitor: MonitorInfo) {
        monitor = newMonitor
        bounds = newMonitor.logicalBounds
        if (isVisible) {
            Win32OverlayBridge.applyClickThroughOverlay(this)
        }
        canvas.repaint()
    }

    fun showOverlay() {
        bounds = monitor.logicalBounds
        isVisible = true
        Win32OverlayBridge.applyClickThroughOverlay(this)
        SwingUtilities.invokeLater {
            if (isVisible) {
                Win32OverlayBridge.applyClickThroughOverlay(this)
            }
        }
    }

    fun hideOverlay() {
        isVisible = false
    }

    fun showScene(value: ReadingScene, positions: List<Int?>) {
        scene = value
        offsets = positions
        canvas.repaint()
    }

    fun track(value: ReadingScene, positions: List<Int?>) {
        if (scene !== value || offsets == positions) return
        offsets = positions
        canvas.repaint()
    }

    fun clearBlocks() {
        scene = null
        offsets = emptyList()
        canvas.repaint()
    }

    fun updateCurtain(
        newCurtainY: Float,
        newDirection: CurtainDirection,
        newBandHeightPx: Float,
        isMinimalLineOnly: Boolean,
        newLineColorArgb: Int,
        newLineThickness: LineThickness,
    ) {
        curtainY = newCurtainY
        direction = newDirection
        bandHeightPx = newBandHeightPx
        minimalLineOnly = isMinimalLineOnly
        lineColorArgb = newLineColorArgb
        lineThickness = newLineThickness
        canvas.repaint()
    }

    private inner class CurtainCanvasComponent : JComponent() {
        init {
            isOpaque = false
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                // Wipe full window transparent first so curtain drag leaves zero ghost artifacts
                g2.composite = AlphaComposite.Clear
                g2.fillRect(0, 0, width, height)
                g2.composite = AlphaComposite.SrcOver

                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)

                val w = width.toFloat()
                val h = height.toFloat()
                if (w <= 0f || h <= 0f) return

                val clip = CurtainGeometry.computeTranslatedClip(
                    curtainY = curtainY,
                    screenHeightPx = h,
                    direction = direction,
                    bandHeightPx = bandHeightPx,
                )

                val display = scene
                if (!clip.isEmpty && display != null) {
                    val paper = g2.create() as Graphics2D
                    try {
                        paper.clip(Rectangle2D.Float(0f, clip.topPx, w, clip.heightPx))
                        val frame = display.anchor.frame
                        paper.scale(frame.captureToLogicalX.toDouble(), frame.captureToLogicalY.toDouble())
                        for ((i, patch) in display.patches.withIndex()) {
                            val dy = offsets[i] ?: continue
                            paper.drawImage(patch.pixels, patch.box.x, patch.box.y + dy, null)
                        }
                    } finally { paper.dispose() }
                }

                // Draw glowing curtain line (in minimalLineOnly mode Window B draws the primary interactive line)
                when (direction) {
                    CurtainDirection.ABOVE_TRANSLATED, CurtainDirection.BELOW_TRANSLATED -> {
                        if (!minimalLineOnly) {
                            drawDividerLine(g2, w, curtainY)
                        }
                    }
                    CurtainDirection.BAND_ONLY -> {
                        drawDividerLine(g2, w, clip.topPx)
                        drawDividerLine(g2, w, clip.bottomPx)
                    }
                }
            } finally {
                g2.dispose()
            }
        }

        private fun drawDividerLine(g2: Graphics2D, w: Float, y: Float) {
            val baseColor = opaqueColor(lineColorArgb)
            val glowColor = Color(baseColor.red, baseColor.green, baseColor.blue, 58)
            g2.color = glowColor
            g2.stroke = BasicStroke(lineThickness.dp + 3.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER)
            g2.draw(Line2D.Float(0f, y, w, y))

            g2.color = baseColor
            g2.stroke = BasicStroke(lineThickness.dp, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER)
            g2.draw(Line2D.Float(0f, y, w, y))
        }
    }

    companion object {
        private fun opaqueColor(argb: Int): Color =
            Color((argb ushr 16) and 0xFF, (argb ushr 8) and 0xFF, argb and 0xFF, 255)
    }
}
