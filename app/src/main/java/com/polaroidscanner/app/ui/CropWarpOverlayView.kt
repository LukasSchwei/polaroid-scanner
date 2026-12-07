package com.polaroidscanner.app.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.polaroidscanner.app.math.CurvedQuad
import com.polaroidscanner.app.math.CurvedQuadMath
import com.polaroidscanner.app.math.CurvedQuadSurface
import com.polaroidscanner.app.math.Point2D
import kotlin.math.hypot
import kotlin.math.min

class CropWarpOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private enum class Handle {
        TL, TR, BR, BL, TOP, RIGHT, BOTTOM, LEFT
    }

    private val density = resources.displayMetrics.density
    private val padPx = 28f * density
    private val cornerRadiusPx = 11.5f * density
    private val midRadiusPx = 9.5f * density
    private val hitRadiusPx = 38f * density
    private val loupeRadiusPx = 58f * density
    private val loupeZoom = 2.5f

    private var previewBitmap: Bitmap? = null
    private var quad: CurvedQuad = CurvedQuad.straight(
        Point2D(0.15, 0.15),
        Point2D(0.85, 0.15),
        Point2D(0.85, 0.85),
        Point2D(0.15, 0.85)
    )

    private val baseImageRect = RectF()
    private val imageRect = RectF()

    // Interactive pinch-to-zoom & pan on the crop canvas
    private var viewZoom = 1.0f
    private var panX = 0f
    private var panY = 0f
    private var isPanning = false
    private var isScaling = false

    private var activeHandle: Handle? = null
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                activeHandle = null
                isPanning = false
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val oldZoom = viewZoom
                val nextZoom = (oldZoom * detector.scaleFactor).coerceIn(1.0f, 4.0f)
                val factor = nextZoom / oldZoom
                val fx = detector.focusX - width * 0.5f
                val fy = detector.focusY - height * 0.5f
                panX = (panX - fx) * factor + fx
                panY = (panY - fy) * factor + fy
                viewZoom = nextZoom
                clampPan()
                updateTransformedImageRect()
                invalidate()
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                resetZoom()
                return true
            }
        }
    )

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(165, 12, 11, 10)
        style = Paint.Style.FILL
    }
    private val borderShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 4.5f * density
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4CA64")
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 246, 242, 235)
        style = Paint.Style.STROKE
        strokeWidth = 1.1f * density
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 5f * density), 0f)
    }
    private val handleHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 12, 11, 10)
        style = Paint.Style.STROKE
        strokeWidth = 5.5f * density
    }
    private val cornerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F7F2EA")
        style = Paint.Style.FILL
    }
    private val cornerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4CA64")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val midFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#1C1A18")
        style = Paint.Style.FILL
    }
    private val midStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EE735C")
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
    }
    private val activeRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(130, 246, 242, 235)
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }
    private val topBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(205, 24, 22, 20)
        style = Paint.Style.FILL
    }
    private val topBadgeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(140, 244, 202, 100)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }
    private val topBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F4CA64")
        textSize = 9.5f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val loupeShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeWidth = 5f * density
    }
    private val loupeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#F6F2EB")
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
    }
    private val loupeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#121110")
        style = Paint.Style.FILL
    }
    private val loupeCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EE735C")
        style = Paint.Style.STROKE
        strokeWidth = 1.15f * density
    }
    private val loupeBoundaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(135, 244, 202, 100)
        style = Paint.Style.STROKE
        strokeWidth = (0.75f * density) / loupeZoom
        pathEffect = DashPathEffect(
            floatArrayOf((3f * density) / loupeZoom, (3f * density) / loupeZoom),
            0f
        )
    }

    private val boundaryPath = Path()
    private val scrimPath = Path()
    private val gridPath = Path()
    private val loupeClipPath = Path()
    private val topBadgeRect = RectF()

    fun setImageAndQuad(bitmap: Bitmap, initialQuad: CurvedQuad) {
        previewBitmap = bitmap
        quad = initialQuad
        activeHandle = null
        viewZoom = 1.0f
        panX = 0f
        panY = 0f
        updateBaseImageRect()
        invalidate()
    }

    fun setQuad(newQuad: CurvedQuad) {
        quad = newQuad
        invalidate()
    }

    fun getQuad(): CurvedQuad = quad

    fun resetZoom() {
        viewZoom = 1.0f
        panX = 0f
        panY = 0f
        updateTransformedImageRect()
        invalidate()
    }

    fun flattenEdges() {
        val mids = CurvedQuadMath.straightMidpoints(quad.tl, quad.tr, quad.br, quad.bl)
        quad = quad.copy(
            top = mids[0],
            right = mids[1],
            bottom = mids[2],
            left = mids[3]
        )
        invalidate()
    }

    fun rotateQuad90() {
        quad = CurvedQuadMath.rotateQuadClockwise(quad)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBaseImageRect()
    }

    private fun updateBaseImageRect() {
        val bmp = previewBitmap ?: return
        val availW = (width - 2f * padPx).coerceAtLeast(10f)
        val availH = (height - 2f * padPx).coerceAtLeast(10f)
        val scale = min(availW / bmp.width, availH / bmp.height)
        val drawW = bmp.width * scale
        val drawH = bmp.height * scale
        val left = (width - drawW) * 0.5f
        val top = (height - drawH) * 0.5f
        baseImageRect.set(left, top, left + drawW, top + drawH)
        updateTransformedImageRect()
    }

    private fun updateTransformedImageRect() {
        if (baseImageRect.isEmpty) return
        val cx = width * 0.5f
        val cy = height * 0.5f
        val left = cx + (baseImageRect.left - cx) * viewZoom + panX
        val top = cy + (baseImageRect.top - cy) * viewZoom + panY
        val right = cx + (baseImageRect.right - cx) * viewZoom + panX
        val bottom = cy + (baseImageRect.bottom - cy) * viewZoom + panY
        imageRect.set(left, top, right, bottom)
    }

    private fun clampPan() {
        if (viewZoom <= 1.01f) {
            panX = 0f
            panY = 0f
            return
        }
        val maxPanX = (baseImageRect.width() * (viewZoom - 1f)) * 0.55f + padPx
        val maxPanY = (baseImageRect.height() * (viewZoom - 1f)) * 0.55f + padPx
        panX = panX.coerceIn(-maxPanX, maxPanX)
        panY = panY.coerceIn(-maxPanY, maxPanY)
    }

    private fun toViewX(nx: Double): Float = imageRect.left + (nx.toFloat() * imageRect.width())
    private fun toViewY(ny: Double): Float = imageRect.top + (ny.toFloat() * imageRect.height())

    private fun toNormX(vx: Float): Double {
        if (imageRect.width() <= 1f) return 0.5
        return ((vx - imageRect.left) / imageRect.width()).toDouble().coerceIn(0.0, 1.0)
    }

    private fun toNormY(vy: Float): Double {
        if (imageRect.height() <= 1f) return 0.5
        return ((vy - imageRect.top) / imageRect.height()).toDouble().coerceIn(0.0, 1.0)
    }

    private fun handlePoint(h: Handle): Point2D = when (h) {
        Handle.TL -> quad.tl
        Handle.TR -> quad.tr
        Handle.BR -> quad.br
        Handle.BL -> quad.bl
        Handle.TOP -> quad.top
        Handle.RIGHT -> quad.right
        Handle.BOTTOM -> quad.bottom
        Handle.LEFT -> quad.left
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = previewBitmap ?: return
        if (baseImageRect.isEmpty) updateBaseImageRect()

        canvas.drawBitmap(bmp, null, imageRect, bitmapPaint)

        val viewQuad = CurvedQuad(
            tl = Point2D(toViewX(quad.tl.x).toDouble(), toViewY(quad.tl.y).toDouble()),
            tr = Point2D(toViewX(quad.tr.x).toDouble(), toViewY(quad.tr.y).toDouble()),
            br = Point2D(toViewX(quad.br.x).toDouble(), toViewY(quad.br.y).toDouble()),
            bl = Point2D(toViewX(quad.bl.x).toDouble(), toViewY(quad.bl.y).toDouble()),
            top = Point2D(toViewX(quad.top.x).toDouble(), toViewY(quad.top.y).toDouble()),
            right = Point2D(toViewX(quad.right.x).toDouble(), toViewY(quad.right.y).toDouble()),
            bottom = Point2D(toViewX(quad.bottom.x).toDouble(), toViewY(quad.bottom.y).toDouble()),
            left = Point2D(toViewX(quad.left.x).toDouble(), toViewY(quad.left.y).toDouble())
        )
        val surface = CurvedQuadSurface(viewQuad)

        buildCurvedBoundaryPath(surface, boundaryPath)

        scrimPath.reset()
        scrimPath.fillType = Path.FillType.EVEN_ODD
        scrimPath.addRect(imageRect, Path.Direction.CW)
        scrimPath.addPath(boundaryPath)
        canvas.drawPath(scrimPath, scrimPaint)

        buildCurvatureGridPath(surface, gridPath)
        canvas.drawPath(gridPath, gridPaint)

        canvas.drawPath(boundaryPath, borderShadowPaint)
        canvas.drawPath(boundaryPath, borderPaint)

        val topMidX = viewQuad.top.x.toFloat().coerceIn(28f * density, width - 28f * density)
        val topMidY = (viewQuad.top.y.toFloat() - 22f * density).coerceAtLeast(16f * density)
        val badgeW = 44f * density
        val badgeH = 17f * density
        topBadgeRect.set(
            topMidX - badgeW * 0.5f,
            topMidY - badgeH * 0.5f,
            topMidX + badgeW * 0.5f,
            topMidY + badgeH * 0.5f
        )
        canvas.drawRoundRect(topBadgeRect, 9f * density, 9f * density, topBadgeBgPaint)
        canvas.drawRoundRect(topBadgeRect, 9f * density, 9f * density, topBadgeStrokePaint)
        canvas.drawText("OBEN", topMidX, topMidY + 3.4f * density, topBadgeTextPaint)

        val midHandles = arrayOf(Handle.TOP, Handle.RIGHT, Handle.BOTTOM, Handle.LEFT)
        for (h in midHandles) {
            val pt = handlePoint(h)
            val vx = toViewX(pt.x)
            val vy = toViewY(pt.y)
            if (activeHandle == h) {
                canvas.drawCircle(vx, vy, midRadiusPx + 7f * density, activeRingPaint)
            }
            canvas.drawCircle(vx, vy, midRadiusPx, handleHaloPaint)
            canvas.drawCircle(vx, vy, midRadiusPx, midFillPaint)
            canvas.drawCircle(vx, vy, midRadiusPx, midStrokePaint)
        }

        val cornerHandles = arrayOf(Handle.TL, Handle.TR, Handle.BR, Handle.BL)
        for (h in cornerHandles) {
            val pt = handlePoint(h)
            val vx = toViewX(pt.x)
            val vy = toViewY(pt.y)
            if (activeHandle == h) {
                canvas.drawCircle(vx, vy, cornerRadiusPx + 7f * density, activeRingPaint)
            }
            canvas.drawCircle(vx, vy, cornerRadiusPx, handleHaloPaint)
            canvas.drawCircle(vx, vy, cornerRadiusPx, cornerFillPaint)
            canvas.drawCircle(vx, vy, cornerRadiusPx, cornerStrokePaint)
        }

        val dragging = activeHandle
        if (dragging != null) {
            drawLoupe(canvas, bmp, surface, handlePoint(dragging))
        }
    }

    private fun buildCurvedBoundaryPath(surface: CurvedQuadSurface, path: Path) {
        path.reset()
        val steps = 24
        val start = surface.evaluate(0.0, 0.0)
        path.moveTo(start.x.toFloat(), start.y.toFloat())
        for (i in 1..steps) {
            val p = surface.evaluate(i.toDouble() / steps, 0.0)
            path.lineTo(p.x.toFloat(), p.y.toFloat())
        }
        for (i in 1..steps) {
            val p = surface.evaluate(1.0, i.toDouble() / steps)
            path.lineTo(p.x.toFloat(), p.y.toFloat())
        }
        for (i in 1..steps) {
            val p = surface.evaluate(1.0 - i.toDouble() / steps, 1.0)
            path.lineTo(p.x.toFloat(), p.y.toFloat())
        }
        for (i in 1..steps) {
            val p = surface.evaluate(0.0, 1.0 - i.toDouble() / steps)
            path.lineTo(p.x.toFloat(), p.y.toFloat())
        }
        path.close()
    }

    private fun buildCurvatureGridPath(surface: CurvedQuadSurface, path: Path) {
        path.reset()
        val lines = doubleArrayOf(0.25, 0.5, 0.75)
        val segs = 16
        for (u in lines) {
            val p0 = surface.evaluate(u, 0.0)
            path.moveTo(p0.x.toFloat(), p0.y.toFloat())
            for (i in 1..segs) {
                val p = surface.evaluate(u, i.toDouble() / segs)
                path.lineTo(p.x.toFloat(), p.y.toFloat())
            }
        }
        for (v in lines) {
            val p0 = surface.evaluate(0.0, v)
            path.moveTo(p0.x.toFloat(), p0.y.toFloat())
            for (i in 1..segs) {
                val p = surface.evaluate(i.toDouble() / segs, v)
                path.lineTo(p.x.toFloat(), p.y.toFloat())
            }
        }
    }

    private fun drawLoupe(
        canvas: Canvas,
        bmp: Bitmap,
        viewSurface: CurvedQuadSurface,
        normPt: Point2D
    ) {
        val targetX = toViewX(normPt.x)
        val targetY = toViewY(normPt.y)

        val margin = 16f * density
        val cx = if (targetX < width * 0.5f) {
            width - margin - loupeRadiusPx
        } else {
            margin + loupeRadiusPx
        }
        val cy = margin + loupeRadiusPx

        loupeClipPath.reset()
        loupeClipPath.addCircle(cx, cy, loupeRadiusPx, Path.Direction.CW)

        canvas.save()
        canvas.drawCircle(cx, cy, loupeRadiusPx, loupeBgPaint)
        canvas.clipPath(loupeClipPath)

        canvas.translate(cx, cy)
        canvas.scale(loupeZoom, loupeZoom)
        canvas.translate(-targetX, -targetY)

        canvas.drawBitmap(bmp, null, imageRect, bitmapPaint)
        buildCurvedBoundaryPath(viewSurface, boundaryPath)
        canvas.drawPath(boundaryPath, loupeBoundaryPaint)
        canvas.restore()

        val gap = 2.5f * density
        val cross = 10f * density
        canvas.drawLine(cx - cross, cy, cx - gap, cy, loupeCrossPaint)
        canvas.drawLine(cx + gap, cy, cx + cross, cy, loupeCrossPaint)
        canvas.drawLine(cx, cy - cross, cx, cy - gap, loupeCrossPaint)
        canvas.drawLine(cx, cy + gap, cx, cy + cross, loupeCrossPaint)
        canvas.drawCircle(cx, cy, loupeRadiusPx, loupeShadowPaint)
        canvas.drawCircle(cx, cy, loupeRadiusPx, loupeBorderPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (previewBitmap == null) return false

        gestureDetector.onTouchEvent(event)
        scaleDetector.onTouchEvent(event)

        if (event.pointerCount > 1 || isScaling) {
            activeHandle = null
            isPanning = false
            return true
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val nearest = findNearestHandle(event.x, event.y)
                lastTouchX = event.x
                lastTouchY = event.y
                if (nearest != null) {
                    activeHandle = nearest
                    isPanning = false
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                } else if (viewZoom > 1.01f) {
                    isPanning = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - lastTouchX
                val dy = event.y - lastTouchY
                lastTouchX = event.x
                lastTouchY = event.y

                val h = activeHandle
                if (h != null) {
                    val dxNorm = dx / imageRect.width().coerceAtLeast(1f)
                    val dyNorm = dy / imageRect.height().coerceAtLeast(1f)
                    applyHandleDelta(h, dxNorm.toDouble(), dyNorm.toDouble(), event.x, event.y)
                    invalidate()
                    return true
                } else if (isPanning) {
                    panX += dx
                    panY += dy
                    clampPan()
                    updateTransformedImageRect()
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (activeHandle != null || isPanning) {
                    activeHandle = null
                    isPanning = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                    return true
                }
            }
        }
        return true
    }

    private fun findNearestHandle(x: Float, y: Float): Handle? {
        var best: Handle? = null
        var bestDist = hitRadiusPx
        for (h in Handle.entries) {
            val pt = handlePoint(h)
            val dist = hypot(x - toViewX(pt.x), y - toViewY(pt.y))
            if (dist <= bestDist) {
                bestDist = dist
                best = h
            }
        }
        return best
    }

    private fun applyHandleDelta(
        h: Handle,
        dxNorm: Double,
        dyNorm: Double,
        rawX: Float,
        rawY: Float
    ) {
        fun clamp(p: Point2D) = Point2D(p.x.coerceIn(0.0, 1.0), p.y.coerceIn(0.0, 1.0))
        fun moveBy(p: Point2D, dx: Double, dy: Double) = clamp(Point2D(p.x + dx, p.y + dy))

        val curX = toNormX(rawX)
        val curY = toNormY(rawY)

        quad = when (h) {
            Handle.TL -> {
                val nextTl = Point2D(curX, curY)
                val actualDx = nextTl.x - quad.tl.x
                val actualDy = nextTl.y - quad.tl.y
                quad.copy(
                    tl = nextTl,
                    top = moveBy(quad.top, actualDx * 0.5, actualDy * 0.5),
                    left = moveBy(quad.left, actualDx * 0.5, actualDy * 0.5)
                )
            }

            Handle.TR -> {
                val nextTr = Point2D(curX, curY)
                val actualDx = nextTr.x - quad.tr.x
                val actualDy = nextTr.y - quad.tr.y
                quad.copy(
                    tr = nextTr,
                    top = moveBy(quad.top, actualDx * 0.5, actualDy * 0.5),
                    right = moveBy(quad.right, actualDx * 0.5, actualDy * 0.5)
                )
            }

            Handle.BR -> {
                val nextBr = Point2D(curX, curY)
                val actualDx = nextBr.x - quad.br.x
                val actualDy = nextBr.y - quad.br.y
                quad.copy(
                    br = nextBr,
                    right = moveBy(quad.right, actualDx * 0.5, actualDy * 0.5),
                    bottom = moveBy(quad.bottom, actualDx * 0.5, actualDy * 0.5)
                )
            }

            Handle.BL -> {
                val nextBl = Point2D(curX, curY)
                val actualDx = nextBl.x - quad.bl.x
                val actualDy = nextBl.y - quad.bl.y
                quad.copy(
                    bl = nextBl,
                    bottom = moveBy(quad.bottom, actualDx * 0.5, actualDy * 0.5),
                    left = moveBy(quad.left, actualDx * 0.5, actualDy * 0.5)
                )
            }

            Handle.TOP -> quad.copy(top = moveBy(quad.top, dxNorm, dyNorm))
            Handle.RIGHT -> quad.copy(right = moveBy(quad.right, dxNorm, dyNorm))
            Handle.BOTTOM -> quad.copy(bottom = moveBy(quad.bottom, dxNorm, dyNorm))
            Handle.LEFT -> quad.copy(left = moveBy(quad.left, dxNorm, dyNorm))
        }
    }
}
