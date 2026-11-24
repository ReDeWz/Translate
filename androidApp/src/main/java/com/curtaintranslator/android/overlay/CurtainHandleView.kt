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
 * Window B: Compact floating draggable handle pill centered along the curtain divider.
 * Only this pill intercepts touches; the rest of the screen passes clicks & scrolls straight through.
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
    private val modeLabel: TextView
    private val scanButton: TextView
    private val autoButton: TextView

    private var dragStartRawY = 0f
    private var dragging = false

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val padH = (10 * density).toInt()
        val padV = (5 * density).toInt()
        setPadding(padH, padV, padH, padV)

        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 24f * density
            setColor(Color.argb(236, 20, 22, 34))
            setStroke((1.5f * density).toInt(), Color.rgb(139, 92, 246))
        }
        elevation = 8f * density

        // Drag grip area (left + mode badge)
        val gripView = createDragGripView()
        addView(gripView)

        modeLabel = createChipText("↑ ES", Color.rgb(196, 181, 253))
        attachVerticalDrag(modeLabel)
        addView(modeLabel)

        addView(createDivider())

        val invertBtn = createActionButton("⇅", "Invertir cortina") { onCycleDirection() }
        addView(invertBtn)

        scanButton = createActionButton("↻", "Escanear ahora") { onForceScan() }
        addView(scanButton)

        autoButton = createActionButton("A", "Auto escaneo") { onToggleAuto() }
        addView(autoButton)

        val closeBtn = createActionButton("✕", "Cerrar cortina", Color.rgb(248, 113, 113)) { onClose() }
        addView(closeBtn)

        attachVerticalDrag(this)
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

    private fun createDragGripView(): TextView = TextView(context).apply {
        text = "≡"
        textSize = 18f
        setTextColor(Color.rgb(167, 139, 250))
        typeface = Typeface.DEFAULT_BOLD
        setPadding((2 * density).toInt(), 0, (6 * density).toInt(), 0)
        attachVerticalDrag(this)
    }

    private fun createChipText(label: String, textColor: Int): TextView = TextView(context).apply {
        text = label
        textSize = 12.5f
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(textColor)
        setPadding((2 * density).toInt(), (4 * density).toInt(), (8 * density).toInt(), (4 * density).toInt())
    }

    private fun createDivider(): View = View(context).apply {
        setBackgroundColor(Color.argb(60, 255, 255, 255))
        layoutParams = LayoutParams((1 * density).toInt(), (18 * density).toInt()).apply {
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
        textSize = 15f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(tint)
        val pad = (8 * density).toInt()
        setPadding(pad, (4 * density).toInt(), pad, (4 * density).toInt())
        setOnClickListener { onClick() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachVerticalDrag(view: View) {
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartRawY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && abs(event.rawY - dragStartRawY) > 4f * density) {
                        dragging = true
                        onDragStateChanged(true)
                    }
                    onDragY(event.rawY)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        onDragStateChanged(false)
                    }
                    true
                }
                else -> false
            }
        }
    }
}
