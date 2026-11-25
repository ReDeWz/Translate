package com.curtaintranslator.desktop.overlay

import com.curtaintranslator.desktop.capture.MonitorInfo
import com.curtaintranslator.desktop.win32.Win32OverlayBridge
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.CurtainLineColors
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.shared.model.TranslatedBlock
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Line2D
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import javax.swing.JComponent
import javax.swing.JWindow
import javax.swing.SwingUtilities
import kotlin.math.ceil
import kotlin.math.max

/**
 * Window A: Full-monitor, 100%-opaque seamless typography overlay with 100% click-through &
 * scroll-through (`WS_EX_LAYERED | WS_EX_TRANSPARENT`) and `WDA_EXCLUDEFROMCAPTURE`.
 *
 * Pre-computes wrapped text lines and erase rectangles ONCE when new blocks arrive so dragging
 * the curtain line up and down renders smoothly with zero layout churn.
 */
class DesktopCurtainCanvasWindow(
    initialMonitor: MonitorInfo,
) : JWindow(initialMonitor.device.defaultConfiguration) {

    private data class PreparedLine(
        val text: String,
        val baselineY: Float,
    )

    private data class PreparedBlock(
        val eraseLeft: Float,
        val eraseTop: Float,
        val eraseRight: Float,
        val eraseBottom: Float,
        val textX: Float,
        val bgColor: Color,
        val textColor: Color,
        val font: Font,
        val lines: List<PreparedLine>,
    )

    private var monitor: MonitorInfo = initialMonitor
    private var rawBlocks: List<TranslatedBlock> = emptyList()
    private var preparedBlocks: List<PreparedBlock> = emptyList()
    private var preparedWidthPx: Float = initialMonitor.logicalWidth.toFloat()

    private var curtainY: Float = initialMonitor.logicalHeight * 0.48f
    private var direction: CurtainDirection = CurtainDirection.ABOVE_TRANSLATED
    private var bandHeightPx: Float = initialMonitor.logicalHeight * 0.24f
    private var minimalLineOnly: Boolean = false
    private var lineColorArgb: Int = CurtainLineColors.PURPLE
    private var lineThickness: LineThickness = LineThickness.MEDIUM

    private val measureContextImg = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
    private val canvas = CurtainCanvasComponent()

    init {
        isAlwaysOnTop = true
        focusableWindowState = false
        background = Color(0, 0, 0, 0)
        contentPane = canvas
        bounds = initialMonitor.logicalBounds
    }

    fun attachToMonitor(newMonitor: MonitorInfo) {
        monitor = newMonitor
        bounds = newMonitor.logicalBounds
        if (rawBlocks.isNotEmpty() && newMonitor.logicalWidth.toFloat() != preparedWidthPx) {
            rebuildPreparedBlocks()
        }
        if (isVisible) {
            Win32OverlayBridge.applyClickThroughOverlay(this)
        }
        canvas.repaint()
    }

    fun showOverlay() {
        bounds = monitor.logicalBounds
        isVisible = true
        Win32OverlayBridge.applyClickThroughOverlay(this)
        SwingUtilities.invokeLater {
            if (isVisible) {
                Win32OverlayBridge.applyClickThroughOverlay(this)
            }
        }
    }

    fun hideOverlay() {
        isVisible = false
    }

    fun setTranslatedBlocks(blocks: List<TranslatedBlock>) {
        rawBlocks = blocks
        rebuildPreparedBlocks()
        canvas.repaint()
    }

    fun clearBlocks() {
        if (rawBlocks.isNotEmpty() || preparedBlocks.isNotEmpty()) {
            rawBlocks = emptyList()
            preparedBlocks = emptyList()
            canvas.repaint()
        }
    }

    fun updateCurtain(
        newCurtainY: Float,
        newDirection: CurtainDirection,
        newBandHeightPx: Float,
        isMinimalLineOnly: Boolean,
        newLineColorArgb: Int,
        newLineThickness: LineThickness,
    ) {
        curtainY = newCurtainY
        direction = newDirection
        bandHeightPx = newBandHeightPx
        minimalLineOnly = isMinimalLineOnly
        lineColorArgb = newLineColorArgb
        lineThickness = newLineThickness
        canvas.repaint()
    }

    private fun rebuildPreparedBlocks() {
        val screenW = monitor.logicalWidth.toFloat().coerceAtLeast(100f)
        preparedWidthPx = screenW
        if (rawBlocks.isEmpty()) {
            preparedBlocks = emptyList()
            return
        }

        val mg = measureContextImg.createGraphics()
        try {
            mg.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            mg.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)

            val eraseLeftPad = 4f
            val eraseRightPad = 8f
            val eraseTopPad = 3f
            val eraseBottomPad = 4f

            val out = ArrayList<PreparedBlock>(rawBlocks.size)
            for (block in rawBlocks) {
                if (block.translatedText.trim().equals(block.originalText.trim(), ignoreCase = true)) {
                    continue
                }
                val origLeft = block.bounds.left
                val origTop = block.bounds.top
                val origRight = block.bounds.right
                val origBottom = block.bounds.bottom
                val origBoxH = (origBottom - origTop).coerceAtLeast(12f)
                val isSingleLineUi = block.estimatedLineCount <= 1

                val baseLineH = if (block.averageLineHeightPx > 8f) {
                    block.averageLineHeightPx
                } else {
                    origBoxH / block.estimatedLineCount.coerceAtLeast(1)
                }
                val naturalSizePx = (baseLineH * 0.96f).coerceIn(11f, 44f)
                val minSizePx = if (isSingleLineUi) {
                    (naturalSizePx * 0.68f).coerceAtLeast(9.5f)
                } else {
                    (naturalSizePx * 0.80f).coerceAtLeast(10.5f)
                }

                val maxRightAllowed = if (isSingleLineUi) {
                    (origRight + 22f).coerceAtMost(screenW - 4f)
                } else {
                    (origRight + 14f).coerceAtMost(screenW - 4f)
                }
                val maxWrapWidth = (maxRightAllowed - origLeft).coerceAtLeast(24f)
                val maxAllowedH = if (isSingleLineUi) origBoxH + 4f else origBoxH + 12f
                val fontStyle = if (block.isBold) Font.BOLD else Font.PLAIN

                var sizePx = naturalSizePx
                var chosenFont = Font("Segoe UI", fontStyle, 14).deriveFont(sizePx)
                var wrapped = layoutText(mg, chosenFont, block.translatedText, maxWrapWidth, isSingleLineUi)

                while (
                    (wrapped.totalHeight > maxAllowedH || (isSingleLineUi && wrapped.truncated)) &&
                    sizePx > minSizePx
                ) {
                    sizePx = (sizePx * 0.90f).coerceAtLeast(minSizePx)
                    chosenFont = Font("Segoe UI", fontStyle, 14).deriveFont(sizePx)
                    wrapped = layoutText(mg, chosenFont, block.translatedText, maxWrapWidth, isSingleLineUi)
                }

                val eraseLeft = (origLeft - eraseLeftPad).coerceAtLeast(0f)
                val eraseTop = (origTop - eraseTopPad).coerceAtLeast(0f)
                val finalEraseRight = max(origRight + eraseRightPad, origLeft + wrapped.maxLineWidth + 5f)
                    .coerceAtMost(screenW)
                val finalEraseBottom = if (isSingleLineUi) {
                    max(origBottom + eraseBottomPad, origTop + wrapped.totalHeight + 2f)
                        .coerceAtMost(origBottom + 8f)
                } else {
                    max(origBottom + eraseBottomPad, origTop + wrapped.totalHeight + 3f)
                }

                val yAdjust = if (wrapped.totalHeight < origBoxH) (origBoxH - wrapped.totalHeight) * 0.35f else 0f
                val baseY = (origTop + yAdjust).coerceAtLeast(0f)
                val positionedLines = wrapped.lines.mapIndexed { idx, txt ->
                    PreparedLine(
                        text = txt,
                        baselineY = baseY + wrapped.ascent + idx * wrapped.lineStep,
                    )
                }

                out.add(
                    PreparedBlock(
                        eraseLeft = eraseLeft,
                        eraseTop = eraseTop,
                        eraseRight = finalEraseRight,
                        eraseBottom = finalEraseBottom,
                        textX = origLeft.coerceAtLeast(0f),
                        bgColor = opaqueColor(block.backgroundColorArgb),
                        textColor = opaqueColor(block.textColorArgb),
                        font = chosenFont,
                        lines = positionedLines,
                    ),
                )
            }
            preparedBlocks = out
        } finally {
            mg.dispose()
        }
    }

    private data class WrappedResult(
        val lines: List<String>,
        val maxLineWidth: Float,
        val totalHeight: Float,
        val ascent: Float,
        val lineStep: Float,
        val truncated: Boolean,
    )

    private fun layoutText(
        g: Graphics2D,
        font: Font,
        text: String,
        maxWidth: Float,
        singleLine: Boolean,
    ): WrappedResult {
        val fm: FontMetrics = g.getFontMetrics(font)
        val ascent = fm.ascent.toFloat()
        val lineStep = (fm.height * 1.06f).coerceAtLeast(ascent + fm.descent)

        if (singleLine) {
            val fullW = fm.stringWidth(text).toFloat()
            if (fullW <= maxWidth) {
                return WrappedResult(
                    lines = listOf(text),
                    maxLineWidth = fullW,
                    totalHeight = lineStep,
                    ascent = ascent,
                    lineStep = lineStep,
                    truncated = false,
                )
            }
            val ellipsized = ellipsize(text, fm, maxWidth)
            return WrappedResult(
                lines = listOf(ellipsized),
                maxLineWidth = fm.stringWidth(ellipsized).toFloat(),
                totalHeight = lineStep,
                ascent = ascent,
                lineStep = lineStep,
                truncated = true,
            )
        }

        val words = text.trim().split(WHITESPACE_REGEX)
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        var maxW = 0f

        for (word in words) {
            if (current.isEmpty()) {
                current.append(word)
            } else {
                val candidate = "$current $word"
                if (fm.stringWidth(candidate).toFloat() <= maxWidth) {
                    current.append(' ').append(word)
                } else {
                    val finished = current.toString()
                    lines.add(finished)
                    maxW = max(maxW, fm.stringWidth(finished).toFloat())
                    current = StringBuilder(word)
                }
            }
        }
        if (current.isNotEmpty()) {
            val finished = current.toString()
            lines.add(finished)
            maxW = max(maxW, fm.stringWidth(finished).toFloat())
        }
        if (lines.isEmpty()) {
            lines.add(text)
            maxW = fm.stringWidth(text).toFloat()
        }

        return WrappedResult(
            lines = lines,
            maxLineWidth = maxW,
            totalHeight = ceil(lines.size * lineStep),
            ascent = ascent,
            lineStep = lineStep,
            truncated = false,
        )
    }

    private fun ellipsize(text: String, fm: FontMetrics, maxWidth: Float): String {
        val ellipsis = "…"
        val ellW = fm.stringWidth(ellipsis)
        if (ellW >= maxWidth) return ellipsis
        var end = text.length
        while (end > 1 && fm.stringWidth(text.substring(0, end)) + ellW > maxWidth) {
            end--
        }
        return text.substring(0, end).trimEnd() + ellipsis
    }

    private inner class CurtainCanvasComponent : JComponent() {
        init {
            isOpaque = false
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                // Wipe full window transparent first so curtain drag leaves zero ghost artifacts
                g2.composite = AlphaComposite.Clear
                g2.fillRect(0, 0, width, height)
                g2.composite = AlphaComposite.SrcOver

                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)

                val w = width.toFloat()
                val h = height.toFloat()
                if (w <= 0f || h <= 0f) return

                val clip = CurtainGeometry.computeTranslatedClip(
                    curtainY = curtainY,
                    screenHeightPx = h,
                    direction = direction,
                    bandHeightPx = bandHeightPx,
                )

                if (!clip.isEmpty && preparedBlocks.isNotEmpty()) {
                    val savedClip = g2.clip
                    g2.clip(Rectangle2D.Float(0f, clip.topPx, w, clip.heightPx))

                    for (block in preparedBlocks) {
                        if (block.eraseBottom <= clip.topPx || block.eraseTop >= clip.bottomPx) continue
                        g2.color = block.bgColor
                        g2.fill(
                            Rectangle2D.Float(
                                block.eraseLeft,
                                block.eraseTop,
                                (block.eraseRight - block.eraseLeft).coerceAtLeast(1f),
                                (block.eraseBottom - block.eraseTop).coerceAtLeast(1f),
                            ),
                        )
                        g2.color = block.textColor
                        g2.font = block.font
                        for (line in block.lines) {
                            g2.drawString(line.text, block.textX, line.baselineY)
                        }
                    }

                    g2.clip = savedClip
                }

                // Draw glowing curtain line (in minimalLineOnly mode Window B draws the primary interactive line)
                when (direction) {
                    CurtainDirection.ABOVE_TRANSLATED, CurtainDirection.BELOW_TRANSLATED -> {
                        if (!minimalLineOnly) {
                            drawDividerLine(g2, w, curtainY)
                        }
                    }
                    CurtainDirection.BAND_ONLY -> {
                        drawDividerLine(g2, w, clip.topPx)
                        drawDividerLine(g2, w, clip.bottomPx)
                    }
                }
            } finally {
                g2.dispose()
            }
        }

        private fun drawDividerLine(g2: Graphics2D, w: Float, y: Float) {
            val baseColor = opaqueColor(lineColorArgb)
            val glowColor = Color(baseColor.red, baseColor.green, baseColor.blue, 58)
            g2.color = glowColor
            g2.stroke = BasicStroke(lineThickness.dp + 3.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER)
            g2.draw(Line2D.Float(0f, y, w, y))

            g2.color = baseColor
            g2.stroke = BasicStroke(lineThickness.dp, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER)
            g2.draw(Line2D.Float(0f, y, w, y))
        }
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")

        private fun opaqueColor(argb: Int): Color =
            Color((argb ushr 16) and 0xFF, (argb ushr 8) and 0xFF, argb and 0xFF, 255)
    }
}
