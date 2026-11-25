package com.curtaintranslator.android.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.curtaintranslator.shared.model.SupportedLanguages

/**
 * Window C: Compact floating in-overlay language switcher so the user can change language pairs
 * (e.g., English -> Deutsch) directly from the curtain bar without leaving the app they are reading.
 */
@SuppressLint("ViewConstructor")
class CurtainLanguagePopup(
    context: Context,
    initialSource: String,
    initialTarget: String,
    accentColorArgb: Int,
    private val onApply: (sourceLang: String, targetLang: String) -> Unit,
    private val onDismiss: () -> Unit,
) : LinearLayout(context) {

    private val density = resources.displayMetrics.density
    private var selectedSource = initialSource
    private var selectedTarget = initialTarget

    private val sourceRow: LinearLayout
    private val targetRow: LinearLayout
    private val pairSummary: TextView

    init {
        orientation = VERTICAL
        val pad = (14 * density).toInt()
        setPadding(pad, pad, pad, pad)
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 18f * density
            setColor(Color.argb(248, 18, 21, 33))
            setStroke((1.5f * density).toInt(), accentColorArgb)
        }
        elevation = 14f * density

        // Header row
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pairSummary = TextView(context).apply {
            textSize = 14.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }
        header.addView(pairSummary)

        val swapBtn = makeButton("⇄ Invertir", Color.rgb(37, 41, 60), Color.WHITE) {
            val tmp = selectedSource
            selectedSource = selectedTarget
            selectedTarget = tmp
            refreshChips()
        }
        header.addView(swapBtn)
        addView(header)

        addView(makeSectionLabel("Idioma origen"))
        sourceRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        addView(wrapHorizontalScroll(sourceRow))

        addView(makeSectionLabel("Idioma destino"))
        targetRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        addView(wrapHorizontalScroll(targetRow))

        // Footer buttons
        val footer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        val cancelBtn = makeButton("Cancelar", Color.rgb(37, 41, 60), Color.rgb(203, 213, 225)) {
            onDismiss()
        }
        val applyBtn = makeButton("Aplicar y traducir", accentColorArgb, contrastOn(accentColorArgb)) {
            onApply(selectedSource, selectedTarget)
        }
        (cancelBtn.layoutParams as? MarginLayoutParams)?.marginEnd = (8 * density).toInt()
        footer.addView(cancelBtn)
        footer.addView(applyBtn)
        addView(footer)

        refreshChips()
    }

    private fun refreshChips() {
        pairSummary.text =
            "${SupportedLanguages.displayNameFor(selectedSource)} → ${SupportedLanguages.displayNameFor(selectedTarget)}"
        populateRow(sourceRow, selectedSource) { code ->
            selectedSource = code
            refreshChips()
        }
        populateRow(targetRow, selectedTarget) { code ->
            selectedTarget = code
            refreshChips()
        }
    }

    private fun populateRow(container: LinearLayout, selectedCode: String, onSelect: (String) -> Unit) {
        container.removeAllViews()
        for (lang in SupportedLanguages.all) {
            val isSelected = lang.code == selectedCode
            val chip = TextView(context).apply {
                text = "${lang.code.uppercase()} · ${lang.displayName}"
                textSize = 12.5f
                typeface = if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (isSelected) Color.WHITE else Color.rgb(203, 213, 225))
                val h = (10 * density).toInt()
                val v = (6 * density).toInt()
                setPadding(h, v, h, v)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * density
                    setColor(if (isSelected) Color.rgb(109, 40, 217) else Color.rgb(30, 34, 51))
                    setStroke(
                        (1 * density).toInt(),
                        if (isSelected) Color.rgb(167, 139, 250) else Color.rgb(51, 65, 85),
                    )
                }
                layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginEnd = (6 * density).toInt()
                }
                setOnClickListener { onSelect(lang.code) }
            }
            container.addView(chip)
        }
    }

    private fun wrapHorizontalScroll(content: LinearLayout): HorizontalScrollView =
        HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, (4 * density).toInt(), 0, (4 * density).toInt())
            addView(content)
        }

    private fun makeSectionLabel(label: String): TextView = TextView(context).apply {
        text = label
        textSize = 12f
        setTextColor(Color.rgb(148, 163, 184))
        setPadding(0, (10 * density).toInt(), 0, (2 * density).toInt())
    }

    private fun makeButton(label: String, bgColor: Int, fgColor: Int, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fgColor)
            val h = (12 * density).toInt()
            val v = (7 * density).toInt()
            setPadding(h, v, h, v)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * density
                setColor(bgColor)
            }
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = (6 * density).toInt()
            }
            setOnClickListener { onClick() }
        }

    private fun contrastOn(bg: Int): Int {
        val lum = 0.2126 * Color.red(bg) + 0.7152 * Color.green(bg) + 0.0722 * Color.blue(bg)
        return if (lum > 155) Color.rgb(17, 24, 39) else Color.WHITE
    }
}
