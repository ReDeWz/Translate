package com.curtaintranslator.desktop.ui

import java.awt.Color
import java.awt.image.BufferedImage
import javax.swing.JButton
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ControlStyleTest {
    @Test
    fun hoverSelectionAndKeyboardFocusHaveDistinctVisuals() = SwingUtilities.invokeAndWait {
        var focused = false
        val button = object : JButton() {
            override fun hasFocus(): Boolean = focused
        }
        styleChoiceButton(button)
        button.setSize(100, 32)

        fun pixel(x: Int, y: Int): Int {
            val img = BufferedImage(button.width, button.height, BufferedImage.TYPE_INT_RGB)
            val g = img.createGraphics()
            try {
                g.color = Color(14, 17, 21)
                g.fillRect(0, 0, img.width, img.height)
                button.paint(g)
            } finally {
                g.dispose()
            }
            return img.getRGB(x, y)
        }

        val rest = pixel(50, 16)
        button.model.isRollover = true
        val hover = pixel(50, 16)
        assertNotEquals(rest, hover)
        button.model.isRollover = false
        button.isSelected = true
        assertNotEquals(hover, pixel(50, 16))
        val selectedBottom = pixel(20, 28)
        focused = true
        assertNotEquals(selectedBottom, pixel(20, 28))
        focused = false

        button.isEnabled = false
        val disabled = pixel(50, 16)
        button.model.isRollover = true
        assertEquals(disabled, pixel(50, 16))
    }
}
