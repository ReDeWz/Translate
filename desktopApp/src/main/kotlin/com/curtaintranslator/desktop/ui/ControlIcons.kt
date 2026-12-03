package com.curtaintranslator.desktop.ui

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon

internal enum class Glyph {
    CURTAIN, MONITOR, LANGUAGES, SLIDERS, VIDEO, KEYBOARD, MOON, BOOK, CENTER, SCAN, PLAY,
    STOP, REFRESH, SWAP, UP, DOWN, BAND, CROP, PALETTE, FOLDER, CHEVRON, CHECK, DOT;

    fun icon(size: Int = 16, tint: Color? = null): Icon = object : Icon {
        override fun getIconWidth(): Int = size
        override fun getIconHeight(): Int = size

        override fun paintIcon(c: Component, g: Graphics, x: Int, y: Int) {
            val p = g.create(x, y, size, size) as Graphics2D
            p.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            p.scale(size / 24.0, size / 24.0)
            p.stroke = BasicStroke(1.7f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            p.color = tint ?: c.foreground
            fun line(vararg points: Int, closed: Boolean = false) {
                val path = Path2D.Float()
                path.moveTo(points[0].toFloat(), points[1].toFloat())
                for (i in 2 until points.size step 2) path.lineTo(points[i].toFloat(), points[i + 1].toFloat())
                if (closed) path.closePath()
                p.draw(path)
            }
            fun rect(x: Int, y: Int, w: Int, h: Int, r: Int = 3) =
                p.draw(RoundRectangle2D.Float(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat(), r.toFloat(), r.toFloat()))
            fun circle(x: Int, y: Int, r: Int) = p.draw(Ellipse2D.Float(x.toFloat(), y.toFloat(), r.toFloat(), r.toFloat()))

            when (this@Glyph) {
                CURTAIN -> { rect(4, 4, 16, 16, 4); line(2, 12, 22, 12); line(8, 8, 16, 8); line(8, 16, 12, 16) }
                MONITOR -> { rect(3, 4, 18, 12); line(12, 16, 12, 20); line(8, 20, 16, 20) }
                LANGUAGES -> {
                    line(3, 6, 14, 6); line(8, 3, 8, 6); line(11, 6, 9, 11, 4, 15); line(5, 9, 7, 12, 11, 15)
                    line(13, 20, 17, 10, 21, 20); line(15, 17, 19, 17)
                }
                SLIDERS -> {
                    line(3, 6, 7, 6); line(10, 6, 21, 6); line(7, 3, 7, 9)
                    line(3, 12, 15, 12); line(18, 12, 21, 12); line(15, 9, 15, 15)
                    line(3, 18, 8, 18); line(11, 18, 21, 18); line(8, 15, 8, 21)
                }
                VIDEO -> { rect(3, 6, 12, 12); line(15, 10, 21, 7, 21, 17, 15, 14) }
                KEYBOARD -> {
                    rect(2, 5, 20, 14, 4)
                    for (dx in listOf(6, 10, 14, 18)) line(dx, 9, dx, 9)
                    line(6, 13, 6, 13); line(9, 15, 15, 15); line(18, 13, 18, 13)
                }
                MOON -> p.draw(Path2D.Float().apply {
                    moveTo(11f, 3f)
                    curveTo(8f, 11f, 13f, 16f, 21f, 13f)
                    curveTo(20f, 20f, 12f, 24f, 6f, 18f)
                    curveTo(1f, 13f, 4f, 5f, 11f, 3f)
                })
                BOOK -> {
                    line(12, 7, 8, 5, 3, 5, 3, 18, 8, 18, 12, 20, 16, 18, 21, 18, 21, 5, 16, 5, 12, 7, 12, 20)
                }
                CENTER -> { circle(5, 5, 14); circle(9, 9, 6); line(12, 2, 12, 5); line(12, 19, 12, 22); line(2, 12, 5, 12); line(19, 12, 22, 12) }
                SCAN -> {
                    line(4, 8, 4, 4, 8, 4); line(16, 4, 20, 4, 20, 8); line(4, 16, 4, 20, 8, 20)
                    line(16, 20, 20, 20, 20, 16); line(3, 12, 21, 12)
                }
                PLAY -> line(8, 4, 20, 12, 8, 20, closed = true)
                STOP -> rect(6, 6, 12, 12)
                REFRESH -> { p.drawArc(4, 4, 16, 16, 38, 296); line(20, 4, 20, 9, 15, 9) }
                SWAP -> { line(4, 8, 20, 8); line(16, 4, 20, 8, 16, 12); line(20, 16, 4, 16); line(8, 12, 4, 16, 8, 20) }
                UP -> { line(12, 20, 12, 4); line(6, 10, 12, 4, 18, 10) }
                DOWN -> { line(12, 4, 12, 20); line(6, 14, 12, 20, 18, 14) }
                BAND -> { line(4, 5, 20, 5); rect(4, 9, 16, 6); line(4, 19, 20, 19) }
                CROP -> { line(6, 2, 6, 18, 22, 18); line(2, 6, 18, 6, 18, 22) }
                PALETTE -> { rect(4, 4, 16, 16, 6); circle(7, 7, 2); circle(14, 7, 2); circle(7, 14, 2); circle(14, 14, 2) }
                FOLDER -> line(3, 6, 10, 6, 12, 8, 21, 8, 21, 19, 3, 19, closed = true)
                CHEVRON -> line(6, 9, 12, 15, 18, 9)
                CHECK -> line(5, 12, 10, 17, 19, 7)
                DOT -> p.fill(Ellipse2D.Float(5f, 5f, 14f, 14f))
            }
            p.dispose()
        }
    }
}
