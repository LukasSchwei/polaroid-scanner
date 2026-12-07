package com.polaroidscanner.app.vision

import com.polaroidscanner.app.math.CurvedQuad
import com.polaroidscanner.app.math.CurvedQuadMath
import com.polaroidscanner.app.math.Point2D
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class DetectionResult(
    val quad: CurvedQuad,
    val confident: Boolean
)

/**
 * Pure-Kotlin Polaroid print detector that works on ARGB IntArray pixels.
 * Detects both the 4 corners and the 4 mid-edge bow positions automatically.
 */
object PolaroidDetector {

    private const val MAX_WORK_DIM = 360

    fun detect(pixels: IntArray, width: Int, height: Int): DetectionResult {
        if (width < 16 || height < 16 || pixels.size < width * height) {
            return DetectionResult(defaultCenteredQuad(width, height), confident = false)
        }

        val scale = min(1.0, MAX_WORK_DIM.toDouble() / max(width, height))
        val w = max(24, (width * scale).roundToInt())
        val h = max(24, (height * scale).roundToInt())

        val lum = IntArray(w * h)
        val sat = FloatArray(w * h)
        downsampleLuminanceAndSaturation(pixels, width, height, lum, sat, w, h)

        val otsu = computeOtsuThreshold(lum).coerceIn(110, 215)

        // Strategy A1: bright low-saturation Polaroid paper mask + hole fill
        var quad = tryWhiteBorderStrategy(lum, sat, w, h, otsu, maxSat = 0.38f)

        // Strategy A2: slightly relaxed luminance threshold in case of warm/dim lighting
        if (quad == null) {
            quad = tryWhiteBorderStrategy(lum, sat, w, h, (otsu - 25).coerceAtLeast(90), maxSat = 0.44f)
        }

        // Strategy B: Sobel gradient contour fallback
        if (quad == null) {
            quad = trySobelStrategy(lum, w, h)
        }

        if (quad != null && isValidQuad(quad, w, h)) {
            val curved = refineCurvedMidpoints(quad, lum, w, h)
            val normalized = CurvedQuad(
                tl = Point2D(curved.tl.x / w, curved.tl.y / h),
                tr = Point2D(curved.tr.x / w, curved.tr.y / h),
                br = Point2D(curved.br.x / w, curved.br.y / h),
                bl = Point2D(curved.bl.x / w, curved.bl.y / h),
                top = Point2D(curved.top.x / w, curved.top.y / h),
                right = Point2D(curved.right.x / w, curved.right.y / h),
                bottom = Point2D(curved.bottom.x / w, curved.bottom.y / h),
                left = Point2D(curved.left.x / w, curved.left.y / h)
            )
            return DetectionResult(clampNormalizedQuad(normalized), confident = true)
        }

        return DetectionResult(defaultCenteredQuad(width, height), confident = false)
    }

    fun defaultCenteredQuad(width: Int, height: Int): CurvedQuad {
        // Classic Polaroid 88:107 ratio centered in the frame
        val imgW = max(1.0, width.toDouble())
        val imgH = max(1.0, height.toDouble())
        val imgAspect = imgW / imgH
        val targetRatio = 88.0 / 107.0

        val boxH = 0.72
        val boxW = (boxH * targetRatio / imgAspect).coerceIn(0.35, 0.84)
        val actualH = (boxW * imgAspect / targetRatio).coerceIn(0.40, 0.84)

        val left = (1.0 - boxW) * 0.5
        val right = 1.0 - left
        val top = (1.0 - actualH) * 0.5
        val bottom = 1.0 - top

        return CurvedQuad.straight(
            tl = Point2D(left, top),
            tr = Point2D(right, top),
            br = Point2D(right, bottom),
            bl = Point2D(left, bottom)
        )
    }

