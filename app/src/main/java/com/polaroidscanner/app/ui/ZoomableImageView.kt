package com.polaroidscanner.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

/**
 * Simple pinch-to-zoom, drag-to-pan, and double-tap-reset ImageView for inspecting scanned Polaroids.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    private val drawMatrix = Matrix()
    private var currentZoom = 1.0f
    private var panX = 0f
    private var panY = 0f
    private var baseScale = 1.0f
    private var bmpW = 0f
    private var bmpH = 0f

    private var lastX = 0f
    private var lastY = 0f
    private var isDragging = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val old = currentZoom
                val next = (old * detector.scaleFactor).coerceIn(1.0f, 5.0f)
                val factor = next / old
                val fx = detector.focusX - width * 0.5f
                val fy = detector.focusY - height * 0.5f
                panX = (panX - fx) * factor + fx
                panY = (panY - fy) * factor + fy
                currentZoom = next
                clampAndApply()
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (currentZoom > 1.2f) {
                    resetZoom()
                } else {
                    currentZoom = 2.5f
                    val fx = e.x - width * 0.5f
                    val fy = e.y - height * 0.5f
                    panX = -fx * 1.5f
                    panY = -fy * 1.5f
                    clampAndApply()
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        bmpW = bm?.width?.toFloat() ?: 0f
        bmpH = bm?.height?.toFloat() ?: 0f
        resetZoom()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        computeBaseScale()
        clampAndApply()
    }

    fun resetZoom() {
        currentZoom = 1.0f
        panX = 0f
        panY = 0f
        computeBaseScale()
        clampAndApply()
    }

    private fun computeBaseScale() {
        if (width <= 0 || height <= 0 || bmpW <= 0f || bmpH <= 0f) return
        baseScale = min(width / bmpW, height / bmpH)
    }

    private fun clampAndApply() {
        if (width <= 0 || height <= 0 || bmpW <= 0f || bmpH <= 0f) return
        val totalScale = baseScale * currentZoom
        val drawnW = bmpW * totalScale
        val drawnH = bmpH * totalScale
        val maxPanX = ((drawnW - width) * 0.5f).coerceAtLeast(0f)
        val maxPanY = ((drawnH - height) * 0.5f).coerceAtLeast(0f)
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)

        drawMatrix.reset()
        drawMatrix.postTranslate(-bmpW * 0.5f, -bmpH * 0.5f)
        drawMatrix.postScale(totalScale, totalScale)
        drawMatrix.postTranslate(width * 0.5f + panX, height * 0.5f + panY)
        imageMatrix = drawMatrix
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) return false
        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)

        if (event.pointerCount > 1) {
            isDragging = false
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = event.x
                lastY = event.y
                isDragging = currentZoom > 1.01f
            }

            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    panX += event.x - lastX
                    panY += event.y - lastY
                    lastX = event.x
                    lastY = event.y
                    clampAndApply()
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
            }
        }
        return true
    }
}
