package com.polaroidscanner.app.math

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

data class Point2D(val x: Double, val y: Double) {
    operator fun plus(other: Point2D) = Point2D(x + other.x, y + other.y)
    operator fun minus(other: Point2D) = Point2D(x - other.x, y - other.y)
    operator fun times(scalar: Double) = Point2D(x * scalar, y * scalar)

    fun distanceTo(other: Point2D): Double = hypot(x - other.x, y - other.y)
}

data class RectD(
    val left: Double,
    val top: Double,
    val right: Double,
    val bottom: Double
)

/**
 * 8-point curved quadrilateral representing a Polaroid print:
 * 4 corners (tl, tr, br, bl) plus 4 edge midpoints (top, right, bottom, left)
 * that capture physical curl/bowing of instant film.
 */
data class CurvedQuad(
    val tl: Point2D,
    val tr: Point2D,
    val br: Point2D,
    val bl: Point2D,
    val top: Point2D,
    val right: Point2D,
    val bottom: Point2D,
    val left: Point2D
) {
    fun translated(dx: Double, dy: Double): CurvedQuad = CurvedQuad(
        tl = Point2D(tl.x + dx, tl.y + dy),
        tr = Point2D(tr.x + dx, tr.y + dy),
        br = Point2D(br.x + dx, br.y + dy),
        bl = Point2D(bl.x + dx, bl.y + dy),
        top = Point2D(top.x + dx, top.y + dy),
        right = Point2D(right.x + dx, right.y + dy),
        bottom = Point2D(bottom.x + dx, bottom.y + dy),
        left = Point2D(left.x + dx, left.y + dy)
    )

    fun scaled(sx: Double, sy: Double): CurvedQuad = CurvedQuad(
        tl = Point2D(tl.x * sx, tl.y * sy),
        tr = Point2D(tr.x * sx, tr.y * sy),
        br = Point2D(br.x * sx, br.y * sy),
        bl = Point2D(bl.x * sx, bl.y * sy),
        top = Point2D(top.x * sx, top.y * sy),
        right = Point2D(right.x * sx, right.y * sy),
        bottom = Point2D(bottom.x * sx, bottom.y * sy),
        left = Point2D(left.x * sx, left.y * sy)
    )

    companion object {
        fun straight(tl: Point2D, tr: Point2D, br: Point2D, bl: Point2D): CurvedQuad {
            val (t, r, b, l) = CurvedQuadMath.straightMidpoints(tl, tr, br, bl)
            return CurvedQuad(tl, tr, br, bl, t, r, b, l)
        }
    }
}

object CurvedQuadMath {

    /**
     * Closed-form projective homography mapping the unit square
     * (0,0)->tl, (1,0)->tr, (1,1)->br, (0,1)->bl.
     * Falls back to affine/degenerate matrix when nearly collinear.
     */
    fun computeUnitSquareHomography(
        tl: Point2D,
        tr: Point2D,
        br: Point2D,
        bl: Point2D
    ): DoubleArray {
        val x0 = tl.x; val y0 = tl.y
        val x1 = tr.x; val y1 = tr.y
        val x2 = br.x; val y2 = br.y
        val x3 = bl.x; val y3 = bl.y

        val dx3 = x0 - x1 + x2 - x3
        val dy3 = y0 - y1 + y2 - y3

        if (abs(dx3) < 1e-9 && abs(dy3) < 1e-9) {
            return doubleArrayOf(
                x1 - x0, x3 - x0, x0,
                y1 - y0, y3 - y0, y0,
                0.0, 0.0, 1.0
            )
        }

        val dx1 = x1 - x2
        val dx2 = x3 - x2
        val dy1 = y1 - y2
        val dy2 = y3 - y2
        val det = dx1 * dy2 - dx2 * dy1

        if (abs(det) < 1e-9) {
            // Degenerate quad: return NaN marker in h[8] so evaluator uses bilinear fallback
            return doubleArrayOf(
                0.0, 0.0, 0.0,
                0.0, 0.0, 0.0,
                0.0, 0.0, Double.NaN
            )
        }

        val g = (dx3 * dy2 - dx2 * dy3) / det
        val h = (dx1 * dy3 - dx3 * dy1) / det

        val a = x1 - x0 + g * x1
        val b = x3 - x0 + h * x3
        val c = x0
        val d = y1 - y0 + g * y1
        val e = y3 - y0 + h * y3
        val f = y0

        return doubleArrayOf(a, b, c, d, e, f, g, h, 1.0)
    }

