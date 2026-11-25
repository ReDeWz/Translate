package com.curtaintranslator.android.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.CurtainLineColors
import com.curtaintranslator.shared.model.LineThickness
import com.curtaintranslator.shared.model.TranslatedBlock

/**
 * Window A: Zero-allocation-per-frame seamless in-place translation canvas.
 *
 * Pre-computes every [StaticLayout] and erase rectangle ONCE when new OCR blocks arrive so
 * dragging the curtain up and down runs at pure GPU speed with zero layout churn.
 */
class CurtainTranslationView(context: Context) : View(context) {

    private data class PreparedBlock(
        val eraseLeftScreen: Float,
        val eraseTopScreen: Float,
        val eraseRightScreen: Float,
        val eraseBottomScreen: Float,
        val textXScreen: Float,
        val textYScreen: Float,
        val backgroundColorArgb: Int,
        val layout: StaticLayout,
    )

    private var rawBlocks: List<TranslatedBlock> = emptyList()
    private var preparedBlocks: List<PreparedBlock> = emptyList()
    private var preparedScreenWidthPx: Float = 0f

    private var curtainY: Float = 900f
    private var screenWidthPx: Float = 1080f
    private var screenHeightPx: Float = 2400f
    private var direction: CurtainDirection = CurtainDirection.ABOVE_TRANSLATED
    private var bandHeightPx: Float = 480f
    private var solidWindowMode: Boolean = true
    private var minimalLineOnly: Boolean = false
    private val screenOffset = IntArray(2)

    private val density = resources.displayMetrics.density
    private val regularTypeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val boldTypeface = Typeface.create("sans-serif-medium", Typeface.BOLD)

