package com.curtaintranslator.desktop.ui

import java.awt.Color
import java.awt.Component
import java.awt.Font
import java.awt.GridLayout
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.border.EmptyBorder

/** Reading surfaces for trying the curtain against dark and light backgrounds. */
internal object ReadingExamples {
    fun obsidian(): JPanel {
        val card = createCard("Zona de prueba rápida · Tema Oscuro (estilo Obsidian)")
        val grid = JPanel(GridLayout(2, 2, 10, 10)).apply {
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
            val box = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.Y_AXIS)
                background = Color(27, 29, 36)
                border = BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(Color(49, 53, 66)),
                    EmptyBorder(12, 14, 12, 14),
                )
            }
            box.add(
                JLabel(title).apply {
                    foreground = Color(244, 244, 248)
                    font = Font("Segoe UI", Font.BOLD, 14)
                    alignmentX = Component.LEFT_ALIGNMENT
                },
            )
            box.add(Box.createVerticalStrut(5))
            box.add(
                JTextArea(desc).apply {
                    isEditable = false
                    lineWrap = true
                    wrapStyleWord = true
                    isOpaque = false
                    foreground = Color(180, 186, 200)
                    font = Font("Segoe UI", Font.PLAIN, 12)
                    alignmentX = Component.LEFT_ALIGNMENT
                },
            )
            grid.add(box)
        }
        card.add(grid)
        return card
    }

    fun lightPaper(): JPanel {
        val card = createCard("Zona de prueba rápida · Modo Lectura Claro")
        val paper = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            background = Color(249, 250, 251)
            border = EmptyBorder(14, 16, 14, 16)
            alignmentX = Component.LEFT_ALIGNMENT
        }
        paper.add(
            JLabel("Chapter 1 — Learning Languages Through Immersive Reading").apply {
                foreground = Color(17, 24, 39)
                font = Font("Segoe UI", Font.BOLD, 15)
                alignmentX = Component.LEFT_ALIGNMENT
            },
        )
        paper.add(Box.createVerticalStrut(6))
        paper.add(
            JTextArea(
                "Drag the translucent curtain down over this paragraph whenever you encounter an unfamiliar expression. " +
                    "Everything above the line adapts to the exact paper background and ink color while everything below stays in the original English text so your brain learns naturally.",
            ).apply {
                isEditable = false
                lineWrap = true
                wrapStyleWord = true
                isOpaque = false
                foreground = Color(55, 65, 81)
                font = Font("Segoe UI", Font.PLAIN, 13)
                alignmentX = Component.LEFT_ALIGNMENT
            },
        )
        card.add(paper)
        return card
    }
}
