package com.polaroidscanner.app.math

import org.junit.Assert.assertEquals
import org.junit.Test

class CurvedQuadMathTest {

    private fun assertPointEquals(expected: Point2D, actual: Point2D, tol: Double = 1e-6) {
        assertEquals("x mismatch", expected.x, actual.x, tol)
        assertEquals("y mismatch", expected.y, actual.y, tol)
    }

    @Test
    fun curvedSurface_interpolatesAllCornersAndBowedMidpoints() {
        val quad = CurvedQuad(
            tl = Point2D(120.0, 90.0),
            tr = Point2D(680.0, 110.0),
            br = Point2D(720.0, 820.0),
            bl = Point2D(90.0, 800.0),
            top = Point2D(405.0, 55.0),
            right = Point2D(745.0, 465.0),
            bottom = Point2D(410.0, 855.0),
            left = Point2D(75.0, 445.0)
        )
        val surface = CurvedQuadSurface(quad)

        assertPointEquals(quad.tl, surface.evaluate(0.0, 0.0))
        assertPointEquals(quad.tr, surface.evaluate(1.0, 0.0))
        assertPointEquals(quad.br, surface.evaluate(1.0, 1.0))
        assertPointEquals(quad.bl, surface.evaluate(0.0, 1.0))

        assertPointEquals(quad.top, surface.evaluate(0.5, 0.0))
        assertPointEquals(quad.right, surface.evaluate(1.0, 0.5))
        assertPointEquals(quad.bottom, surface.evaluate(0.5, 1.0))
        assertPointEquals(quad.left, surface.evaluate(0.0, 0.5))
    }

    @Test
    fun straightQuad_matchesExactProjectiveHomographyForTiltedTrapezoid() {
        val tl = Point2D(180.0, 120.0)
        val tr = Point2D(620.0, 140.0)
        val br = Point2D(780.0, 860.0)
        val bl = Point2D(60.0, 840.0)

        val straightQuad = CurvedQuad.straight(tl, tr, br, bl)
        val surface = CurvedQuadSurface(straightQuad)
        val h = CurvedQuadMath.computeUnitSquareHomography(tl, tr, br, bl)

        val steps = listOf(0.0, 0.15, 0.35, 0.5, 0.72, 0.9, 1.0)
        for (u in steps) {
            for (v in steps) {
                val expected = CurvedQuadMath.applyHomography(h, u, v, tl, tr, br, bl)
                val actual = surface.evaluate(u, v)
                assertPointEquals(expected, actual, tol = 1e-6)
            }
        }
    }

    @Test
    fun normalizedToRawPixels_mapsAllExifOrientationsCorrectly() {
        val rawW = 8160
        val rawH = 6120

        // 0 deg: upright == raw
        assertPointEquals(
            Point2D(0.0, 0.0),
            CurvedQuadMath.normalizedToRawPixels(0.0, 0.0, rawW, rawH, 0)
        )
        assertPointEquals(
            Point2D(rawW.toDouble(), rawH.toDouble()),
            CurvedQuadMath.normalizedToRawPixels(1.0, 1.0, rawW, rawH, 0)
        )

        // 90 deg CW: upright TL(0,0) came from raw BL(0, rawH)
        assertPointEquals(
            Point2D(0.0, rawH.toDouble()),
            CurvedQuadMath.normalizedToRawPixels(0.0, 0.0, rawW, rawH, 90)
        )
        // upright TR(1,0) came from raw TL(0, 0)
        assertPointEquals(
            Point2D(0.0, 0.0),
            CurvedQuadMath.normalizedToRawPixels(1.0, 0.0, rawW, rawH, 90)
        )

        // 180 deg: upright TL(0,0) came from raw BR(rawW, rawH)
        assertPointEquals(
            Point2D(rawW.toDouble(), rawH.toDouble()),
            CurvedQuadMath.normalizedToRawPixels(0.0, 0.0, rawW, rawH, 180)
        )

        // 270 deg CW: upright TL(0,0) came from raw TR(rawW, 0)
        assertPointEquals(
            Point2D(rawW.toDouble(), 0.0),
            CurvedQuadMath.normalizedToRawPixels(0.0, 0.0, rawW, rawH, 270)
        )
    }

    @Test
    fun rotateQuadClockwise_cyclesCornersAndMidpointsAndReturnsAfterFourRotations() {
        val original = CurvedQuad(
            tl = Point2D(0.1, 0.1),
            tr = Point2D(0.9, 0.12),
            br = Point2D(0.88, 0.9),
            bl = Point2D(0.12, 0.88),
            top = Point2D(0.5, 0.08),
            right = Point2D(0.93, 0.5),
            bottom = Point2D(0.5, 0.93),
            left = Point2D(0.08, 0.5)
        )

        val r1 = CurvedQuadMath.rotateQuadClockwise(original)
        assertPointEquals(original.bl, r1.tl)
        assertPointEquals(original.tl, r1.tr)
        assertPointEquals(original.tr, r1.br)
        assertPointEquals(original.br, r1.bl)
        assertPointEquals(original.left, r1.top)
        assertPointEquals(original.top, r1.right)
        assertPointEquals(original.right, r1.bottom)
        assertPointEquals(original.bottom, r1.left)

        val r4 = (1..4).fold(original) { acc, _ -> CurvedQuadMath.rotateQuadClockwise(acc) }
        assertPointEquals(original.tl, r4.tl)
        assertPointEquals(original.tr, r4.tr)
        assertPointEquals(original.br, r4.br)
        assertPointEquals(original.bl, r4.bl)
        assertPointEquals(original.top, r4.top)
        assertPointEquals(original.right, r4.right)
        assertPointEquals(original.bottom, r4.bottom)
        assertPointEquals(original.left, r4.left)
    }
}
