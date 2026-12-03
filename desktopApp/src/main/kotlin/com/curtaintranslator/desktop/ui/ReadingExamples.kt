package com.curtaintranslator.desktop.ui

import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.GridLayout
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.border.EmptyBorder

/** Reading surfaces for trying the curtain against dark and light backgrounds. */
internal object ReadingExamples {
    fun obsidian(): JPanel = createCard("Prueba de lectura · tema oscuro", Glyph.MOON).apply {
        val grid = JPanel(GridLayout(2, 2, 7, 7)).apply {
            isOpaque = false
            alignmentX = Component.LEFT_ALIGNMENT
        }
        val samples = listOf(
            "Smart Connections" to "Find related notes and excerpts while writing. Your AI link building assistant works directly inside your local vault.",
            "Extended Graph" to "Extends the features of the core Graph view, display images, manage tags, and filter connections interactively.",
            "Waypoint" to "Easily generate dynamic tables of contents in your folder notes using automatic waypoints that update as you organize.",
            "Contribution Graph" to "Generate an interactive heatmap to visualize and track your daily writing progress and study consistency.",
        )
        for ((title, desc) in samples) {
            grid.add(glassPanel(Color(21, 25, 32), borderSubtle, 8).apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                border = EmptyBorder(7, 10, 6, 10)
                add(JLabel(title).apply {
                    foreground = textPrimary
                    font = uiFont(12, Font.BOLD)
                    alignmentX = Component.LEFT_ALIGNMENT
                })
                add(Box.createVerticalStrut(3))
                add(bodyText(desc, rows = 4, size = 11))
            })
        }
        add(grid)
    }

    fun lightPaper(): JPanel = createCard("Prueba de lectura · tema claro", Glyph.BOOK).apply {
        add(glassPanel(Color(245, 248, 252), Color(207, 220, 234), 8).apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            border = EmptyBorder(8, 11, 8, 11)
            alignmentX = Component.LEFT_ALIGNMENT
            add(JLabel("Chapter 1 — Learning Languages Through Immersive Reading").apply {
                foreground = Color(17, 24, 39)
                font = uiFont(12, Font.BOLD)
                alignmentX = Component.LEFT_ALIGNMENT
            })
            add(Box.createVerticalStrut(4))
            add(bodyText(
                "Drag the translucent curtain down over this paragraph whenever you encounter an unfamiliar expression. " +
                    "Everything above the line adapts to the exact paper background and ink color while everything below stays in the original English text so your brain learns naturally.",
                rows = 4,
                size = 11,
                tint = Color(55, 65, 81),
            ))
        })
    }
}
