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
import android.view.View
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainDirection
import com.curtaintranslator.shared.model.TranslatedBlock

/**
 * Window A: Seamless in-place translation canvas.
 * - Draws borderless background-matched patches (zero containers/strokes) so original text is cleanly
 *   hidden and replaced with native Roboto typography matching original size, color, and bold weight.
 * - Supports both 100% solid opaque mode (Window A sized strictly to the translated clip region)
 *   and full-screen touch-passthrough mode (clipped in GPU via canvas.clipRect).
 */
class CurtainTranslationView(context: Context) : View(context) {

    private var blocks: List<TranslatedBlock> = emptyList()
    private var curtainY: Float = 900f
    private var screenHeightPx: Float = 2400f
    private var direction: CurtainDirection = CurtainDirection.ABOVE_TRANSLATED
    private var bandHeightPx: Float = 480f
    private var solidWindowMode: Boolean = true
    private val screenOffset = IntArray(2)

    private val density = resources.displayMetrics.density
    private val regularTypeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val boldTypeface = Typeface.create("sans-serif-medium", Typeface.BOLD)

    private val eraseBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val dividerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
        color = Color.argb(65, 139, 92, 246)
    }

    private val dividerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = Color.rgb(167, 139, 250)
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
    }

    private val tempRect = RectF()

    fun setTranslatedBlocks(newBlocks: List<TranslatedBlock>) {
        blocks = newBlocks
        invalidate()
    }

    fun clearBlocks() {
        if (blocks.isNotEmpty()) {
            blocks = emptyList()
            invalidate()
        }
    }

    fun updateCurtain(
        newCurtainY: Float,
        newScreenHeightPx: Float,
        newDirection: CurtainDirection,
        newBandHeightPx: Float,
        isSolidWindowMode: Boolean,
    ) {
        curtainY = newCurtainY
        screenHeightPx = newScreenHeightPx
        direction = newDirection
        bandHeightPx = newBandHeightPx
        solidWindowMode = isSolidWindowMode
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        // Map physical screen-space OCR coordinates cleanly into this window's local coordinates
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

        if (clipBottomLocal > clipTopLocal && blocks.isNotEmpty()) {
            canvas.save()
            canvas.clipRect(0f, clipTopLocal, viewWidth, clipBottomLocal)

            // Generous borderless erase margins so NO original glyph tails (like "ns" or descenders) peek out
            val eraseLeftPad = 4f * density
            val eraseRightPad = 10f * density
            val eraseTopPad = 4f * density
            val eraseBottomPad = 6f * density

            for (block in blocks) {
                if (block.translatedText.trim().equals(block.originalText.trim(), ignoreCase = true)) {
                    continue
                }

                val origLeft = block.bounds.left - offsetX
                val origTop = block.bounds.top - offsetY
                val origRight = block.bounds.right - offsetX
                val origBottom = block.bounds.bottom - offsetY

                if (origBottom + eraseBottomPad <= clipTopLocal || origTop - eraseTopPad >= clipBottomLocal) {
                    continue
                }

                val eraseLeft = (origLeft - eraseLeftPad).coerceAtLeast(0f)
                val eraseTop = (origTop - eraseTopPad).coerceAtLeast(0f)
                val eraseRight = (origRight + eraseRightPad).coerceAtMost(viewWidth)
                val eraseBottom = (origBottom + eraseBottomPad).coerceAtMost(viewHeight)

                // Match original typography size, weight, and color directly
                textPaint.color = block.textColorArgb
                textPaint.typeface = if (block.isBold) boldTypeface else regularTypeface

                val origBoxW = (origRight - origLeft).coerceAtLeast(24f)
                val origBoxH = (origBottom - origTop).coerceAtLeast(16f)
                // Allow slightly extra width inside the erase area so Spanish wraps cleanly like native text
                val layoutMaxW = (eraseRight - origLeft - 2f * density).toInt().coerceAtLeast(24)

                val targetSizePx = computeNaturalFontSizePx(block, origBoxH)
                val minSizePx = (targetSizePx * 0.76f).coerceAtLeast(10f * density)

                var sizePx = targetSizePx
                var layout = buildStaticLayout(block.translatedText, layoutMaxW, sizePx)
                val maxAllowedHeight = origBoxH + 10f * density
                while (layout.height > maxAllowedHeight && sizePx > minSizePx) {
                    sizePx = (sizePx * 0.92f).coerceAtLeast(minSizePx)
                    layout = buildStaticLayout(block.translatedText, layoutMaxW, sizePx)
                }

                // Seamless borderless background erase covering both original glyphs AND new wrapped text
                val finalEraseBottom = maxOf(eraseBottom, origTop + layout.height + 3f * density)
                    .coerceAtMost(viewHeight)
                val finalEraseRight = maxOf(eraseRight, origLeft + layout.width + 4f * density)
                    .coerceAtMost(viewWidth)

                tempRect.set(eraseLeft, eraseTop, finalEraseRight, finalEraseBottom)
                eraseBgPaint.color = block.backgroundColorArgb
                canvas.drawRect(tempRect, eraseBgPaint)

                // Draw native-style translated text starting cleanly at the original top-left alignment
                val yAdjust = if (layout.height < origBoxH) (origBoxH - layout.height) * 0.35f else 0f
                canvas.save()
                canvas.translate(origLeft.coerceAtLeast(0f), (origTop + yAdjust).coerceAtLeast(0f))
                layout.draw(canvas)
                canvas.restore()
            }

            canvas.restore()
        }

        // Draw crisp curtain boundary divider hairline(s)
        val localCurtainY = (curtainY - offsetY)
        when (direction) {
            CurtainDirection.ABOVE_TRANSLATED -> {
                val y = if (solidWindowMode) (viewHeight - 1.5f * density).coerceAtLeast(0f) else localCurtainY
                drawDividerLine(canvas, viewWidth, y)
            }
            CurtainDirection.BELOW_TRANSLATED -> {
                val y = if (solidWindowMode) (1.5f * density).coerceAtMost(viewHeight) else localCurtainY
                drawDividerLine(canvas, viewWidth, y)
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
        // Android OCR bounding box height tightly wraps glyphs (ascent + descent), matching ~0.94 * lineH
        return (baseLineH * 0.94f).coerceIn(11.5f * density, 32f * density)
    }

    private fun drawDividerLine(canvas: Canvas, viewWidth: Float, y: Float) {
        canvas.drawLine(0f, y, viewWidth, y, dividerGlowPaint)
        canvas.drawLine(0f, y, viewWidth, y, dividerLinePaint)
    }

    private fun buildStaticLayout(text: String, width: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.12f)
            .build()
    }
}
