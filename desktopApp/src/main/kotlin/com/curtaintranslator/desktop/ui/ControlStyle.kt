package com.curtaintranslator.desktop.ui

import com.curtaintranslator.shared.model.LanguageOption
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.RadialGradientPaint
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Rectangle
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractButton
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollBar
import javax.swing.JTextArea
import javax.swing.border.EmptyBorder
import javax.swing.plaf.basic.BasicButtonUI
import javax.swing.plaf.basic.BasicCheckBoxUI
import javax.swing.plaf.basic.BasicComboBoxUI
import javax.swing.plaf.basic.BasicComboPopup
import javax.swing.plaf.basic.BasicGraphicsUtils
import javax.swing.plaf.basic.BasicScrollBarUI
import javax.swing.plaf.basic.ComboPopup

internal val bgMain = Color(11, 14, 18)
internal val bgChrome = Color(10, 12, 15)
internal val bgField = Color(9, 15, 22, 185)
internal val bgPopup = Color(17, 23, 30)
internal val borderSubtle = Color(140, 180, 218, 48)
internal val textPrimary = Color(240, 246, 252)
internal val textMuted = Color(166, 183, 199)
private val textDisabled = Color(123, 142, 160)
internal val accentBlue = Color(158, 211, 251)
internal val accentInk = Color(13, 31, 47)
internal val statusGreen = Color(113, 220, 181)
private val blueWash = Color(116, 188, 245, 24)
private val blueSelection = Color(127, 196, 251, 46)
private val blueHover = Color(132, 194, 242, 32)
private val hoverEdge = Color(160, 212, 252, 130)
private val selectedEdge = Color(143, 206, 253, 182)
private val focusBlue = Color(190, 228, 255)
private val transparent = Color(0, 0, 0, 0)

internal fun uiFont(size: Int, style: Int = Font.PLAIN) = Font("Segoe UI", style, size)

internal fun verticalPanel() = JPanel().apply {
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
    isOpaque = false
    alignmentX = Component.LEFT_ALIGNMENT
}

internal fun glassPanel(
    fill: Color = Color(18, 24, 31, 120),
    edge: Color = borderSubtle,
    radius: Int = 14,
): JPanel = object : JPanel() {
    init { isOpaque = false }
    override fun paintComponent(g: Graphics) {
        g.rounded(width, height, radius, fill, edge)
        super.paintComponent(g)
    }
}

internal fun createCard(title: String, glyph: Glyph): JPanel = glassPanel().apply {
    layout = BoxLayout(this, BoxLayout.Y_AXIS)
    alignmentX = Component.LEFT_ALIGNMENT
    border = EmptyBorder(12, 16, 12, 16)
    add(JLabel(title, glyph.icon(18, accentBlue), JLabel.LEADING).apply {
        foreground = textPrimary
        font = uiFont(16, Font.BOLD)
        iconTextGap = 9
        alignmentX = Component.LEFT_ALIGNMENT
    })
    add(Box.createVerticalStrut(9))
}

internal fun subLabel(text: String): JLabel = JLabel(text).apply {
    foreground = textMuted
    font = uiFont(11, Font.BOLD)
    alignmentX = Component.LEFT_ALIGNMENT
}

internal fun eyebrow(text: String): JLabel = subLabel(text).apply {
    foreground = accentBlue
    font = Font(Font.MONOSPACED, Font.BOLD, 11)
}

internal fun bodyText(text: String, rows: Int, size: Int = 12, tint: Color = textMuted): JTextArea =
    JTextArea(text, rows, 0).apply {
        isEditable = false
        isFocusable = false
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        foreground = tint
        font = uiFont(size)
        border = null
        alignmentX = Component.LEFT_ALIGNMENT
    }

private fun Graphics.rounded(w: Int, h: Int, radius: Int, fill: Color, edge: Color) {
    if (w < 2 || h < 2) return
    val p = create() as Graphics2D
    p.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    val shape = RoundRectangle2D.Float(0.5f, 0.5f, (w - 1).toFloat(), (h - 1).toFloat(), radius.toFloat(), radius.toFloat())
    p.color = fill
    p.fill(shape)
    p.color = edge
    p.draw(shape)
    p.dispose()
}

internal fun controlBackdrop(): JPanel = object : JPanel() {
    override fun paintComponent(g: Graphics) {
        super.paintComponent(g)
        val p = g.create() as Graphics2D
        if (width > 0 && height > 0) {
            fun glow(x: Float, y: Float, radius: Float, tint: Color) {
                val end = Color(tint.red, tint.green, tint.blue, 0)
                p.paint = RadialGradientPaint(x, y, radius, floatArrayOf(0f, 1f), arrayOf(tint, end))
                p.fillRect(0, 0, width, height)
            }
            // Soft gradients approximate frosted glass without sampling the desktop or changing the native window.
            glow(width * 0.86f, height * 0.05f, width * 0.60f, Color(54, 112, 163, 125))
            glow(width * 0.15f, height * 0.68f, width * 0.67f, Color(37, 75, 120, 132))
        }
        p.dispose()
    }
}.apply { background = bgMain }

