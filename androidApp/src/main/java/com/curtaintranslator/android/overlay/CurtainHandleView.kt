package com.curtaintranslator.android.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.curtaintranslator.shared.model.CurtainDirection
import kotlin.math.abs

/**
 * Window B: Comfortable 48dp floating draggable handle pill always sitting above Window A.
 * Uses onInterceptTouchEvent so dragging vertically from ANY point on the pill smoothly moves
 * the curtain up or down, while short taps on the action icons still trigger normally.
 */
@SuppressLint("ViewConstructor")
class CurtainHandleView(
    context: Context,
    private val onDragY: (rawY: Float) -> Unit,
    private val onDragStateChanged: (isDragging: Boolean) -> Unit,
    private val onCycleDirection: () -> Unit,
    private val onForceScan: () -> Unit,
    private val onToggleAuto: () -> Unit,
    private val onClose: () -> Unit,
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private val touchSlopPx = 6f * density
    private val modeLabel: TextView
    private val scanButton: TextView
    private val autoButton: TextView

    private var downRawY = 0f
    private var dragging = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = (46 * density).toInt()
        val padH = (12 * density).toInt()
        val padV = (7 * density).toInt()
        setPadding(padH, padV, padH, padV)

        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24f * density
            setColor(Color.argb(245, 20, 22, 34))
            setStroke((1.8f * density).toInt(), Color.rgb(139, 92, 246))
        }
        elevation = 10f * density

        val gripView = TextView(context).apply {
            text = "≡"
            textSize = 20f
            setTextColor(Color.rgb(167, 139, 250))
            typeface = Typeface.DEFAULT_BOLD
            setPadding((2 * density).toInt(), 0, (6 * density).toInt(), 0)
        }
        addView(gripView)

        modeLabel = TextView(context).apply {
            text = "↑ ES"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(196, 181, 253))
            setPadding((2 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
        }
        addView(modeLabel)

        addView(createDivider())

        addView(createActionButton("⇅", "Invertir cortina") { onCycleDirection() })

        scanButton = createActionButton("↻", "Escanear ahora") { onForceScan() }
        addView(scanButton)

        autoButton = createActionButton("A", "Auto escaneo") { onToggleAuto() }
        addView(autoButton)

        addView(createActionButton("✕", "Cerrar cortina", Color.rgb(248, 113, 113)) { onClose() })
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawY = ev.rawY
                dragging = false
                return false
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
                if (!dragging && abs(event.rawY - downRawY) > 2f * density) {
                    dragging = true
                    onDragStateChanged(true)
                }
                onDragY(event.rawY)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (dragging) {
                    dragging = false
                    onDragStateChanged(false)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    fun updateState(
        direction: CurtainDirection,
        targetLang: String,
        autoEnabled: Boolean,
        isScanning: Boolean,
    ) {
        val arrow = when (direction) {
            CurtainDirection.ABOVE_TRANSLATED -> "↑"
            CurtainDirection.BELOW_TRANSLATED -> "↓"
            CurtainDirection.BAND_ONLY -> "▭"
        }
        modeLabel.text = "$arrow ${targetLang.uppercase()}"
        autoButton.setTextColor(
            if (autoEnabled) Color.rgb(74, 222, 128) else Color.rgb(148, 163, 184),
        )
        scanButton.setTextColor(
            if (isScanning) Color.rgb(250, 204, 21) else Color.WHITE,
        )
    }

    private fun createDivider(): View = View(context).apply {
        setBackgroundColor(Color.argb(60, 255, 255, 255))
        layoutParams = LayoutParams((1 * density).toInt(), (20 * density).toInt()).apply {
            marginEnd = (4 * density).toInt()
        }
    }

    private fun createActionButton(
        symbol: String,
        desc: String,
        tint: Int = Color.WHITE,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = symbol
        contentDescription = desc
        textSize = 15.5f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(tint)
        val padH = (9 * density).toInt()
        val padV = (5 * density).toInt()
        setPadding(padH, padV, padH, padV)
        setOnClickListener { onClick() }
    }
}