    private val eraseBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dividerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5.5f * density
        color = Color.argb(60, 167, 139, 250)
    }

    private val dividerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = CurtainLineColors.PURPLE
    }

    private val tempRect = RectF()

    fun setTranslatedBlocks(newBlocks: List<TranslatedBlock>, fullScreenWidthPx: Float) {
        rawBlocks = newBlocks
        screenWidthPx = fullScreenWidthPx.coerceAtLeast(100f)
        rebuildPreparedBlocks()
        invalidate()
    }

    fun clearBlocks() {
        if (rawBlocks.isNotEmpty() || preparedBlocks.isNotEmpty()) {
            rawBlocks = emptyList()
            preparedBlocks = emptyList()
            invalidate()
        }
    }

    fun updateCurtain(
        newCurtainY: Float,
        newScreenWidthPx: Float,
        newScreenHeightPx: Float,
        newDirection: CurtainDirection,
        newBandHeightPx: Float,
        isSolidWindowMode: Boolean,
        isMinimalLineOnly: Boolean,
        lineColorArgb: Int,
        lineThickness: LineThickness,
    ) {
        val widthChanged = newScreenWidthPx > 0f && newScreenWidthPx != preparedScreenWidthPx && rawBlocks.isNotEmpty()
        curtainY = newCurtainY
        screenWidthPx = newScreenWidthPx.coerceAtLeast(100f)
        screenHeightPx = newScreenHeightPx.coerceAtLeast(100f)
        direction = newDirection
        bandHeightPx = newBandHeightPx
        solidWindowMode = isSolidWindowMode
        minimalLineOnly = isMinimalLineOnly

        dividerLinePaint.color = lineColorArgb
        dividerLinePaint.strokeWidth = lineThickness.dp * density
        dividerGlowPaint.color = Color.argb(
            52,
            Color.red(lineColorArgb),
            Color.green(lineColorArgb),
            Color.blue(lineColorArgb),
        )
        dividerGlowPaint.strokeWidth = (lineThickness.dp + 3.2f) * density

        if (widthChanged) {
            rebuildPreparedBlocks()
        }
        invalidate()
    }

    private fun rebuildPreparedBlocks() {
        val maxScreenW = screenWidthPx
        preparedScreenWidthPx = maxScreenW
        if (rawBlocks.isEmpty()) {
            preparedBlocks = emptyList()
            return
        }

        val eraseLeftPad = 4f * density
        val eraseRightPad = 10f * density
        val eraseTopPad = 4f * density
        val eraseBottomPad = 5f * density

        val out = ArrayList<PreparedBlock>(rawBlocks.size)
        for (block in rawBlocks) {
            if (block.translatedText.trim().equals(block.originalText.trim(), ignoreCase = true)) {
                continue
            }

            val origLeft = block.bounds.left
            val origTop = block.bounds.top
            val origRight = block.bounds.right
            val origBottom = block.bounds.bottom
            val origBoxW = (origRight - origLeft).coerceAtLeast(24f)
            val origBoxH = (origBottom - origTop).coerceAtLeast(16f)

            val isSingleLineUi = block.estimatedLineCount <= 1

            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                isSubpixelText = true
                color = block.textColorArgb
                typeface = if (block.isBold) boldTypeface else regularTypeface
            }

            val naturalSizePx = computeNaturalFontSizePx(block, origBoxH)
            val eraseLeft = (origLeft - eraseLeftPad).coerceAtLeast(0f)
            val eraseTop = (origTop - eraseTopPad).coerceAtLeast(0f)
            // Keep single-line buttons/chips tightly bounded so translations never overwrite neighboring controls
            val maxRightAllowed = if (isSingleLineUi) {
                (origRight + 16f * density).coerceAtMost(maxScreenW - 4f * density)
            } else {
                (origRight + eraseRightPad).coerceAtMost(maxScreenW - 4f * density)
            }
            val layoutMaxW = (maxRightAllowed - origLeft).toInt().coerceAtLeast(24)

            val minSizePx = if (isSingleLineUi) {
                (naturalSizePx * 0.62f).coerceAtLeast(9.5f * density)
            } else {
                (naturalSizePx * 0.78f).coerceAtLeast(10.5f * density)
            }
            val maxAllowedHeight = if (isSingleLineUi) {
                origBoxH + 3f * density
            } else {
                origBoxH + 10f * density
            }
            val maxLines = if (isSingleLineUi) 1 else Int.MAX_VALUE

            var sizePx = naturalSizePx
            var layout = buildStaticLayout(paint, block.translatedText, layoutMaxW, sizePx, maxLines)
            while (
                (layout.height > maxAllowedHeight || (isSingleLineUi && isEllipsized(layout))) &&
                sizePx > minSizePx
            ) {
                sizePx = (sizePx * 0.90f).coerceAtLeast(minSizePx)
                layout = buildStaticLayout(paint, block.translatedText, layoutMaxW, sizePx, maxLines)
            }

            val usedTextWidth = maxLineWidth(layout)
            val finalEraseRight = maxOf(origRight + eraseRightPad, origLeft + usedTextWidth + 4f * density)
                .coerceAtMost(maxScreenW)
            val finalEraseBottom = if (isSingleLineUi) {
                maxOf(origBottom + eraseBottomPad, origTop + layout.height + 2f * density)
                    .coerceAtMost(origBottom + 7f * density)
            } else {
                maxOf(origBottom + eraseBottomPad, origTop + layout.height + 3f * density)
            }

            val yAdjust = if (layout.height < origBoxH) (origBoxH - layout.height) * 0.35f else 0f

            out.add(
                PreparedBlock(
                    eraseLeftScreen = eraseLeft,
                    eraseTopScreen = eraseTop,
                    eraseRightScreen = finalEraseRight,
                    eraseBottomScreen = finalEraseBottom,
                    textXScreen = origLeft.coerceAtLeast(0f),
                    textYScreen = (origTop + yAdjust).coerceAtLeast(0f),
                    backgroundColorArgb = block.backgroundColorArgb,
                    layout = layout,
                ),
            )
        }
        preparedBlocks = out
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        getLocationOnScreen(screenOffset)
        val offsetX = screenOffset[0].toFloat()
        val offsetY = screenOffset[1].toFloat()

        val clipScreen = CurtainGeometry.computeTranslatedClip(
            curtainY = curtainY,
            screenHeightPx = screenHeightPx,
            direction = direction,
            bandHeightPx = bandHeightPx,
        )

        val clipTopLocal = (clipScreen.topPx - offsetY).coerceIn(0f, viewHeight)
        val clipBottomLocal = (clipScreen.bottomPx - offsetY).coerceIn(clipTopLocal, viewHeight)

        if (clipBottomLocal > clipTopLocal && preparedBlocks.isNotEmpty()) {
            canvas.save()
            canvas.clipRect(0f, clipTopLocal, viewWidth, clipBottomLocal)

            for (item in preparedBlocks) {
                val top = item.eraseTopScreen - offsetY
                val bottom = item.eraseBottomScreen - offsetY
                if (bottom <= clipTopLocal || top >= clipBottomLocal) continue

                val left = (item.eraseLeftScreen - offsetX).coerceAtLeast(0f)
                val right = (item.eraseRightScreen - offsetX).coerceAtMost(viewWidth)
                tempRect.set(left, top, right, bottom)
                eraseBgPaint.color = item.backgroundColorArgb
                canvas.drawRect(tempRect, eraseBgPaint)

                canvas.save()
                canvas.translate(item.textXScreen - offsetX, item.textYScreen - offsetY)
                item.layout.draw(canvas)
                canvas.restore()
            }

            canvas.restore()
        }

        // In minimal line-only mode, Window B already draws the crisp full-width line (except the second line in BAND_ONLY)
        val localCurtainY = curtainY - offsetY
        when (direction) {
            CurtainDirection.ABOVE_TRANSLATED -> {
                if (!minimalLineOnly) {
                    val y = if (solidWindowMode) (viewHeight - 1.5f * density).coerceAtLeast(0f) else localCurtainY
                    drawDividerLine(canvas, viewWidth, y)
                }
            }
            CurtainDirection.BELOW_TRANSLATED -> {
                if (!minimalLineOnly) {
                    val y = if (solidWindowMode) (1.5f * density).coerceAtMost(viewHeight) else localCurtainY
                    drawDividerLine(canvas, viewWidth, y)
                }
            }
            CurtainDirection.BAND_ONLY -> {
                val topY = if (solidWindowMode) (1.5f * density).coerceAtMost(viewHeight) else clipTopLocal
                val botY = if (solidWindowMode) (viewHeight - 1.5f * density).coerceAtLeast(0f) else clipBottomLocal
                drawDividerLine(canvas, viewWidth, topY)
                drawDividerLine(canvas, viewWidth, botY)
            }
        }
    }

    private fun computeNaturalFontSizePx(block: TranslatedBlock, origBoxH: Float): Float {
        val baseLineH = if (block.averageLineHeightPx > 10f) {
            block.averageLineHeightPx
        } else {
            origBoxH / block.estimatedLineCount.coerceAtLeast(1)
        }
        return (baseLineH * 0.94f).coerceIn(11.5f * density, 32f * density)
    }

    private fun drawDividerLine(canvas: Canvas, viewWidth: Float, y: Float) {
        canvas.drawLine(0f, y, viewWidth, y, dividerGlowPaint)
        canvas.drawLine(0f, y, viewWidth, y, dividerLinePaint)
    }

    private fun buildStaticLayout(
        paint: TextPaint,
        text: String,
        width: Int,
        textSizePx: Float,
        maxLines: Int,
    ): StaticLayout {
        paint.textSize = textSizePx
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.10f)
            .setMaxLines(maxLines)
            .setEllipsize(if (maxLines == 1) TextUtils.TruncateAt.END else null)
            .build()
    }

    private fun isEllipsized(layout: StaticLayout): Boolean =
        layout.lineCount > 0 && layout.getEllipsisCount(layout.lineCount - 1) > 0

    private fun maxLineWidth(layout: StaticLayout): Float {
        var maxW = 0f
        for (i in 0 until layout.lineCount) {
            val w = layout.getLineWidth(i)
            if (w > maxW) maxW = w
        }
        return maxW
    }
}