    fun applyHomography(
        h: DoubleArray,
        u: Double,
        v: Double,
        tl: Point2D,
        tr: Point2D,
        br: Point2D,
        bl: Point2D
    ): Point2D {
        if (!h[8].isNaN()) {
            val denom = h[6] * u + h[7] * v + h[8]
            if (abs(denom) > 1e-6) {
                val x = (h[0] * u + h[1] * v + h[2]) / denom
                val y = (h[3] * u + h[4] * v + h[5]) / denom
                return Point2D(x, y)
            }
        }
        // Bilinear fallback
        val omU = 1.0 - u
        val omV = 1.0 - v
        return Point2D(
            omU * omV * tl.x + u * omV * tr.x + u * v * br.x + omU * v * bl.x,
            omU * omV * tl.y + u * omV * tr.y + u * v * br.y + omU * v * bl.y
        )
    }

    /**
     * Returns the projective straight midpoints (top, right, bottom, left) for a flat quad.
     */
    fun straightMidpoints(
        tl: Point2D,
        tr: Point2D,
        br: Point2D,
        bl: Point2D
    ): Array<Point2D> {
        val h = computeUnitSquareHomography(tl, tr, br, bl)
        return arrayOf(
            applyHomography(h, 0.5, 0.0, tl, tr, br, bl),
            applyHomography(h, 1.0, 0.5, tl, tr, br, bl),
            applyHomography(h, 0.5, 1.0, tl, tr, br, bl),
            applyHomography(h, 0.0, 0.5, tl, tr, br, bl)
        )
    }

    /**
     * Maps normalized upright display coordinates [0..1] into raw JPEG pixel coordinates
     * before EXIF orientation is applied.
     */
    fun normalizedToRawPixels(
        nx: Double,
        ny: Double,
        rawW: Int,
        rawH: Int,
        exifDegrees: Int
    ): Point2D {
        val deg = ((exifDegrees % 360) + 360) % 360
        return when (deg) {
            90 -> Point2D(ny * rawW, (1.0 - nx) * rawH)
            180 -> Point2D((1.0 - nx) * rawW, (1.0 - ny) * rawH)
            270 -> Point2D((1.0 - ny) * rawW, nx * rawH)
            else -> Point2D(nx * rawW, ny * rawH)
        }
    }

    fun mapQuadToRawPixels(
        quad: CurvedQuad,
        rawW: Int,
        rawH: Int,
        exifDegrees: Int
    ): CurvedQuad = CurvedQuad(
        tl = normalizedToRawPixels(quad.tl.x, quad.tl.y, rawW, rawH, exifDegrees),
        tr = normalizedToRawPixels(quad.tr.x, quad.tr.y, rawW, rawH, exifDegrees),
        br = normalizedToRawPixels(quad.br.x, quad.br.y, rawW, rawH, exifDegrees),
        bl = normalizedToRawPixels(quad.bl.x, quad.bl.y, rawW, rawH, exifDegrees),
        top = normalizedToRawPixels(quad.top.x, quad.top.y, rawW, rawH, exifDegrees),
        right = normalizedToRawPixels(quad.right.x, quad.right.y, rawW, rawH, exifDegrees),
        bottom = normalizedToRawPixels(quad.bottom.x, quad.bottom.y, rawW, rawH, exifDegrees),
        left = normalizedToRawPixels(quad.left.x, quad.left.y, rawW, rawH, exifDegrees)
    )

    /**
     * Cycles corners & midpoints so the dewarped scan rotates 90 degrees clockwise
     * while preserving all user curvature adjustments.
     */
    fun rotateQuadClockwise(quad: CurvedQuad): CurvedQuad = CurvedQuad(
        tl = quad.bl,
        tr = quad.tl,
        br = quad.tr,
        bl = quad.br,
        top = quad.left,
        right = quad.top,
        bottom = quad.right,
        left = quad.bottom
    )
}

