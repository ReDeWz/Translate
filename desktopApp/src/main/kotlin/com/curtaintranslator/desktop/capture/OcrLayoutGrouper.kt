package com.curtaintranslator.desktop.capture

import com.curtaintranslator.shared.model.BoundingBox
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class OcrWord(
    val bounds: BoundingBox,
    val text: String,
)

data class OcrRawLine(
    val words: List<OcrWord>,
)

data class OcrTextBlock(
    val bounds: BoundingBox,
    val text: String,
    val lineCount: Int,
    val averageLineHeightPx: Float,
    /** Logical word boxes, in reading order. Do not erase the union of these lines. */
    val lines: List<List<OcrWord>>,
)

/**
 * Pure Kotlin layout reconstruction for Windows.Media.Ocr output:
 * 1. Splits horizontal lines across wide gaps so multi-column cards/sidebars (e.g. Obsidian Plugins)
 *    never merge into broken cross-column bars.
 * 2. Groups vertically adjacent lines belonging to the same paragraph/card description into coherent
 *    multi-line blocks while keeping headings separate from body copy.
 */
object OcrLayoutGrouper {

    private data class LineSegment(
        val bounds: BoundingBox,
        val text: String,
        val height: Float,
        val words: List<OcrWord>,
    )

    private class MutableBlock(first: LineSegment) {
        var left: Float = first.bounds.left
        var top: Float = first.bounds.top
        var right: Float = first.bounds.right
        var bottom: Float = first.bounds.bottom
        var lastLineBottom: Float = first.bounds.bottom
        var lastLineLeft: Float = first.bounds.left
        var lastLineRight: Float = first.bounds.right
        var lastLineHeight: Float = first.height
        var totalHeight: Float = first.height
        var lineCount: Int = 1
        val textLines = mutableListOf(first.text)
        val wordLines = mutableListOf(first.words)

        val avgLineHeight: Float get() = totalHeight / lineCount.coerceAtLeast(1)

        fun append(seg: LineSegment) {
            left = min(left, seg.bounds.left)
            top = min(top, seg.bounds.top)
            right = max(right, seg.bounds.right)
            bottom = max(bottom, seg.bounds.bottom)
            lastLineBottom = seg.bounds.bottom
            lastLineLeft = seg.bounds.left
            lastLineRight = seg.bounds.right
            lastLineHeight = seg.height
            totalHeight += seg.height
            lineCount++
            textLines.add(seg.text)
            wordLines.add(seg.words)
        }

        fun toBlock(): OcrTextBlock = OcrTextBlock(
            bounds = BoundingBox(left, top, right, bottom),
            text = joinLines(textLines),
            lineCount = lineCount,
            averageLineHeightPx = avgLineHeight,
            lines = wordLines.toList(),
        )
    }

    fun groupLines(
        rawLines: List<OcrRawLine>,
        scaleX: Float = 1f,
        scaleY: Float = 1f,
    ): List<OcrTextBlock> {
        if (rawLines.isEmpty()) return emptyList()

        // Step 1: Split each raw OCR line across wide horizontal gaps (columns, cards, nav items)
        val segments = ArrayList<LineSegment>(rawLines.size * 2)
        for (line in rawLines) {
            val scaledWords = line.words
                .filter { it.text.isNotBlank() && it.bounds.isValid }
                .map { w ->
                    OcrWord(
                        bounds = BoundingBox(
                            left = w.bounds.left * scaleX,
                            top = w.bounds.top * scaleY,
                            right = w.bounds.right * scaleX,
                            bottom = w.bounds.bottom * scaleY,
                        ),
                        text = w.text.trim(),
                    )
                }
                .sortedBy { it.bounds.left }

            if (scaledWords.isEmpty()) continue

            val heights = scaledWords.map { it.bounds.height }.sorted()
            val medianH = heights[heights.size / 2].coerceAtLeast(8f)
            val maxWordGap = max(24f, medianH * 2.25f)

            val currentRun = mutableListOf<OcrWord>()
            for (word in scaledWords) {
                if (currentRun.isNotEmpty()) {
                    val prev = currentRun.last()
                    val horizontalGap = word.bounds.left - prev.bounds.right
                    val verticalDrift = abs(word.bounds.centerY - prev.bounds.centerY)
                    if (horizontalGap > maxWordGap || verticalDrift > medianH * 0.85f) {
                        segments.add(buildSegment(currentRun))
                        currentRun.clear()
                    }
                }
                currentRun.add(word)
            }
            if (currentRun.isNotEmpty()) {
                segments.add(buildSegment(currentRun))
            }
        }

        if (segments.isEmpty()) return emptyList()

        // Step 2: Sort top-to-bottom, then left-to-right, and merge coherent paragraph lines
        segments.sortWith(compareBy<LineSegment> { it.bounds.top }.thenBy { it.bounds.left })

        val blocks = mutableListOf<MutableBlock>()
        for (seg in segments) {
            val match = findBestParentBlock(blocks, seg)
            if (match != null) {
                match.append(seg)
            } else {
                blocks.add(MutableBlock(seg))
            }
        }

        return blocks.map { it.toBlock() }.filter { it.text.isNotBlank() }
    }