    private fun downsampleLuminanceAndSaturation(
        src: IntArray,
        srcW: Int,
        srcH: Int,
        lum: IntArray,
        sat: FloatArray,
        dstW: Int,
        dstH: Int
    ) {
        for (y in 0 until dstH) {
            val sy = ((y + 0.5) * srcH / dstH).toInt().coerceIn(0, srcH - 1)
            val rowOff = sy * srcW
            val dstOff = y * dstW
            for (x in 0 until dstW) {
                val sx = ((x + 0.5) * srcW / dstW).toInt().coerceIn(0, srcW - 1)
                val argb = src[rowOff + sx]
                val r = (argb ushr 16) and 0xFF
                val g = (argb ushr 8) and 0xFF
                val b = argb and 0xFF
                lum[dstOff + x] = (77 * r + 150 * g + 29 * b) ushr 8
                val maxC = max(r, max(g, b))
                val minC = min(r, min(g, b))
                sat[dstOff + x] = if (maxC == 0) 0f else (maxC - minC).toFloat() / maxC.toFloat()
            }
        }
    }

    private fun computeOtsuThreshold(lum: IntArray): Int {
        val hist = IntArray(256)
        for (v in lum) hist[v]++
        val total = lum.size.toDouble()
        var sumAll = 0.0
        for (i in 0 until 256) sumAll += i * hist[i]

        var sumB = 0.0
        var wB = 0.0
        var maxVar = -1.0
        var bestThresh = 160

        for (t in 0 until 256) {
            wB += hist[t]
            if (wB <= 0.0) continue
            val wF = total - wB
            if (wF <= 0.0) break
            sumB += t * hist[t]
            val mB = sumB / wB
            val mF = (sumAll - sumB) / wF
            val diff = mB - mF
            val between = wB * wF * diff * diff
            if (between > maxVar) {
                maxVar = between
                bestThresh = t
            }
        }
        return bestThresh
    }

    private fun tryWhiteBorderStrategy(
        lum: IntArray,
        sat: FloatArray,
        w: Int,
        h: Int,
        thresh: Int,
        maxSat: Float
    ): CurvedQuad? {
        val mask = BooleanArray(w * h)
        for (i in mask.indices) {
            mask[i] = lum[i] >= thresh && sat[i] <= maxSat
        }
        // Morphological closing (2x dilate, 2x erode) to bridge minor reflections/breaks
        var closed = dilate(mask, w, h)
        closed = dilate(closed, w, h)
        closed = erode(closed, w, h)
        closed = erode(closed, w, h)

        val filled = fillInteriorHoles(closed, w, h)
        return extractQuadFromMask(filled, w, h)
    }