/**
 * Coons-style curved projective surface:
 * S(u, v) = H(u, v) + 4u(1-u)((1-v)*dT + v*dB) + 4v(1-v)((1-u)*dL + u*dR)
 *
 * Guarantees exact interpolation through all 4 corners and 4 mid-edge handles,
 * and collapses identically to projective homography when edges are straight.
 */
class CurvedQuadSurface(val quad: CurvedQuad) {

    private val h = CurvedQuadMath.computeUnitSquareHomography(quad.tl, quad.tr, quad.br, quad.bl)
    private val hT = CurvedQuadMath.applyHomography(h, 0.5, 0.0, quad.tl, quad.tr, quad.br, quad.bl)
    private val hR = CurvedQuadMath.applyHomography(h, 1.0, 0.5, quad.tl, quad.tr, quad.br, quad.bl)
    private val hB = CurvedQuadMath.applyHomography(h, 0.5, 1.0, quad.tl, quad.tr, quad.br, quad.bl)
    private val hL = CurvedQuadMath.applyHomography(h, 0.0, 0.5, quad.tl, quad.tr, quad.br, quad.bl)

    private val dTx = quad.top.x - hT.x
    private val dTy = quad.top.y - hT.y
    private val dRx = quad.right.x - hR.x
    private val dRy = quad.right.y - hR.y
    private val dBx = quad.bottom.x - hB.x
    private val dBy = quad.bottom.y - hB.y
    private val dLx = quad.left.x - hL.x
    private val dLy = quad.left.y - hL.y

    private val hasHomography = !h[8].isNaN()

    fun evaluate(u: Double, v: Double): Point2D {
        val hx: Double
        val hy: Double
        if (hasHomography) {
            val denom = h[6] * u + h[7] * v + h[8]
            if (abs(denom) > 1e-6) {
                hx = (h[0] * u + h[1] * v + h[2]) / denom
                hy = (h[3] * u + h[4] * v + h[5]) / denom
            } else {
                val p = bilinear(u, v)
                hx = p.x
                hy = p.y
            }
        } else {
            val p = bilinear(u, v)
            hx = p.x
            hy = p.y
        }

        val bu = 4.0 * u * (1.0 - u)
        val bv = 4.0 * v * (1.0 - v)
        val omU = 1.0 - u
        val omV = 1.0 - v

        val x = hx + bu * (omV * dTx + v * dBx) + bv * (omU * dLx + u * dRx)
        val y = hy + bu * (omV * dTy + v * dBy) + bv * (omU * dLy + u * dRy)
        return Point2D(x, y)
    }

    private fun bilinear(u: Double, v: Double): Point2D {
        val omU = 1.0 - u
        val omV = 1.0 - v
        return Point2D(
            omU * omV * quad.tl.x + u * omV * quad.tr.x + u * v * quad.br.x + omU * v * quad.bl.x,
            omU * omV * quad.tl.y + u * omV * quad.tr.y + u * v * quad.br.y + omU * v * quad.bl.y
        )
    }

    fun boundingBox(samples: Int = 16): RectD {
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (i in 0..samples) {
            val t = i.toDouble() / samples
            val pts = arrayOf(
                evaluate(t, 0.0),
                evaluate(t, 1.0),
                evaluate(0.0, t),
                evaluate(1.0, t)
            )
            for (p in pts) {
                minX = min(minX, p.x)
                minY = min(minY, p.y)
                maxX = max(maxX, p.x)
                maxY = max(maxY, p.y)
            }
        }
        return RectD(minX, minY, maxX, maxY)
    }

    fun estimateArcLengths(samples: Int = 16): Pair<Double, Double> {
        val topLen = edgeArcLength(samples) { t -> evaluate(t, 0.0) }
        val bottomLen = edgeArcLength(samples) { t -> evaluate(t, 1.0) }
        val leftLen = edgeArcLength(samples) { t -> evaluate(0.0, t) }
        val rightLen = edgeArcLength(samples) { t -> evaluate(1.0, t) }
        return Pair((topLen + bottomLen) * 0.5, (leftLen + rightLen) * 0.5)
    }

    private inline fun edgeArcLength(samples: Int, fn: (Double) -> Point2D): Double {
        var len = 0.0
        var prev = fn(0.0)
        for (i in 1..samples) {
            val cur = fn(i.toDouble() / samples)
            len += prev.distanceTo(cur)
            prev = cur
        }
        return len
    }
}