private enum class ButtonLook { PRIMARY, SECONDARY, CHOICE, SWATCH }

internal fun stylePrimaryButton(btn: JButton, glyph: Glyph) = styleButton(btn, ButtonLook.PRIMARY, glyph)
internal fun styleSecondaryButton(btn: JButton, glyph: Glyph? = null) = styleButton(btn, ButtonLook.SECONDARY, glyph)
internal fun styleChoiceButton(btn: JButton, glyph: Glyph? = null) = styleButton(btn, ButtonLook.CHOICE, glyph)
internal fun styleSwatch(btn: JButton, color: Color) {
    styleButton(btn, ButtonLook.SWATCH, null)
    btn.background = color
    btn.preferredSize = Dimension(27, 27)
    btn.accessibleContext.accessibleName = btn.toolTipText
}

private fun styleButton(btn: JButton, look: ButtonLook, glyph: Glyph?) {
    btn.setUI(object : BasicButtonUI() {
        override fun paint(g: Graphics, c: JComponent) {
            val button = c as AbstractButton
            val model = button.model
            val fill = when (look) {
                ButtonLook.PRIMARY -> when {
                    model.isPressed -> Color(117, 184, 235)
                    model.isRollover -> Color(186, 226, 255)
                    else -> accentBlue
                }
                ButtonLook.SWATCH -> button.background
                else -> when {
                    !model.isEnabled -> Color(100, 133, 163, 13)
                    model.isPressed -> Color(127, 196, 251, 65)
                    look == ButtonLook.CHOICE && model.isSelected -> blueSelection
                    model.isRollover -> blueHover
                    else -> blueWash
                }
            }
            val edge = when {
                button.hasFocus() -> focusBlue
                model.isRollover && model.isEnabled -> hoverEdge
                model.isSelected -> selectedEdge
                look == ButtonLook.PRIMARY -> Color(218, 239, 255)
                else -> borderSubtle
            }
            g.rounded(c.width, c.height, 9, fill, edge)
            if (look == ButtonLook.SWATCH && (model.isSelected || button.hasFocus()) && c.width > 6 && c.height > 6) {
                val ring = g.create(2, 2, c.width - 4, c.height - 4)
                ring.rounded(c.width - 4, c.height - 4, 6, transparent, if (button.hasFocus()) focusBlue else bgChrome)
                ring.dispose()
            }
            if (button.hasFocus() && look != ButtonLook.SWATCH) {
                if (look == ButtonLook.PRIMARY) {
                    val ring = g.create(2, 2, c.width - 4, c.height - 4)
                    ring.rounded(c.width - 4, c.height - 4, 6, transparent, accentInk)
                    ring.dispose()
                }
                g.focusUnderline(c.width, c.height, if (look == ButtonLook.PRIMARY) accentInk else focusBlue)
            }
            super.paint(g, c)
        }

        override fun paintText(g: Graphics, b: AbstractButton, rect: Rectangle, text: String) {
            g.font = b.font
            g.color = if (!b.isEnabled) textDisabled else if (look == ButtonLook.PRIMARY) accentInk else accentBlue
            BasicGraphicsUtils.drawStringUnderlineCharAt(
                g, text, b.displayedMnemonicIndex, rect.x + textShiftOffset,
                rect.y + g.fontMetrics.ascent + textShiftOffset,
            )
        }
    })
    btn.apply {
        font = uiFont(if (look == ButtonLook.PRIMARY) 13 else 12, Font.BOLD)
        foreground = if (look == ButtonLook.PRIMARY) accentInk else accentBlue
        isOpaque = false
        isContentAreaFilled = false
        isFocusPainted = true
        isRolloverEnabled = true
        iconTextGap = 7
        icon = glyph?.icon(16)
        disabledIcon = glyph?.icon(16, textDisabled)
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = when (look) {
            ButtonLook.PRIMARY -> EmptyBorder(11, 15, 11, 15)
            ButtonLook.SWATCH -> EmptyBorder(0, 0, 0, 0)
            ButtonLook.CHOICE -> EmptyBorder(7, 4, 7, 4)
            ButtonLook.SECONDARY -> EmptyBorder(8, 10, 8, 10)
        }
    }
}

private fun Graphics.focusUnderline(w: Int, h: Int, tint: Color) {
    val g = create()
    g.color = tint
    g.fillRoundRect(8, h - 4, (w - 16).coerceIn(0, 28), 2, 2, 2)
    g.dispose()
}

