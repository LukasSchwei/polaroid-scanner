package com.polaroidscanner.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Clean 88:107 Polaroid framing guide with warm gold corner brackets.
 */
class FramingGuideView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 246, 242, 235)
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
    }

    private val chinLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, 246, 242, 235)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val bracketShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4CA64")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val frameRect = RectF()
    private var topMarginPx: Float = 100f * density
    private var bottomMarginPx: Float = 170f * density

    fun setSafeVerticalBounds(topPx: Float, bottomPx: Float) {
        val nextTop = topPx.coerceAtLeast(48f * density)
        val nextBottom = bottomPx.coerceAtLeast(120f * density)
        if (nextTop != topMarginPx || nextBottom != bottomMarginPx) {
            topMarginPx = nextTop
            bottomMarginPx = nextBottom
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        val ratio = 88f / 107f
        val topMargin = topMarginPx
        val bottomMargin = bottomMarginPx
        val availH = (height - topMargin - bottomMargin).coerceAtLeast(120f * density)
        val maxH = availH * 0.88f
        val maxW = width * 0.78f

        val guideW = min(maxW, maxH * ratio)
        val guideH = guideW / ratio

        val left = (width - guideW) * 0.5f
        val top = topMargin + (availH - guideH) * 0.5f
        val right = left + guideW
        val bottom = top + guideH

        frameRect.set(left, top, right, bottom)
        canvas.drawRoundRect(frameRect, 6f * density, 6f * density, framePaint)

        // Subtle inner Polaroid photo bottom hint (~77% down)
        val innerBottom = top + guideH * 0.77f
        canvas.drawLine(left + 14f * density, innerBottom, right - 14f * density, innerBottom, chinLinePaint)

        val b = 24f * density
        fun drawBracket(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
            canvas.drawLine(x1, y1, x2, y2, bracketShadowPaint)
            canvas.drawLine(x1, y1, x3, y3, bracketShadowPaint)
            canvas.drawLine(x1, y1, x2, y2, bracketPaint)
            canvas.drawLine(x1, y1, x3, y3, bracketPaint)
        }

        drawBracket(left, top, left + b, top, left, top + b)
        drawBracket(right, top, right - b, top, right, top + b)
        drawBracket(right, bottom, right - b, bottom, right, bottom - b)
        drawBracket(left, bottom, left + b, bottom, left, bottom - b)
    }
}
