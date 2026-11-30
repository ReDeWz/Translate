package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.CurtainDirection
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Cursor
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.Line2D
import java.awt.geom.RoundRectangle2D
import javax.swing.JComponent
import javax.swing.JWindow
import javax.swing.SwingUtilities
import kotlin.math.abs

/**
 * Window B: Draggable curtain bar supporting both:
 * 1. Compact customizable dark-glass floating toolbar pill (user picks which icons appear),
 *    draggable both vertically (slides curtain) and horizontally (moves pill out of reading column).
 * 2. Minimal pure line-only mode: full-width 18px invisible hit strip drawing ONLY the colored line
 *    (alpha=2 hit floor makes grabbing thin lines effortless; double-click restores toolbar).
 */
class DesktopHandleWindow(
    initialMonitor: MonitorInfo,
    private val onDragCurtainY: (newLocalCurtainY: Float) -> Unit,
    private val onLanguageClick: () -> Unit,
    private val onCycleDirection: () -> Unit,
    private val onForceScan: () -> Unit,
    private val onToggleAutoScan: () -> Unit,
    private val onToggleMinimalMode: () -> Unit,
    private val onCloseCurtain: () -> Unit,
) : JWindow(initialMonitor.device.defaultConfiguration) {

    private enum class ButtonId {
        LANGUAGE,
        DIRECTION,
        SCAN,
        AUTO,
        MINIMAL,
        CLOSE,
    }

    private data class HitButton(
        val id: ButtonId,
        val rect: Rectangle,
        val label: String,
        val tooltip: String,
        val active: Boolean = false,
        val danger: Boolean = false,
    )

    private var monitor: MonitorInfo = initialMonitor
    private var config: CurtainConfig = CurtainConfig()
    private var curtainYLocal: Float = initialMonitor.logicalHeight * 0.48f
    private var pillOffsetXFromCenter: Int = 0
    private var isScanning: Boolean = false

    private var buttons: List<HitButton> = emptyList()
    private var hoveredButton: ButtonId? = null

    private var pressScreenPoint: Point? = null
    private var pressCurtainY: Float = 0f
    private var pressPillOffsetX: Int = 0
    private var isDragging: Boolean = false
    private var lastClickTimestampMs: Long = 0L

    private val component = HandleComponent()

    init {
        isAlwaysOnTop = true
        focusableWindowState = false
        background = Color(0, 0, 0, 0)
        contentPane = component
        installMouseHandlers()
        recomputeGeometry()
    }

    fun attachToMonitor(newMonitor: MonitorInfo) {
        monitor = newMonitor
        pillOffsetXFromCenter = 0
        recomputeGeometry()
        if (isVisible) {
            Win32OverlayBridge.applyFloatingInteractiveWindow(this)
        }
    }

    fun showHandle() {
        recomputeGeometry()
        isVisible = true
        Win32OverlayBridge.applyFloatingInteractiveWindow(this)
        SwingUtilities.invokeLater {
            if (isVisible) {
                Win32OverlayBridge.applyFloatingInteractiveWindow(this)
            }
        }
    }

    fun hideHandle() {
        isVisible = false
    }

    fun updateState(newConfig: CurtainConfig, newCurtainYLocal: Float, scanning: Boolean) {
        config = newConfig
        curtainYLocal = newCurtainYLocal
        isScanning = scanning
        recomputeGeometry()
        component.repaint()
    }

    fun getAnchorScreenBounds(): Rectangle = Rectangle(bounds)

    internal fun renderTo(g: Graphics2D) {
        check(SwingUtilities.isEventDispatchThread())
        component.renderTo(g)
    }

    private fun recomputeGeometry() {
        val mBounds = monitor.logicalBounds
        if (config.minimalLineOnly) {
            buttons = emptyList()
            val h = MINIMAL_STRIP_HEIGHT
            val y = (mBounds.y + curtainYLocal.toInt() - h / 2)
                .coerceIn(mBounds.y, mBounds.y + mBounds.height - h)
            setBounds(mBounds.x, y, mBounds.width, h)
            component.cursor = Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)
            return
        }

        val built = buildButtons()
        buttons = built
        val totalW = if (built.isEmpty()) 90 else (built.last().rect.x + built.last().rect.width + 10)
        val pillW = totalW.coerceAtLeast(110)
        val pillH = PILL_HEIGHT

        val maxOffset = ((mBounds.width - pillW) / 2 - 12).coerceAtLeast(0)
        pillOffsetXFromCenter = pillOffsetXFromCenter.coerceIn(-maxOffset, maxOffset)

        val x = mBounds.x + (mBounds.width - pillW) / 2 + pillOffsetXFromCenter
        val y = (mBounds.y + curtainYLocal.toInt() - pillH / 2)
            .coerceIn(mBounds.y + 4, mBounds.y + mBounds.height - pillH - 4)
        setBounds(x, y, pillW, pillH)
    }

    private fun buildButtons(): List<HitButton> {
        val icons = config.toolbarIcons
        val out = mutableListOf<HitButton>()
        var cursorX = 32 // space reserved for drag grip + live dot
        val btnH = 26
        val btnY = (PILL_HEIGHT - btnH) / 2

        if (icons.showLanguagePicker) {
            val dirArrow = when (config.direction) {
                CurtainDirection.ABOVE_TRANSLATED -> "↑"
                CurtainDirection.BELOW_TRANSLATED -> "↓"
                CurtainDirection.BAND_ONLY -> "≡"
            }
            val label = "$dirArrow ${config.sourceLang.uppercase()}→${config.targetLang.uppercase()}"
            val w = 88
            out.add(HitButton(ButtonId.LANGUAGE, Rectangle(cursorX, btnY, w, btnH), label, "Cambiar idiomas"))
            cursorX += w + 5
        }
        if (icons.showDirectionButton) {
            val w = 32
            out.add(HitButton(ButtonId.DIRECTION, Rectangle(cursorX, btnY, w, btnH), "↑↓", "Invertir cortina"))
            cursorX += w + 4
        }
        if (icons.showScanButton) {
            val w = 30
            out.add(HitButton(ButtonId.SCAN, Rectangle(cursorX, btnY, w, btnH), "R", "Reescanear ahora"))
            cursorX += w + 4
        }
        if (icons.showAutoToggle) {
            val w = 30
            out.add(
                HitButton(
                    ButtonId.AUTO,
                    Rectangle(cursorX, btnY, w, btnH),
                    "A",
                    "Auto-escaneo",
                    active = config.autoScanEnabled,
                ),
            )
            cursorX += w + 4
        }
        if (icons.showMinimalToggle) {
            val w = 30
            out.add(HitButton(ButtonId.MINIMAL, Rectangle(cursorX, btnY, w, btnH), "—", "Solo línea"))
            cursorX += w + 4
        }
        if (icons.showCloseButton) {
            val w = 30
            out.add(HitButton(ButtonId.CLOSE, Rectangle(cursorX, btnY, w, btnH), "×", "Cerrar cortina", danger = true))
        }
        return out
    }

    private fun installMouseHandlers() {
        val adapter = object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                pressScreenPoint = e.locationOnScreen
                pressCurtainY = curtainYLocal
                pressPillOffsetX = pillOffsetXFromCenter
                isDragging = false
            }

            override fun mouseDragged(e: MouseEvent) {
                val start = pressScreenPoint ?: return
                val cur = e.locationOnScreen
                val dy = cur.y - start.y
                val dx = cur.x - start.x
                if (!isDragging && (abs(dy) >= 4 || abs(dx) >= 4)) {
                    isDragging = true
                }
                if (isDragging) {
                    if (!config.minimalLineOnly && abs(dx) > 10) {
                        pillOffsetXFromCenter = pressPillOffsetX + dx
                    }
                    onDragCurtainY(pressCurtainY + dy.toFloat())
                }
            }

            override fun mouseReleased(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e)) return
                val wasDragging = isDragging
                isDragging = false
                pressScreenPoint = null
                if (wasDragging) return

                if (config.minimalLineOnly) {
                    val now = System.currentTimeMillis()
                    if (now - lastClickTimestampMs <= 380L) {
                        lastClickTimestampMs = 0L
                        onToggleMinimalMode()
                    } else {
                        lastClickTimestampMs = now
                    }
                    return
                }

                val hit = buttons.firstOrNull { it.rect.contains(e.point) } ?: return
                when (hit.id) {
                    ButtonId.LANGUAGE -> onLanguageClick()
                    ButtonId.DIRECTION -> onCycleDirection()
                    ButtonId.SCAN -> onForceScan()
                    ButtonId.AUTO -> onToggleAutoScan()
                    ButtonId.MINIMAL -> onToggleMinimalMode()
                    ButtonId.CLOSE -> onCloseCurtain()
                }
            }

            override fun mouseMoved(e: MouseEvent) {
                if (config.minimalLineOnly) {
                    component.cursor = Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR)
                    return
                }
                val hit = buttons.firstOrNull { it.rect.contains(e.point) }
                val nextHover = hit?.id
                component.cursor = if (nextHover != null) {
                    Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                } else {
                    Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR)
                }
                if (nextHover != hoveredButton) {
                    hoveredButton = nextHover
                    component.repaint()
                }
            }

            override fun mouseExited(e: MouseEvent) {
                if (hoveredButton != null) {
                    hoveredButton = null
                    component.repaint()
                }
            }
        }
        component.addMouseListener(adapter)
        component.addMouseMotionListener(adapter)
    }

    private inner class HandleComponent : JComponent() {
        init {
            isOpaque = false
        }

        override fun paintComponent(g: Graphics) = renderTo(g as Graphics2D)

        fun renderTo(g: Graphics2D) {
            val g2 = g.create() as Graphics2D
            try {
                g2.composite = AlphaComposite.Clear
                g2.fillRect(0, 0, width, height)
                g2.composite = AlphaComposite.SrcOver
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

                val lineColor = opaqueColor(config.lineColorArgb)

                if (config.minimalLineOnly) {
                    // Alpha=2 invisible hit floor so Win32 hit-testing grabs anywhere in the 18px strip effortlessly
                    g2.color = Color(0, 0, 0, 2)
                    g2.fillRect(0, 0, width, height)

                    val cy = height / 2f
                    val glow = Color(lineColor.red, lineColor.green, lineColor.blue, 60)
                    g2.color = glow
                    g2.stroke = BasicStroke(config.lineThickness.dp + 3.2f)
                    g2.draw(Line2D.Float(0f, cy, width.toFloat(), cy))

                    g2.color = lineColor
                    g2.stroke = BasicStroke(config.lineThickness.dp)
                    g2.draw(Line2D.Float(0f, cy, width.toFloat(), cy))

                    // Subtle center grip tick (double-click hint)
                    val tickW = 36f
                    val tickH = (config.lineThickness.dp + 3f).coerceAtMost(7f)
                    g2.fill(RoundRectangle2D.Float((width - tickW) / 2f, cy - tickH / 2f, tickW, tickH, tickH, tickH))
                    return
                }

                // Floating dark-glass pill
                val pillRect = RoundRectangle2D.Float(1f, 1f, width - 2f, height - 2f, height - 2f, height - 2f)
                g2.color = Color(18, 22, 34, 240)
                g2.fill(pillRect)

                g2.color = Color(lineColor.red, lineColor.green, lineColor.blue, 170)
                g2.stroke = BasicStroke(1.3f)
                g2.draw(pillRect)

                // Drag grip + live status dot
                g2.color = if (isScanning) Color(56, 189, 248) else lineColor
                g2.fillOval(12, height / 2 - 4, 8, 8)

                // Buttons
                val labelFont = Font("Segoe UI", Font.BOLD, 12)
                g2.font = labelFont
                val fm = g2.fontMetrics

                for (btn in buttons) {
                    val isHover = btn.id == hoveredButton
                    val r = RoundRectangle2D.Float(
                        btn.rect.x.toFloat(),
                        btn.rect.y.toFloat(),
                        btn.rect.width.toFloat(),
                        btn.rect.height.toFloat(),
                        12f,
                        12f,
                    )
                    g2.color = when {
                        btn.danger && isHover -> Color(220, 38, 38, 220)
                        btn.danger -> Color(127, 29, 29, 140)
                        btn.active -> Color(lineColor.red, lineColor.green, lineColor.blue, 72)
                        isHover -> Color(255, 255, 255, 36)
                        else -> Color(255, 255, 255, 16)
                    }
                    g2.fill(r)

                    g2.color = when {
                        btn.danger -> Color(254, 202, 202)
                        btn.active -> lineColor
                        else -> Color(241, 245, 249)
                    }
                    val textW = fm.stringWidth(btn.label)
                    val textX = btn.rect.x + (btn.rect.width - textW) / 2
                    val textY = btn.rect.y + (btn.rect.height + fm.ascent - fm.descent) / 2
                    g2.drawString(btn.label, textX, textY)
                }
            } finally {
                g2.dispose()
            }
        }
    }

    companion object {
        private const val PILL_HEIGHT = 38
        private const val MINIMAL_STRIP_HEIGHT = 18

        private fun opaqueColor(argb: Int): Color =
            Color((argb ushr 16) and 0xFF, (argb ushr 8) and 0xFF, argb and 0xFF, 255)
    }
}