internal fun styleCheckBox(cb: JCheckBox) {
    cb.setUI(object : BasicCheckBoxUI() {
        override fun paint(g: Graphics, c: JComponent) {
            val check = c as JCheckBox
            if (check.isEnabled && (check.model.isRollover || check.hasFocus())) {
                g.rounded(c.width, c.height, 7, blueHover, if (check.hasFocus()) focusBlue else hoverEdge)
            }
            super.paint(g, c)
        }
    })
    fun mark(selected: Boolean): Icon = object : Icon {
        override fun getIconWidth() = 17
        override fun getIconHeight() = 17
        override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) {
            val button = c as AbstractButton
            val p = g.create(x, y, 17, 17)
            val color = if (button.isEnabled) accentBlue else textDisabled
            p.rounded(17, 17, 5, if (selected) color else bgField, if (button.hasFocus() || button.model.isRollover) color else Color(99, 132, 160))
            if (selected) Glyph.CHECK.icon(14, accentInk).paintIcon(button, p, 1, 1)
            p.dispose()
        }
    }
    cb.apply {
        icon = mark(false)
        selectedIcon = mark(true)
        disabledIcon = mark(false)
        disabledSelectedIcon = mark(true)
        iconTextGap = 8
        isOpaque = false
        foreground = textPrimary
        font = uiFont(12)
        isFocusPainted = true
        isRolloverEnabled = true
        alignmentX = Component.LEFT_ALIGNMENT
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        border = EmptyBorder(2, 0, 2, 0)
    }
}

internal fun <T> styleCombo(combo: JComboBox<T>) = styleLabeledCombo(combo) { it.toString() }

internal fun styleLangCombo(combo: JComboBox<LanguageOption>) =
    styleLabeledCombo(combo) { "${it.code.uppercase()}  ·  ${it.displayName}" }

internal fun <T> styleLabeledCombo(combo: JComboBox<T>, label: (T) -> String) {
    var hovered = false
    combo.setUI(object : BasicComboBoxUI() {
        override fun createArrowButton(): JButton = JButton(Glyph.CHEVRON.icon(15, accentBlue)).apply {
            isFocusable = false
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            isRolloverEnabled = true
            addChangeListener { combo.repaint() }
            preferredSize = Dimension(27, 29)
        }

        override fun createPopup(): ComboPopup = object : BasicComboPopup(comboBox) {
            init { border = BorderFactory.createLineBorder(Color(59, 81, 103)) }
            override fun configureList() {
                super.configureList()
                list.background = bgPopup
            }
            override fun configureScroller() {
                super.configureScroller()
                styleScrollBar(scroller.verticalScrollBar)
            }
        }

        override fun paint(g: Graphics, c: JComponent) {
            val focused = c.hasFocus()
            val open = isPopupVisible(comboBox)
            val rollover = hovered || arrowButton?.model?.isRollover == true
            val edge = when {
                focused || open -> focusBlue
                rollover -> hoverEdge
                else -> borderSubtle
            }
            g.rounded(c.width, c.height, 9, bgField, edge)
            if (focused && !open) g.focusUnderline(c.width, c.height, focusBlue)
            super.paint(g, c)
        }

        override fun paintCurrentValueBackground(g: Graphics, bounds: Rectangle, hasFocus: Boolean) = Unit
    })
    combo.apply {
        isOpaque = false
        alignmentX = Component.LEFT_ALIGNMENT
        font = uiFont(12)
        foreground = textPrimary
        background = bgPopup
        border = EmptyBorder(1, 1, 1, 1)
        renderer = javax.swing.ListCellRenderer { _, value, index, isSelected, _ ->
            JLabel(value?.let(label).orEmpty()).apply {
                isOpaque = index >= 0
                border = EmptyBorder(6, 10, 6, 8)
                font = combo.font
                background = if (isSelected) Color(38, 66, 91) else bgPopup
                foreground = if (!combo.isEnabled) textDisabled else if (index >= 0 && isSelected) accentBlue else textPrimary
            }
        }
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(e: MouseEvent) { hovered = true; repaint() }
            override fun mouseExited(e: MouseEvent) { hovered = false; repaint() }
        })
        addFocusListener(object : FocusAdapter() {
            override fun focusGained(e: FocusEvent) = repaint()
            override fun focusLost(e: FocusEvent) = repaint()
        })
    }
}

internal fun styleScrollBar(bar: JScrollBar) {
    bar.setUI(object : BasicScrollBarUI() {
        private fun noArrow() = JButton().apply { preferredSize = Dimension(0, 0) }
        override fun createDecreaseButton(orientation: Int) = noArrow()
        override fun createIncreaseButton(orientation: Int) = noArrow()
        override fun paintTrack(g: Graphics, c: JComponent, bounds: Rectangle) = Unit
        override fun paintThumb(g: Graphics, c: JComponent, bounds: Rectangle) {
            if (!c.isEnabled || bounds.isEmpty) return
            val p = g.create(bounds.x + 2, bounds.y + 2, bounds.width - 4, bounds.height - 4)
            val tint = if (isThumbRollover) Color(101, 138, 169) else Color(62, 86, 108)
            p.rounded(bounds.width - 4, bounds.height - 4, 8, tint, tint)
            p.dispose()
        }
    })
    bar.isOpaque = false
    bar.preferredSize = Dimension(12, 12)
    bar.unitIncrement = 20
    bar.blockIncrement = 160
}