    private fun findBestParentBlock(blocks: List<MutableBlock>, seg: LineSegment): MutableBlock? {
        var best: MutableBlock? = null
        var bestScore = Float.MAX_VALUE

        for (block in blocks) {
            val vGap = seg.bounds.top - block.lastLineBottom
            val refH = (block.lastLineHeight + seg.height) * 0.5f
            if (vGap < -refH * 0.35f || vGap > refH * 0.92f) continue

            // Keep titles/headings visually separate from smaller body paragraphs
            val heightRatio = min(block.lastLineHeight, seg.height) / max(block.lastLineHeight, seg.height).coerceAtLeast(1f)
            if (heightRatio < 0.78f) continue

            // Must align horizontally in the same column (left-aligned paragraph or centered narrow wrap)
            val leftDelta = abs(seg.bounds.left - block.left)
            val maxLeftDelta = max(22f, refH * 1.6f)
            val horizOverlap = min(block.right, seg.bounds.right) - max(block.left, seg.bounds.left)
            val centersMatch = abs((seg.bounds.left + seg.bounds.right - block.lastLineLeft - block.lastLineRight) / 2) <= refH * 0.65f
            val tightDialogue = centersMatch && vGap <= refH * 0.55f
            if (leftDelta > maxLeftDelta && !tightDialogue) continue
            if (horizOverlap <= 0f) continue

            // Avoid merging short single-word sidebar items ("Links 84", "Navigation 54", "AI 38") into one blob
            if (isShortSidebarOrCounterItem(block.textLines.last()) && isShortSidebarOrCounterItem(seg.text) &&
                (!tightDialogue || seg.text.last().isDigit())) {
                continue
            }

            // Avoid merging wildly wider line into a tiny label/chip
            val blockW = (block.right - block.left).coerceAtLeast(1f)
            val segW = seg.bounds.width.coerceAtLeast(1f)
            if (!tightDialogue && block.lineCount == 1 && segW > blockW * 2.15f && block.textLines.first().split(' ').size <= 3) {
                continue
            }

            val score = vGap.coerceAtLeast(0f) + leftDelta * 0.5f
            if (score < bestScore) {
                bestScore = score
                best = block
            }
        }
        return best
    }

    private fun isShortSidebarOrCounterItem(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length > 26) return false
        val tokens = trimmed.split(WHITESPACE_REGEX)
        // Patterns like "Visualization 197", "Graph 28", "Free 279", "Paid 2", "Official"
        if (tokens.size == 2 && tokens.last().all { it.isDigit() }) return true
        if (tokens.size == 1 && trimmed.length <= 16) return true
        return false
    }

    private fun buildSegment(words: List<OcrWord>): LineSegment {
        var minL = Float.MAX_VALUE
        var minT = Float.MAX_VALUE
        var maxR = Float.MIN_VALUE
        var maxB = Float.MIN_VALUE
        val sb = StringBuilder()
        for ((i, w) in words.withIndex()) {
            if (i > 0) sb.append(' ')
            sb.append(w.text)
            if (w.bounds.left < minL) minL = w.bounds.left
            if (w.bounds.top < minT) minT = w.bounds.top
            if (w.bounds.right > maxR) maxR = w.bounds.right
            if (w.bounds.bottom > maxB) maxB = w.bounds.bottom
        }
        val box = BoundingBox(minL, minT, maxR, maxB)
        return LineSegment(box, sb.toString(), box.height.coerceAtLeast(8f), words.toList())
    }

    private fun joinLines(lines: List<String>): String {
        if (lines.size == 1) return lines[0]
        val sb = StringBuilder()
        for ((idx, line) in lines.withIndex()) {
            val trimmed = line.trim()
            if (idx > 0 && sb.isNotEmpty()) {
                if (sb.endsWith('-') && trimmed.firstOrNull()?.isLetter() == true) {
                    sb.deleteCharAt(sb.length - 1)
                } else {
                    sb.append(' ')
                }
            }
            sb.append(trimmed)
        }
        return sb.toString()
    }

    private val WHITESPACE_REGEX = Regex("\\s+")
}
