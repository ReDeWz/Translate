package com.curtaintranslator.android.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.curtaintranslator.shared.model.CurtainConfig
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.CurtainLineColors
import com.curtaintranslator.shared.model.LineThickness
import kotlin.math.abs

/**
 * Window B: Supports two user-selectable modes:
 * 1. Full Customizable Toolbar Pill: shows only the icons toggled on in [CurtainConfig.toolbarIcons],
 *    including quick in-overlay language picker, invert, scan, auto-scan, collapse-to-line, and close.
 * 2. Minimal Pure Line-Only Mode: hides the entire pill and leaves ONLY a sleek, customizable colored
 *    curtain line across the screen. Drag anywhere along the line to move it; double-tap to restore toolbar!
 */
@SuppressLint("ViewConstructor")
class CurtainHandleView(
    context: Context,
    private val onDragY: (rawY: Float) -> Unit,
    private val onDragStateChanged: (isDragging: Boolean) -> Unit,
    private val onOpenLanguagePicker: () -> Unit,
    private val onCycleDirection: () -> Unit,
    private val onForceScan: () -> Unit,
    private val onToggleAuto: () -> Unit,
    private val onToggleMinimalMode: () -> Unit,
    private val onClose: () -> Unit,
) : FrameLayout(context) {

    private val density = resources.displayMetrics.density
    private val touchSlopPx = 6f * density

    private val pillContainer: LinearLayout
    private val pillBg: GradientDrawable
    private val gripView: TextView
    private val langButton: TextView
    private val dividerView: View
    private val directionButton: TextView
    private val scanButton: TextView
    private val autoButton: TextView
    private val minimalButton: TextView
    private val closeButton: TextView

    private var minimalMode = false
    private var lineColorArgb = CurtainLineColors.PURPLE
    private var lineThickness = LineThickness.MEDIUM

    private val lineGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5.5f * density
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    private val centerTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private var downRawY = 0f
    private var dragging = false
    private var lastMinimalTapMs = 0L

    init {
        setWillNotDraw(false)
        minimumHeight = (34 * density).toInt()

        pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24f * density
            setColor(Color.argb(245, 20, 22, 34))
            setStroke((1.8f * density).toInt(), lineColorArgb)
        }

        pillContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (44 * density).toInt()
            val padH = (10 * density).toInt()
            val padV = (6 * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = pillBg
            elevation = 10f * density
        }

        gripView = TextView(context).apply {
            text = "≡"
            textSize = 19f
            setTextColor(lineColorArgb)
            typeface = Typeface.DEFAULT_BOLD
            setPadding((2 * density).toInt(), 0, (6 * density).toInt(), 0)
        }
        pillContainer.addView(gripView)

        langButton = createActionButton("↑ EN→ES", "Cambiar idiomas", Color.rgb(226, 232, 240)) {
            onOpenLanguagePicker()
        }.apply {
            textSize = 12.5f
            setPadding((4 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
        }
        pillContainer.addView(langButton)

        dividerView = View(context).apply {
            setBackgroundColor(Color.argb(60, 255, 255, 255))
            layoutParams = LinearLayout.LayoutParams((1 * density).toInt(), (18 * density).toInt()).apply {
                marginEnd = (4 * density).toInt()
            }
        }
        pillContainer.addView(dividerView)

        directionButton = createActionButton("⇅", "Invertir cortina") { onCycleDirection() }
        pillContainer.addView(directionButton)

        scanButton = createActionButton("↻", "Escanear ahora") { onForceScan() }
        pillContainer.addView(scanButton)

        autoButton = createActionButton("A", "Auto escaneo") { onToggleAuto() }
        pillContainer.addView(autoButton)

        minimalButton = createActionButton("—", "Solo línea (doble toque para volver)", Color.rgb(203, 213, 225)) {
            onToggleMinimalMode()
        }
        pillContainer.addView(minimalButton)

        closeButton = createActionButton("✕", "Cerrar cortina", Color.rgb(248, 113, 113)) { onClose() }
        pillContainer.addView(closeButton)

        addView(
            pillContainer,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER),
        )
        applyLinePaints()
    }

    fun updateState(config: CurtainConfig, isScanning: Boolean) {
        minimalMode = config.minimalLineOnly
        lineColorArgb = config.lineColorArgb
        lineThickness = config.lineThickness
        applyLinePaints()

        pillContainer.visibility = if (minimalMode) View.GONE else View.VISIBLE
        if (!minimalMode) {
            val arrow = when (config.direction) {
                CurtainDirection.ABOVE_TRANSLATED -> "↑"
                CurtainDirection.BELOW_TRANSLATED -> "↓"
                CurtainDirection.BAND_ONLY -> "▭"
            }
            val icons = config.toolbarIcons
            langButton.visibility = if (icons.showLanguagePicker) View.VISIBLE else View.GONE
            langButton.text = "$arrow ${config.sourceLang.uppercase()}→${config.targetLang.uppercase()}"

            directionButton.visibility = if (icons.showDirectionButton) View.VISIBLE else View.GONE
            scanButton.visibility = if (icons.showScanButton) View.VISIBLE else View.GONE
            autoButton.visibility = if (icons.showAutoToggle) View.VISIBLE else View.GONE
            minimalButton.visibility = if (icons.showMinimalToggle) View.VISIBLE else View.GONE
            closeButton.visibility = if (icons.showCloseButton) View.VISIBLE else View.GONE

            val anyActionVisible = icons.showDirectionButton || icons.showScanButton ||
                icons.showAutoToggle || icons.showMinimalToggle || icons.showCloseButton
            dividerView.visibility = if (icons.showLanguagePicker && anyActionVisible) View.VISIBLE else View.GONE

            autoButton.setTextColor(
                if (config.autoScanEnabled) Color.rgb(74, 222, 128) else Color.rgb(148, 163, 184),
            )
            scanButton.setTextColor(
                if (isScanning) Color.rgb(250, 204, 21) else Color.WHITE,
            )
            gripView.setTextColor(lineColorArgb)
            pillBg.setStroke((1.8f * density).toInt(), lineColorArgb)
        }
        invalidate()
    }

    private fun applyLinePaints() {
        linePaint.color = lineColorArgb
        linePaint.strokeWidth = lineThickness.dp * density
        lineGlowPaint.color = Color.argb(
            55,
            Color.red(lineColorArgb),
            Color.green(lineColorArgb),
            Color.blue(lineColorArgb),
        )
        lineGlowPaint.strokeWidth = (lineThickness.dp + 3.2f) * density
        centerTickPaint.color = lineColorArgb
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!minimalMode) return
        val cy = height * 0.5f
        val w = width.toFloat()
        canvas.drawLine(0f, cy, w, cy, lineGlowPaint)
        canvas.drawLine(0f, cy, w, cy, linePaint)

        // Ultra-subtle small centered grab pill along the line so user can spot the drag handle cleanly
        val tickHalfW = 16f * density
        val tickHalfH = (lineThickness.dp * 0.7f + 1.4f) * density
        canvas.drawRoundRect(
            w * 0.5f - tickHalfW,
            cy - tickHalfH,
            w * 0.5f + tickHalfW,
            cy + tickHalfH,
            tickHalfH,
            tickHalfH,
            centerTickPaint,
        )
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawY = ev.rawY
                dragging = false
                return minimalMode
            }
            MotionEvent.ACTION_MOVE -> {
                if (abs(ev.rawY - downRawY) > touchSlopPx) {
                    dragging = true
                    onDragStateChanged(true)
                    onDragY(ev.rawY)
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    onDragStateChanged(false)
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawY = event.rawY
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && abs(event.rawY - downRawY) > 2.5f * density) {
                    dragging = true
                    onDragStateChanged(true)
                }
                if (dragging) {
                    onDragY(event.rawY)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasDragging = dragging
                if (dragging) {
                    dragging = false
                    onDragStateChanged(false)
                }
                // Double-tap the minimal line to bring the toolbar back anytime
                if (!wasDragging && minimalMode && event.actionMasked == MotionEvent.ACTION_UP) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastMinimalTapMs <= 340L) {
                        lastMinimalTapMs = 0L
                        onToggleMinimalMode()
                    } else {
                        lastMinimalTapMs = now
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun createActionButton(
        symbol: String,
        desc: String,
        tint: Int = Color.WHITE,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = symbol
        contentDescription = desc
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(tint)
        val padH = (8 * density).toInt()
        val padV = (5 * density).toInt()
        setPadding(padH, padV, padH, padV)
        setOnClickListener { onClick() }
    }
}
