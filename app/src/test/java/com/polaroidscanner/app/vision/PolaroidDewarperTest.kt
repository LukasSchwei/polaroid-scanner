package com.polaroidscanner.app.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sin

class PolaroidDewarperTest {

    @Test
    fun estimateSubPixelShift_recoversKnownIntegerShift() {
        val w = 160
        val h = 160
        fun pattern(x: Double, y: Double): Int {
            val v = 128.0 + 60.0 * sin(x * 0.14) * sin(y * 0.11) + 40.0 * sin((x + y) * 0.08)
            return v.toInt().coerceIn(0, 255)
        }

        val shiftX = 5
        val shiftY = -4
        val base = ByteArray(w * h)
        val frame = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                base[y * w + x] = pattern(x.toDouble(), y.toDouble()).toByte()
                // frame(x + shiftX, y + shiftY) == base(x, y) => frame(u, v) = base(u - shiftX, v - shiftY)
                frame[y * w + x] = pattern((x - shiftX).toDouble(), (y - shiftY).toDouble()).toByte()
            }
        }

        val est = PolaroidDewarper.estimateSubPixelShift(base, frame, w, h, maxShift = 16)
        assertTrue("Expected shift estimate to be accepted", est.accepted)
        assertEquals(shiftX.toDouble(), est.dx, 0.35)
        assertEquals(shiftY.toDouble(), est.dy, 0.35)
    }
}
