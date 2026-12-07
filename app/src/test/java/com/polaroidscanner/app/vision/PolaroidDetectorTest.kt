package com.polaroidscanner.app.vision

import com.polaroidscanner.app.math.CurvedQuad
import com.polaroidscanner.app.math.CurvedQuadMath
import com.polaroidscanner.app.math.CurvedQuadSurface
import com.polaroidscanner.app.math.Point2D
import org.junit.Assert.assertTrue
import org.junit.Test

class PolaroidDetectorTest {

    @Test
    fun detect_findsTiltedAndBowedPolaroidOnDarkDesk() {
        val w = 400
        val h = 500
        val pixels = IntArray(w * h) { (0xFF shl 24) or (34 shl 16) or (38 shl 8) or 46 }

        // Tilted Polaroid with outward-bowed top/right/bottom and inward-bowed left edge
        val gtNorm = CurvedQuad(
            tl = Point2D(0.18, 0.16),
            tr = Point2D(0.80, 0.20),
            br = Point2D(0.84, 0.84),
            bl = Point2D(0.14, 0.80),
            top = Point2D(0.49, 0.135),    // bowed upward (outward)
            right = Point2D(0.855, 0.52),  // bowed rightward (outward)
            bottom = Point2D(0.49, 0.86),  // bowed downward (outward)
            left = Point2D(0.195, 0.48)    // bowed rightward (inward)
        )

        val pxQuad = CurvedQuad(
            tl = Point2D(gtNorm.tl.x * w, gtNorm.tl.y * h),
            tr = Point2D(gtNorm.tr.x * w, gtNorm.tr.y * h),
            br = Point2D(gtNorm.br.x * w, gtNorm.br.y * h),
            bl = Point2D(gtNorm.bl.x * w, gtNorm.bl.y * h),
            top = Point2D(gtNorm.top.x * w, gtNorm.top.y * h),
            right = Point2D(gtNorm.right.x * w, gtNorm.right.y * h),
            bottom = Point2D(gtNorm.bottom.x * w, gtNorm.bottom.y * h),
            left = Point2D(gtNorm.left.x * w, gtNorm.left.y * h)
        )
        val surface = CurvedQuadSurface(pxQuad)

        val steps = 320
        val whitePaper = (0xFF shl 24) or (242 shl 16) or (241 shl 8) or 236
        val darkPhoto = (0xFF shl 24) or (48 shl 16) or (62 shl 8) or 78

        for (iv in 0..steps) {
            val v = iv.toDouble() / steps
            for (iu in 0..steps) {
                val u = iu.toDouble() / steps
                val p = surface.evaluate(u, v)
                val px = p.x.toInt().coerceIn(0, w - 1)
                val py = p.y.toInt().coerceIn(0, h - 1)
                val inInnerPhoto = u in 0.10..0.90 && v in 0.09..0.73
                pixels[py * w + px] = if (inInnerPhoto) darkPhoto else whitePaper
            }
        }

        val result = PolaroidDetector.detect(pixels, w, h)
        assertTrue("Expected confident Polaroid detection", result.confident)

        val q = result.quad
        assertTrue("TL corner error too large: ${q.tl}", q.tl.distanceTo(gtNorm.tl) < 0.05)
        assertTrue("TR corner error too large: ${q.tr}", q.tr.distanceTo(gtNorm.tr) < 0.05)
        assertTrue("BR corner error too large: ${q.br}", q.br.distanceTo(gtNorm.br) < 0.05)
        assertTrue("BL corner error too large: ${q.bl}", q.bl.distanceTo(gtNorm.bl) < 0.05)

        val straightMids = CurvedQuadMath.straightMidpoints(q.tl, q.tr, q.br, q.bl)
        // Top bowed up (smaller y), right bowed right (larger x), bottom bowed down (larger y), left bowed right (larger x)
        assertTrue("Top bow should move upward (${q.top.y} < ${straightMids[0].y})", q.top.y < straightMids[0].y - 0.01)
        assertTrue("Right bow should move rightward (${q.right.x} > ${straightMids[1].x})", q.right.x > straightMids[1].x + 0.01)
        assertTrue("Bottom bow should move downward (${q.bottom.y} > ${straightMids[2].y})", q.bottom.y > straightMids[2].y + 0.01)
        assertTrue("Left bow should move inward/right (${q.left.x} > ${straightMids[3].x})", q.left.x > straightMids[3].x + 0.01)
    }
}
