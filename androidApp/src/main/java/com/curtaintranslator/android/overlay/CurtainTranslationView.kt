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
 * Window A: Full-screen, 100% click-through canvas that renders translated blocks clipped
 * in real time (60-120 FPS) by the curtain position and direction.
 */
class CurtainTranslationView(context: Context) : View(context) {

    private var blocks: List<TranslatedBlock> = emptyList()
    private var curtainY: Float = 800f
    private var direction: CurtainDirection = CurtainDirection.ABOVE_TRANSLATED
    private var bandHeightPx: Float = 420f
    private val screenOffset = IntArray(2)

    private val density = resources.displayMetrics.density

    private val boxBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val boxStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = Color.argb(40, 139, 92, 246)
    }

    private val zoneTintPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.argb(18, 124, 58, 237)
    }

    private val dividerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
        color = Color.argb(65, 139, 92, 246)
    }

    private val dividerLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
        color = Color.rgb(167, 139, 250)
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        isSubpixelText = true
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val tempRect = RectF()

    fun setTranslatedBlocks(newBlocks: List<TranslatedBlock>) {
        blocks = newBlocks
        invalidate()
    }

    fun updateCurtain(
        newCurtainY: Float,
        newDirection: CurtainDirection,
        newBandHeightPx: Float = bandHeightPx,
    ) {
        curtainY = newCurtainY
        direction = newDirection
        bandHeightPx = newBandHeightPx
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val viewWidth = width.toFloat()
        val viewHeight = height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return

        // Compensate for any OEM status-bar window offset so screen-space OCR coords align 1:1
        getLocationOnScreen(screenOffset)
        val offsetX = screenOffset[0].toFloat()
        val offsetY = screenOffset[1].toFloat()

        val localCurtainY = curtainY - offsetY
        val clip = CurtainGeometry.computeTranslatedClip(
            curtainY = localCurtainY,
            screenHeightPx = viewHeight,
            direction = direction,
            bandHeightPx = bandHeightPx,
        )

        if (!clip.isEmpty) {
            canvas.save()
            canvas.clipRect(0f, clip.topPx, viewWidth, clip.bottomPx)

            // Subtle translucent veil so the user immediately sees which half is active
            canvas.drawRect(0f, clip.topPx, viewWidth, clip.bottomPx, zoneTintPaint)

            val padH = 7f * density
            val padV = 4f * density
            val corner = 8f * density

            for (block in blocks) {
                if (block.translatedText.trim().equals(block.originalText.trim(), ignoreCase = true)) {
                    continue
                }
                val left = (block.bounds.left - offsetX - padH).coerceAtLeast(0f)
                val top = (block.bounds.top - offsetY - padV).coerceAtLeast(0f)
                val right = (block.bounds.right - offsetX + padH).coerceAtMost(viewWidth)
                val bottom = (block.bounds.bottom - offsetY + padV).coerceAtMost(viewHeight)

                if (bottom <= clip.topPx || top >= clip.bottomPx) continue
                val boxW = (right - left).coerceAtLeast(16f)
                val boxH = (bottom - top).coerceAtLeast(16f)

                tempRect.set(left, top, right, bottom)
                boxBgPaint.color = block.backgroundColorArgb
                canvas.drawRoundRect(tempRect, corner, corner, boxBgPaint)
                canvas.drawRoundRect(tempRect, corner, corner, boxStrokePaint)

                drawFittedText(
                    canvas = canvas,
                    text = block.translatedText,
                    left = left + 4f * density,
                    top = top + 2f * density,
                    maxWidth = (boxW - 8f * density).toInt().coerceAtLeast(12),
                    maxHeight = (boxH - 4f * density).coerceAtLeast(12f),
                    estimatedLines = block.estimatedLineCount,
                    textColor = block.textColorArgb,
                )
            }

            canvas.restore()
        }

        // Draw crisp curtain boundary line(s)
        when (direction) {
            CurtainDirection.ABOVE_TRANSLATED, CurtainDirection.BELOW_TRANSLATED -> {
                drawDividerLine(canvas, viewWidth, localCurtainY)
            }
            CurtainDirection.BAND_ONLY -> {
                drawDividerLine(canvas, viewWidth, clip.topPx)
                drawDividerLine(canvas, viewWidth, clip.bottomPx)
            }
        }
    }

    private fun drawDividerLine(canvas: Canvas, viewWidth: Float, y: Float) {
        canvas.drawLine(0f, y, viewWidth, y, dividerGlowPaint)
        canvas.drawLine(0f, y, viewWidth, y, dividerLinePaint)
    }

    private fun drawFittedText(
        canvas: Canvas,
        text: String,
        left: Float,
        top: Float,
        maxWidth: Int,
        maxHeight: Float,
        estimatedLines: Int,
        textColor: Int,
    ) {
        textPaint.color = textColor
        val minSizePx = 9.5f * density
        val approxLineH = (maxHeight / estimatedLines.coerceAtLeast(1))
        var sizePx = (approxLineH * 0.78f).coerceIn(minSizePx, 28f * density)

        var layout = buildStaticLayout(text, maxWidth, sizePx)
        while (layout.height > maxHeight && sizePx > minSizePx) {
            sizePx = (sizePx * 0.88f).coerceAtLeast(minSizePx)
            layout = buildStaticLayout(text, maxWidth, sizePx)
        }

        val yOffset = ((maxHeight - layout.height) * 0.5f).coerceAtLeast(0f)
        canvas.save()
        canvas.translate(left, top + yOffset)
        canvas.clipRect(0f, 0f, maxWidth.toFloat(), maxHeight)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun buildStaticLayout(text: String, width: Int, textSizePx: Float): StaticLayout {
        textPaint.textSize = textSizePx
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(0f, 1.05f)
            .build()
    }
}