    private fun trySobelStrategy(lum: IntArray, w: Int, h: Int): CurvedQuad? {
        val blurred = boxBlur3x3(lum, w, h)
        val grad = IntArray(w * h)
        var sum = 0.0
        var sumSq = 0.0
        var count = 0

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val tl = blurred[(y - 1) * w + (x - 1)]
                val tc = blurred[(y - 1) * w + x]
                val tr = blurred[(y - 1) * w + (x + 1)]
                val ml = blurred[y * w + (x - 1)]
                val mr = blurred[y * w + (x + 1)]
                val bl = blurred[(y + 1) * w + (x - 1)]
                val bc = blurred[(y + 1) * w + x]
                val br = blurred[(y + 1) * w + (x + 1)]

                val gx = -tl + tr - 2 * ml + 2 * mr - bl + br
                val gy = -tl - 2 * tc - tr + bl + 2 * bc + br
                val g = abs(gx) + abs(gy)
                grad[y * w + x] = g
                sum += g
                sumSq += g.toDouble() * g.toDouble()
                count++
            }
        }
        if (count == 0) return null
        val mean = sum / count
        val variance = max(0.0, sumSq / count - mean * mean)
        val edgeThresh = max(60.0, mean + 1.4 * sqrt(variance))

        val edgeMask = BooleanArray(w * h)
        for (i in edgeMask.indices) {
            edgeMask[i] = grad[i] >= edgeThresh
        }

        var closed = dilate(edgeMask, w, h)
        closed = dilate(closed, w, h)
        closed = erode(closed, w, h)

        val filled = fillInteriorHoles(closed, w, h)
        return extractQuadFromMask(filled, w, h)
    }

    private fun boxBlur3x3(src: IntArray, w: Int, h: Int): IntArray {
        val dst = src.copyOf()
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val sum = src[(y - 1) * w + x - 1] + src[(y - 1) * w + x] + src[(y - 1) * w + x + 1] +
                    src[y * w + x - 1] + src[y * w + x] + src[y * w + x + 1] +
                    src[(y + 1) * w + x - 1] + src[(y + 1) * w + x] + src[(y + 1) * w + x + 1]
                dst[y * w + x] = sum / 9
            }
        }
        return dst
    }

    private fun dilate(src: BooleanArray, w: Int, h: Int): BooleanArray {
        val dst = BooleanArray(w * h)
        for (y in 0 until h) {
            val y0 = max(0, y - 1)
            val y1 = min(h - 1, y + 1)
            for (x in 0 until w) {
                val x0 = max(0, x - 1)
                val x1 = min(w - 1, x + 1)
                var hit = false
                loop@ for (yy in y0..y1) {
                    val off = yy * w
                    for (xx in x0..x1) {
                        if (src[off + xx]) {
                            hit = true
                            break@loop
                        }
                    }
                }
                dst[y * w + x] = hit
            }
        }
        return dst
    }

    private fun erode(src: BooleanArray, w: Int, h: Int): BooleanArray {
        val dst = BooleanArray(w * h)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                var all = true
                loop@ for (yy in y - 1..y + 1) {
                    val off = yy * w
                    for (xx in x - 1..x + 1) {
                        if (!src[off + xx]) {
                            all = false
                            break@loop
                        }
                    }
                }
                dst[y * w + x] = all
            }
        }
        return dst
    }

    /**
     * Flood-fills background pixels reachable from the image border;
     * everything unreachable (white border + enclosed dark photo) becomes foreground.
     */
    private fun fillInteriorHoles(mask: BooleanArray, w: Int, h: Int): BooleanArray {
        val bg = BooleanArray(w * h)
        val queue = IntArray(w * h)
        var head = 0
        var tail = 0

        fun tryPush(idx: Int) {
            if (!mask[idx] && !bg[idx]) {
                bg[idx] = true
                queue[tail++] = idx
            }
        }

        for (x in 0 until w) {
            tryPush(x)
            tryPush((h - 1) * w + x)
        }
        for (y in 1 until h - 1) {
            tryPush(y * w)
            tryPush(y * w + (w - 1))
        }

        while (head < tail) {
            val idx = queue[head++]
            val x = idx % w
            val y = idx / w
            if (x > 0) tryPush(idx - 1)
            if (x < w - 1) tryPush(idx + 1)
            if (y > 0) tryPush(idx - w)
            if (y < h - 1) tryPush(idx + w)
        }

        val filled = BooleanArray(w * h)
        for (i in filled.indices) {
            filled[i] = !bg[i]
        }
        return filled
    }

    private fun extractQuadFromMask(mask: BooleanArray, w: Int, h: Int): CurvedQuad? {
        val visited = BooleanArray(w * h)
        val queue = IntArray(w * h)
        val totalPixels = w * h
        val minArea = (totalPixels * 0.08).toInt()
        val maxArea = (totalPixels * 0.92).toInt()

        var bestArea = 0
        var bestBoundary: List<Point2D>? = null

        for (start in mask.indices) {
            if (!mask[start] || visited[start]) continue
            var head = 0
            var tail = 0
            visited[start] = true
            queue[tail++] = start

            var minX = w
            var maxX = 0
            var minY = h
            var maxY = 0
            val boundary = ArrayList<Point2D>(256)

            while (head < tail) {
                val idx = queue[head++]
                val x = idx % w
                val y = idx / w
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y

                var isBoundary = (x == 0 || x == w - 1 || y == 0 || y == h - 1)
                if (x > 0) {
                    val n = idx - 1
                    if (!mask[n]) isBoundary = true
                    else if (!visited[n]) {
                        visited[n] = true; queue[tail++] = n
                    }
                }
                if (x < w - 1) {
                    val n = idx + 1
                    if (!mask[n]) isBoundary = true
                    else if (!visited[n]) {
                        visited[n] = true; queue[tail++] = n
                    }
                }
                if (y > 0) {
                    val n = idx - w
                    if (!mask[n]) isBoundary = true
                    else if (!visited[n]) {
                        visited[n] = true; queue[tail++] = n
                    }
                }
                if (y < h - 1) {
                    val n = idx + w
                    if (!mask[n]) isBoundary = true
                    else if (!visited[n]) {
                        visited[n] = true; queue[tail++] = n
                    }
                }
                if (isBoundary) {
                    boundary.add(Point2D(x + 0.5, y + 0.5))
                }
            }

            val area = tail
            val touchesAllEdges = (minX <= 1 && minY <= 1 && maxX >= w - 2 && maxY >= h - 2)
            if (area in minArea..maxArea && !touchesAllEdges && area > bestArea && boundary.size >= 8) {
                bestArea = area
                bestBoundary = boundary
            }
        }

        val boundaryPts = bestBoundary ?: return null
        val hull = convexHull(boundaryPts)
        if (hull.size < 4) return null

        val simplified = simplifyPolygon(hull, hypot(w.toDouble(), h.toDouble()) * 0.008, maxVertices = 26)
        val corners = bestFourCorners(simplified) ?: return null
        val ordered = orderCornersClockwise(corners)
        return CurvedQuad.straight(ordered[0], ordered[1], ordered[2], ordered[3])
    }

    private fun convexHull(points: List<Point2D>): List<Point2D> {
        if (points.size <= 3) return points
        val sorted = points.sortedWith(compareBy<Point2D> { it.x }.thenBy { it.y })
        val lower = ArrayList<Point2D>(sorted.size)
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0.0) {
                lower.removeAt(lower.size - 1)
            }
            lower.add(p)
        }
        val upper = ArrayList<Point2D>(sorted.size)
        for (i in sorted.indices.reversed()) {
            val p = sorted[i]
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0.0) {
                upper.removeAt(upper.size - 1)
            }
            upper.add(p)
        }
        lower.removeAt(lower.size - 1)
        upper.removeAt(upper.size - 1)
        lower.addAll(upper)
        return lower
    }

    private fun cross(o: Point2D, a: Point2D, b: Point2D): Double {
        return (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)
    }

    private fun simplifyPolygon(hull: List<Point2D>, initialEps: Double, maxVertices: Int): List<Point2D> {
        var eps = initialEps
        var current = hull
        repeat(8) {
            if (current.size <= maxVertices) return current
            val next = ArrayList<Point2D>(current.size)
            for (i in current.indices) {
                val prev = current[(i - 1 + current.size) % current.size]
                val cur = current[i]
                val nxt = current[(i + 1) % current.size]
                if (pointLineDistance(cur, prev, nxt) >= eps) {
                    next.add(cur)
                }
            }
            if (next.size < 4) return current
            current = next
            eps *= 1.35
        }
        if (current.size > maxVertices) {
            val step = current.size.toDouble() / maxVertices
            val sampled = ArrayList<Point2D>(maxVertices)
            for (i in 0 until maxVertices) {
                sampled.add(current[(i * step).toInt().coerceAtMost(current.size - 1)])
            }
            return sampled
        }
        return current
    }

    private fun pointLineDistance(p: Point2D, a: Point2D, b: Point2D): Double {
        val len = a.distanceTo(b)
        if (len < 1e-6) return p.distanceTo(a)
        return abs((b.y - a.y) * p.x - (b.x - a.x) * p.y + b.x * a.y - b.y * a.x) / len
    }

    private fun bestFourCorners(poly: List<Point2D>): List<Point2D>? {
        val n = poly.size
        if (n < 4) return null
        if (n == 4) return poly

        var bestArea = -1.0
        var bestIdx = intArrayOf(0, 1, 2, 3)

        for (i in 0 until n - 3) {
            for (j in i + 1 until n - 2) {
                for (k in j + 1 until n - 1) {
                    for (l in k + 1 until n) {
                        val area = quadArea(poly[i], poly[j], poly[k], poly[l])
                        if (area > bestArea) {
                            bestArea = area
                            bestIdx[0] = i
                            bestIdx[1] = j
                            bestIdx[2] = k
                            bestIdx[3] = l
                        }
                    }
                }
            }
        }
        return listOf(poly[bestIdx[0]], poly[bestIdx[1]], poly[bestIdx[2]], poly[bestIdx[3]])
    }

    private fun quadArea(p0: Point2D, p1: Point2D, p2: Point2D, p3: Point2D): Double {
        val s1 = p0.x * p1.y + p1.x * p2.y + p2.x * p3.y + p3.x * p0.y
        val s2 = p0.y * p1.x + p1.y * p2.x + p2.y * p3.x + p3.y * p0.x
        return abs(s1 - s2) * 0.5
    }

    /**
     * Orders 4 corners as [TL, TR, BR, BL] in clockwise screen order (Y-down).
     */
    fun orderCornersClockwise(pts: List<Point2D>): List<Point2D> {
        val cx = pts.sumOf { it.x } / 4.0
        val cy = pts.sumOf { it.y } / 4.0
        val sorted = pts.sortedBy { kotlin.math.atan2(it.y - cy, it.x - cx) }
        // Find top-left (smallest x + y) and rotate list so it is index 0
        var tlIndex = 0
        var bestSum = Double.POSITIVE_INFINITY
        for (i in sorted.indices) {
            val s = sorted[i].x + sorted[i].y
            if (s < bestSum) {
                bestSum = s
                tlIndex = i
            }
        }
        return List(4) { i -> sorted[(tlIndex + i) % 4] }
    }

    private fun isValidQuad(quad: CurvedQuad, w: Int, h: Int): Boolean {
        val pts = arrayOf(quad.tl, quad.tr, quad.br, quad.bl)
        val area = quadArea(quad.tl, quad.tr, quad.br, quad.bl)
        val total = w.toDouble() * h.toDouble()
        if (area < total * 0.08 || area > total * 0.94) return false

        // Check convexity & minimum interior angle > 40 deg
        var sign = 0.0
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val c = pts[(i + 2) % 4]
            val cr = cross(a, b, c)
            if (abs(cr) < 1e-4) return false
            if (sign == 0.0) sign = cr else if (sign * cr <= 0.0) return false

            val v1x = a.x - b.x
            val v1y = a.y - b.y
            val v2x = c.x - b.x
            val v2y = c.y - b.y
            val len1 = hypot(v1x, v1y)
            val len2 = hypot(v2x, v2y)
            if (len1 < 8.0 || len2 < 8.0) return false
            val cosAngle = ((v1x * v2x + v1y * v2y) / (len1 * len2)).coerceIn(-1.0, 1.0)
            val angleDeg = Math.toDegrees(acos(cosAngle))
            if (angleDeg < 40.0 || angleDeg > 145.0) return false
        }
        return true
    }

    /**
     * Detects curved/bowed Polaroid edges by scanning perpendicular luminance gradients
     * around the straight midpoint of each of the 4 edges.
     */
    private fun refineCurvedMidpoints(
        straightQuad: CurvedQuad,
        lum: IntArray,
        w: Int,
        h: Int
    ): CurvedQuad {
        val top = findBowedMidpoint(straightQuad.tl, straightQuad.tr, straightQuad.top, lum, w, h)
        val right = findBowedMidpoint(straightQuad.tr, straightQuad.br, straightQuad.right, lum, w, h)
        val bottom = findBowedMidpoint(straightQuad.br, straightQuad.bl, straightQuad.bottom, lum, w, h)
        val left = findBowedMidpoint(straightQuad.bl, straightQuad.tl, straightQuad.left, lum, w, h)
        return straightQuad.copy(top = top, right = right, bottom = bottom, left = left)
    }

    private fun findBowedMidpoint(
        a: Point2D,
        b: Point2D,
        straightMid: Point2D,
        lum: IntArray,
        w: Int,
        h: Int
    ): Point2D {
        val ex = b.x - a.x
        val ey = b.y - a.y
        val len = hypot(ex, ey)
        if (len < 20.0) return straightMid

        // Outward unit normal for clockwise quad in Y-down coordinates
        val nx = ey / len
        val ny = -ex / len

        val maxShift = (len * 0.11).coerceIn(4.0, 36.0)
        val tSamples = doubleArrayOf(0.40, 0.45, 0.50, 0.55, 0.60)
        val estimates = ArrayList<Double>(tSamples.size)

        for (t in tSamples) {
            val baseX = a.x + ex * t
            val baseY = a.y + ey * t
            val parabolicFactor = 4.0 * t * (1.0 - t)

            var bestS = 0.0
            var bestScore = Double.NEGATIVE_INFINITY
            var step = -maxShift
            while (step <= maxShift) {
                val px = baseX + nx * step
                val py = baseY + ny * step
                val inside = sampleBilinear(lum, w, h, px - nx * 1.5, py - ny * 1.5)
                val outside = sampleBilinear(lum, w, h, px + nx * 1.5, py + ny * 1.5)
                // Prefer bright-inside -> darker-outside transition, plus general strong gradient
                val directional = inside - outside
                val rawGrad = max(directional, abs(directional) * 0.65)
                val regPenalty = 4.0 * (abs(step) / maxShift)
                val score = rawGrad - regPenalty
                if (score > bestScore) {
                    bestScore = score
                    bestS = step
                }
                step += 0.75
            }
            if (bestScore >= 16.0) {
                estimates.add(bestS / parabolicFactor)
            }
        }

        if (estimates.size < 3) return straightMid
        estimates.sort()
        val medianShift = estimates[estimates.size / 2].coerceIn(-maxShift, maxShift)
        val shifted = Point2D(
            (straightMid.x + nx * medianShift).coerceIn(0.0, w.toDouble()),
            (straightMid.y + ny * medianShift).coerceIn(0.0, h.toDouble())
        )
        return shifted
    }

    private fun sampleBilinear(lum: IntArray, w: Int, h: Int, x: Double, y: Double): Double {
        val cx = x.coerceIn(0.0, (w - 1).toDouble())
        val cy = y.coerceIn(0.0, (h - 1).toDouble())
        val x0 = cx.toInt().coerceIn(0, w - 2)
        val y0 = cy.toInt().coerceIn(0, h - 2)
        val fx = cx - x0
        val fy = cy - y0

        val v00 = lum[y0 * w + x0]
        val v10 = lum[y0 * w + x0 + 1]
        val v01 = lum[(y0 + 1) * w + x0]
        val v11 = lum[(y0 + 1) * w + x0 + 1]

        val top = v00 + fx * (v10 - v00)
        val bot = v01 + fx * (v11 - v01)
        return top + fy * (bot - top)
    }

    private fun clampNormalizedQuad(q: CurvedQuad): CurvedQuad {
        fun clampPt(p: Point2D) = Point2D(p.x.coerceIn(0.01, 0.99), p.y.coerceIn(0.01, 0.99))
        return CurvedQuad(
            tl = clampPt(q.tl),
            tr = clampPt(q.tr),
            br = clampPt(q.br),
            bl = clampPt(q.bl),
            top = clampPt(q.top),
            right = clampPt(q.right),
            bottom = clampPt(q.bottom),
            left = clampPt(q.left)
        )
    }
}
