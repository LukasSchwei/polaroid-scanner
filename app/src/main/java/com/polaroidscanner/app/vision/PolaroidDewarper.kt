package com.polaroidscanner.app.vision

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import androidx.exifinterface.media.ExifInterface
import com.polaroidscanner.app.math.CurvedQuad
import com.polaroidscanner.app.math.CurvedQuadMath
import com.polaroidscanner.app.math.CurvedQuadSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.io.File
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class AspectPreset(val label: String, val ratio: Double?) {
    CLASSIC("Classic", 88.0 / 107.0),
    GO("Go", 54.0 / 67.0),
    SQUARE("Quadrat", 1.0),
    AUTO("Auto", null)
}

object PolaroidDewarper {

    private const val MAX_OUTPUT_LONG_SIDE = 3600
    private const val MAX_SR_OUTPUT_LONG_SIDE = 4400
    private const val MIN_OUTPUT_LONG_SIDE = 1200

    fun readExifRotationDegrees(file: File): Int {
        return try {
            val exif = ExifInterface(file.absolutePath)
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }
    }

    /**
     * Decodes a display-sized upright preview bitmap (max 1600px) for fast edge detection
     * and interactive handle dragging without allocating 50MP in RAM.
     */
    fun decodeDisplayPreview(file: File, maxLongSide: Int = 1600): Bitmap {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) {
            throw IllegalStateException("Bild konnte nicht gelesen werden.")
        }

        var sample = 1
        val longSide = max(rawW, rawH)
        while (longSide / (sample * 2) >= maxLongSide) {
            sample *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val sampled = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            ?: throw IllegalStateException("Vorschaubild konnte nicht dekodiert werden.")

        val degrees = readExifRotationDegrees(file)
        if (degrees == 0) return sampled

        val matrix = android.graphics.Matrix().apply { postRotate(degrees.toFloat()) }
        val rotated = Bitmap.createBitmap(sampled, 0, 0, sampled.width, sampled.height, matrix, true)
        if (rotated !== sampled) {
            sampled.recycle()
        }
        return rotated
    }

    suspend fun dewarp(
        imageFile: File,
        normalizedQuad: CurvedQuad,
        aspectPreset: AspectPreset,
        enhance: Boolean,
        extraRotationSteps: Int = 0
    ): Bitmap {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(imageFile.absolutePath, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) {
            throw IllegalStateException("Ungültige Bildgröße.")
        }

        val exifDegrees = readExifRotationDegrees(imageFile)
        var effectiveQuad = normalizedQuad
        val steps = ((extraRotationSteps % 4) + 4) % 4
        repeat(steps) {
            effectiveQuad = CurvedQuadMath.rotateQuadClockwise(effectiveQuad)
        }

        val rawQuad = CurvedQuadMath.mapQuadToRawPixels(effectiveQuad, rawW, rawH, exifDegrees)
        val rawSurface = CurvedQuadSurface(rawQuad)
        val bbox = rawSurface.boundingBox(samples = 16)
        val (arcW, arcH) = rawSurface.estimateArcLengths(samples = 16)

        val margin = 16
        val cropRect = Rect(
            floor(bbox.left - margin).toInt().coerceIn(0, rawW - 1),
            floor(bbox.top - margin).toInt().coerceIn(0, rawH - 1),
            ceil(bbox.right + margin).toInt().coerceIn(1, rawW),
            ceil(bbox.bottom + margin).toInt().coerceIn(1, rawH)
        )
        if (cropRect.width() < 8 || cropRect.height() < 8) {
            throw IllegalStateException("Auswahlbereich ist zu klein.")
        }

        val (regionBitmap, regionScale) = decodeRegionWithOomFallback(imageFile, cropRect)
        try {
            val localQuad = rawQuad
                .translated(-cropRect.left.toDouble(), -cropRect.top.toDouble())
                .scaled(regionScale, regionScale)
            val localSurface = CurvedQuadSurface(localQuad)

            val (outW, outH) = computeOutputDimensions(arcW, arcH, aspectPreset, MAX_OUTPUT_LONG_SIDE)
            val srcW = regionBitmap.width
            val srcH = regionBitmap.height
            val srcPixels = IntArray(srcW * srcH)
            regionBitmap.getPixels(srcPixels, 0, srcW, 0, 0, srcW, srcH)

            val outPixels = IntArray(outW * outH)
            renderDewarpedParallel(localSurface, srcPixels, srcW, srcH, outPixels, outW, outH)

            if (enhance) {
                applyGentleClarityEnhance(outPixels)
            }

            return Bitmap.createBitmap(outPixels, outW, outH, Bitmap.Config.ARGB_8888)
        } finally {
            regionBitmap.recycle()
        }
    }

    /**
     * Multi-Frame Super-Resolution (MFSR) dewarping for 50MP SR bursts (e.g. 4x 12.5MP frames).
     * Decodes only the Polaroid bounding region one frame at a time (low peak RAM), estimates
     * sub-pixel shift relative to frame 0, fuses aligned frames directly in dewarped Polaroid
     * space, and restores micro-detail with gentle unsharp masking.
     */
    suspend fun dewarpMultiFrame(
        imageFiles: List<File>,
        normalizedQuad: CurvedQuad,
        aspectPreset: AspectPreset,
        enhance: Boolean,
        extraRotationSteps: Int = 0
    ): Bitmap {
        val validFiles = imageFiles.filter { it.exists() && it.length() > 0L }
        if (validFiles.isEmpty()) {
            throw IllegalStateException("Keine gültige Bilddatei vorhanden.")
        }
        if (validFiles.size == 1) {
            return dewarp(validFiles.first(), normalizedQuad, aspectPreset, enhance, extraRotationSteps)
        }

        val baseFile = validFiles.first()
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(baseFile.absolutePath, boundsOpts)
        val rawW = boundsOpts.outWidth
        val rawH = boundsOpts.outHeight
        if (rawW <= 0 || rawH <= 0) {
            throw IllegalStateException("Ungültige Bildgröße.")
        }

        val exifDegrees = readExifRotationDegrees(baseFile)
        var effectiveQuad = normalizedQuad
        val steps = ((extraRotationSteps % 4) + 4) % 4
        repeat(steps) {
            effectiveQuad = CurvedQuadMath.rotateQuadClockwise(effectiveQuad)
        }

        val rawQuad = CurvedQuadMath.mapQuadToRawPixels(effectiveQuad, rawW, rawH, exifDegrees)
        val rawSurface = CurvedQuadSurface(rawQuad)
        val bbox = rawSurface.boundingBox(samples = 16)
        val (arcW, arcH) = rawSurface.estimateArcLengths(samples = 16)

        val margin = 32
        val cropRect = Rect(
            floor(bbox.left - margin).toInt().coerceIn(0, rawW - 1),
            floor(bbox.top - margin).toInt().coerceIn(0, rawH - 1),
            ceil(bbox.right + margin).toInt().coerceIn(1, rawW),
            ceil(bbox.bottom + margin).toInt().coerceIn(1, rawH)
        )
        if (cropRect.width() < 8 || cropRect.height() < 8) {
            throw IllegalStateException("Auswahlbereich ist zu klein.")
        }

        // Upscale target by ~1.35x relative to single-frame arc length (up to 4400px) so 4-frame
        // sub-pixel fusion recovers crisp 50MP-class detail across the Polaroid area.
        val (outW, outH) = computeOutputDimensions(
            arcW = arcW * 1.35,
            arcH = arcH * 1.35,
            aspectPreset = aspectPreset,
            maxLongSide = MAX_SR_OUTPUT_LONG_SIDE
        )

        val accR = FloatArray(outW * outH)
        val accG = FloatArray(outW * outH)
        val accB = FloatArray(outW * outH)
        var totalWeight = 0f

        val (baseBitmap, baseScale) = decodeRegionWithOomFallback(baseFile, cropRect)
        val baseW = baseBitmap.width
        val baseH = baseBitmap.height
        val baseLuma: ByteArray
        try {
            val basePixels = IntArray(baseW * baseH)
            baseBitmap.getPixels(basePixels, 0, baseW, 0, 0, baseW, baseH)
            baseLuma = extractLumaBytes(basePixels)

            val baseQuad = rawQuad
                .translated(-cropRect.left.toDouble(), -cropRect.top.toDouble())
                .scaled(baseScale, baseScale)
            val baseSurface = CurvedQuadSurface(baseQuad)

            accumulateDewarpedParallel(
                surface = baseSurface,
                srcPixels = basePixels,
                srcW = baseW,
                srcH = baseH,
                dx = 0.0,
                dy = 0.0,
                weight = 1.0f,
                accR = accR,
                accG = accG,
                accB = accB,
                outW = outW,
                outH = outH
            )
            totalWeight += 1.0f
        } finally {
            baseBitmap.recycle()
        }

        for (idx in 1 until validFiles.size) {
            val frameFile = validFiles[idx]
            val fBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(frameFile.absolutePath, fBounds)
            if (fBounds.outWidth != rawW || fBounds.outHeight != rawH) continue

            val (frameBmp, frameScale) = try {
                decodeRegionWithOomFallback(frameFile, cropRect)
            } catch (_: Exception) {
                continue
            }
            try {
                if (frameBmp.width != baseW || frameBmp.height != baseH) continue
                val framePixels = IntArray(baseW * baseH)
                frameBmp.getPixels(framePixels, 0, baseW, 0, 0, baseW, baseH)
                val frameLuma = extractLumaBytes(framePixels)

                val shift = estimateSubPixelShift(baseLuma, frameLuma, baseW, baseH, maxShift = 20)
                if (!shift.accepted) continue

                val frameQuad = rawQuad
                    .translated(-cropRect.left.toDouble(), -cropRect.top.toDouble())
                    .scaled(frameScale, frameScale)
                val frameSurface = CurvedQuadSurface(frameQuad)

                accumulateDewarpedParallel(
                    surface = frameSurface,
                    srcPixels = framePixels,
                    srcW = baseW,
                    srcH = baseH,
                    dx = shift.dx,
                    dy = shift.dy,
                    weight = shift.weight,
                    accR = accR,
                    accG = accG,
                    accB = accB,
                    outW = outW,
                    outH = outH
                )
                totalWeight += shift.weight
            } finally {
                frameBmp.recycle()
            }
        }

        val invWeight = if (totalWeight > 0f) 1.0f / totalWeight else 1.0f
        val outPixels = IntArray(outW * outH)
        for (i in outPixels.indices) {
            val r = (accR[i] * invWeight + 0.5f).toInt().coerceIn(0, 255)
            val g = (accG[i] * invWeight + 0.5f).toInt().coerceIn(0, 255)
            val b = (accB[i] * invWeight + 0.5f).toInt().coerceIn(0, 255)
            outPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        if (totalWeight > 1.25f) {
            applyMicroDetailSharpen(outPixels, outW, outH, amount = 0.32f)
        }
        if (enhance) {
            applyGentleClarityEnhance(outPixels)
        }

        return Bitmap.createBitmap(outPixels, outW, outH, Bitmap.Config.ARGB_8888)
    }

    internal data class ShiftEstimate(
        val dx: Double,
        val dy: Double,
        val meanAbsDiff: Double,
        val weight: Float,
        val accepted: Boolean
    )

    internal fun extractLumaBytes(pixels: IntArray): ByteArray {
        val out = ByteArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            out[i] = (((77 * r + 150 * g + 29 * b) ushr 8) and 0xFF).toByte()
        }
        return out
    }

    /**
     * Coarse-to-fine translation estimator with parabolic sub-pixel refinement.
     * Finds (dx, dy) such that frame(x + dx, y + dy) aligns with base(x, y).
     */
    internal fun estimateSubPixelShift(
        baseLuma: ByteArray,
        frameLuma: ByteArray,
        w: Int,
        h: Int,
        maxShift: Int = 20
    ): ShiftEstimate {
        if (w < maxShift * 2 + 16 || h < maxShift * 2 + 16) {
            return ShiftEstimate(0.0, 0.0, 0.0, 1.0f, true)
        }

        val xStart = max(maxShift + 4, (w * 0.18).toInt())
        val xEnd = min(w - maxShift - 4, (w * 0.82).toInt())
        val yStart = max(maxShift + 4, (h * 0.18).toInt())
        val yEnd = min(h - maxShift - 4, (h * 0.82).toInt())
        val coarseStep = max(4, min(xEnd - xStart, yEnd - yStart) / 36)
        val fineStep = max(2, coarseStep / 2)

        fun sadAt(dx: Int, dy: Int, step: Int): Double {
            var sum = 0L
            var count = 0
            var y = yStart
            while (y < yEnd) {
                val baseRow = y * w
                val frameRow = (y + dy) * w + dx
                var x = xStart
                while (x < xEnd) {
                    val a = baseLuma[baseRow + x].toInt() and 0xFF
                    val b = frameLuma[frameRow + x].toInt() and 0xFF
                    sum += kotlin.math.abs(a - b)
                    count++
                    x += step
                }
                y += step
            }
            return if (count > 0) sum.toDouble() / count.toDouble() else Double.MAX_VALUE
        }

        var bestDx = 0
        var bestDy = 0
        var bestCost = Double.MAX_VALUE
        var dy = -maxShift
        while (dy <= maxShift) {
            var dx = -maxShift
            while (dx <= maxShift) {
                val c = sadAt(dx, dy, coarseStep)
                if (c < bestCost) {
                    bestCost = c
                    bestDx = dx
                    bestDy = dy
                }
                dx += 2
            }
            dy += 2
        }

        var refinedDx = bestDx
        var refinedDy = bestDy
        var refinedCost = Double.MAX_VALUE
        for (oy in -2..2) {
            for (ox in -2..2) {
                val cx = (bestDx + ox).coerceIn(-maxShift, maxShift)
                val cy = (bestDy + oy).coerceIn(-maxShift, maxShift)
                val c = sadAt(cx, cy, fineStep)
                if (c < refinedCost) {
                    refinedCost = c
                    refinedDx = cx
                    refinedDy = cy
                }
            }
        }

        val c0 = sadAt(refinedDx, refinedDy, fineStep)
        val subX = if (refinedDx > -maxShift && refinedDx < maxShift) {
            val cm = sadAt(refinedDx - 1, refinedDy, fineStep)
            val cp = sadAt(refinedDx + 1, refinedDy, fineStep)
            val denom = 2.0 * (cm - 2.0 * c0 + cp)
            if (denom > 1e-6) ((cm - cp) / denom).coerceIn(-0.5, 0.5) else 0.0
        } else 0.0

        val subY = if (refinedDy > -maxShift && refinedDy < maxShift) {
            val cm = sadAt(refinedDx, refinedDy - 1, fineStep)
            val cp = sadAt(refinedDx, refinedDy + 1, fineStep)
            val denom = 2.0 * (cm - 2.0 * c0 + cp)
            if (denom > 1e-6) ((cm - cp) / denom).coerceIn(-0.5, 0.5) else 0.0
        } else 0.0

        val accepted = c0 < 24.0
        val weight = when {
            !accepted -> 0f
            c0 < 8.0 -> 1.0f
            c0 < 16.0 -> 0.75f
            else -> 0.45f
        }
        return ShiftEstimate(refinedDx + subX, refinedDy + subY, c0, weight, accepted)
    }

    private suspend fun accumulateDewarpedParallel(
        surface: CurvedQuadSurface,
        srcPixels: IntArray,
        srcW: Int,
        srcH: Int,
        dx: Double,
        dy: Double,
        weight: Float,
        accR: FloatArray,
        accG: FloatArray,
        accB: FloatArray,
        outW: Int,
        outH: Int
    ) = coroutineScope {
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        val rowsPerWorker = max(1, (outH + workers - 1) / workers)
        val maxSrcX = (srcW - 1).toDouble()
        val maxSrcY = (srcH - 1).toDouble()
        val invW = if (outW > 1) 1.0 / (outW - 1) else 1.0
        val invH = if (outH > 1) 1.0 / (outH - 1) else 1.0

        val jobs = (0 until workers).map { workerIdx ->
            val yStart = workerIdx * rowsPerWorker
            val yEnd = min(outH, yStart + rowsPerWorker)
            async(Dispatchers.Default) {
                for (y in yStart until yEnd) {
                    val v = y * invH
                    val rowOffset = y * outW
                    for (x in 0 until outW) {
                        val u = x * invW
                        val pt = surface.evaluate(u, v)
                        val sx = (pt.x + dx).coerceIn(0.0, maxSrcX)
                        val sy = (pt.y + dy).coerceIn(0.0, maxSrcY)
                        val x0 = sx.toInt().coerceIn(0, srcW - 1)
                        val y0 = sy.toInt().coerceIn(0, srcH - 1)
                        val x1 = min(x0 + 1, srcW - 1)
                        val y1 = min(y0 + 1, srcH - 1)

                        val fx = sx - x0
                        val fy = sy - y0
                        val w00 = (1.0 - fx) * (1.0 - fy)
                        val w10 = fx * (1.0 - fy)
                        val w01 = (1.0 - fx) * fy
                        val w11 = fx * fy

                        val c00 = srcPixels[y0 * srcW + x0]
                        val c10 = srcPixels[y0 * srcW + x1]
                        val c01 = srcPixels[y1 * srcW + x0]
                        val c11 = srcPixels[y1 * srcW + x1]

                        val r = (w00 * ((c00 ushr 16) and 0xFF) +
                            w10 * ((c10 ushr 16) and 0xFF) +
                            w01 * ((c01 ushr 16) and 0xFF) +
                            w11 * ((c11 ushr 16) and 0xFF)).toFloat()
                        val g = (w00 * ((c00 ushr 8) and 0xFF) +
                            w10 * ((c10 ushr 8) and 0xFF) +
                            w01 * ((c01 ushr 8) and 0xFF) +
                            w11 * ((c11 ushr 8) and 0xFF)).toFloat()
                        val b = (w00 * (c00 and 0xFF) +
                            w10 * (c10 and 0xFF) +
                            w01 * (c01 and 0xFF) +
                            w11 * (c11 and 0xFF)).toFloat()

                        val outIdx = rowOffset + x
                        accR[outIdx] += r * weight
                        accG[outIdx] += g * weight
                        accB[outIdx] += b * weight
                    }
                }
            }
        }
        jobs.awaitAll()
    }

    private fun applyMicroDetailSharpen(pixels: IntArray, w: Int, h: Int, amount: Float) {
        if (w < 3 || h < 3) return
        val copy = pixels.clone()
        for (y in 1 until h - 1) {
            val row = y * w
            val rowUp = row - w
            val rowDown = row + w
            for (x in 1 until w - 1) {
                val c = copy[row + x]
                val up = copy[rowUp + x]
                val dn = copy[rowDown + x]
                val lt = copy[row + x - 1]
                val rt = copy[row + x + 1]

                val cr = (c ushr 16) and 0xFF
                val cg = (c ushr 8) and 0xFF
                val cb = c and 0xFF

                val avgR = (((up ushr 16) and 0xFF) + ((dn ushr 16) and 0xFF) + ((lt ushr 16) and 0xFF) + ((rt ushr 16) and 0xFF)) * 0.25f
                val avgG = (((up ushr 8) and 0xFF) + ((dn ushr 8) and 0xFF) + ((lt ushr 8) and 0xFF) + ((rt ushr 8) and 0xFF)) * 0.25f
                val avgB = ((up and 0xFF) + (dn and 0xFF) + (lt and 0xFF) + (rt and 0xFF)) * 0.25f

                val nr = (cr + amount * (cr - avgR)).roundToInt().coerceIn(0, 255)
                val ng = (cg + amount * (cg - avgG)).roundToInt().coerceIn(0, 255)
                val nb = (cb + amount * (cb - avgB)).roundToInt().coerceIn(0, 255)
                pixels[row + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }
    }

    private fun decodeRegionWithOomFallback(imageFile: File, cropRect: Rect): Pair<Bitmap, Double> {
        @Suppress("DEPRECATION")
        val decoder = BitmapRegionDecoder.newInstance(imageFile.absolutePath, false)
            ?: throw IllegalStateException("Region-Decoder konnte nicht geöffnet werden.")
        try {
            val cropMax = max(cropRect.width(), cropRect.height())
            var sampleSize = 1
            // Keep decoded region reasonable if full raw crop exceeds ~5200px
            while (cropMax / sampleSize > 5200) {
                sampleSize *= 2
            }

            while (sampleSize <= 8) {
                try {
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val bmp = decoder.decodeRegion(cropRect, opts)
                        ?: throw IllegalStateException("Region konnte nicht dekodiert werden.")
                    return Pair(bmp, 1.0 / sampleSize.toDouble())
                } catch (_: OutOfMemoryError) {
                    System.gc()
                    sampleSize *= 2
                }
            }
            throw IllegalStateException("Nicht genügend Arbeitsspeicher für dieses Bild.")
        } finally {
            decoder.recycle()
        }
    }

    private fun computeOutputDimensions(
        arcW: Double,
        arcH: Double,
        aspectPreset: AspectPreset,
        maxLongSide: Int = MAX_OUTPUT_LONG_SIDE
    ): Pair<Int, Int> {
        val safeW = max(100.0, arcW)
        val safeH = max(100.0, arcH)
        val targetRatio = aspectPreset.ratio ?: (safeW / safeH).coerceIn(0.45, 2.2)

        val baseLong = max(safeW, safeH)
            .roundToInt()
            .coerceIn(MIN_OUTPUT_LONG_SIDE, maxLongSide)

        return if (targetRatio >= 1.0) {
            val outW = baseLong
            val outH = max(320, (baseLong / targetRatio).roundToInt())
            Pair(outW, outH)
        } else {
            val outH = baseLong
            val outW = max(320, (baseLong * targetRatio).roundToInt())
            Pair(outW, outH)
        }
    }

    private suspend fun renderDewarpedParallel(
        surface: CurvedQuadSurface,
        srcPixels: IntArray,
        srcW: Int,
        srcH: Int,
        outPixels: IntArray,
        outW: Int,
        outH: Int
    ) = coroutineScope {
        val workers = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
        val rowsPerWorker = max(1, (outH + workers - 1) / workers)
        val maxSrcX = (srcW - 1).toDouble()
        val maxSrcY = (srcH - 1).toDouble()
        val invW = if (outW > 1) 1.0 / (outW - 1) else 1.0
        val invH = if (outH > 1) 1.0 / (outH - 1) else 1.0

        val jobs = (0 until workers).map { workerIdx ->
            val yStart = workerIdx * rowsPerWorker
            val yEnd = min(outH, yStart + rowsPerWorker)
            async(Dispatchers.Default) {
                for (y in yStart until yEnd) {
                    val v = y * invH
                    val rowOffset = y * outW
                    for (x in 0 until outW) {
                        val u = x * invW
                        val pt = surface.evaluate(u, v)
                        outPixels[rowOffset + x] = sampleBilinearRgb(
                            srcPixels, srcW, srcH,
                            pt.x.coerceIn(0.0, maxSrcX),
                            pt.y.coerceIn(0.0, maxSrcY)
                        )
                    }
                }
            }
        }
        jobs.awaitAll()
    }

    private fun sampleBilinearRgb(
        src: IntArray,
        w: Int,
        h: Int,
        x: Double,
        y: Double
    ): Int {
        val x0 = x.toInt().coerceIn(0, w - 1)
        val y0 = y.toInt().coerceIn(0, h - 1)
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)

        val fx = x - x0
        val fy = y - y0
        val w00 = (1.0 - fx) * (1.0 - fy)
        val w10 = fx * (1.0 - fy)
        val w01 = (1.0 - fx) * fy
        val w11 = fx * fy

        val c00 = src[y0 * w + x0]
        val c10 = src[y0 * w + x1]
        val c01 = src[y1 * w + x0]
        val c11 = src[y1 * w + x1]

        val r = (w00 * ((c00 ushr 16) and 0xFF) +
            w10 * ((c10 ushr 16) and 0xFF) +
            w01 * ((c01 ushr 16) and 0xFF) +
            w11 * ((c11 ushr 16) and 0xFF) + 0.5).toInt().coerceIn(0, 255)
        val g = (w00 * ((c00 ushr 8) and 0xFF) +
            w10 * ((c10 ushr 8) and 0xFF) +
            w01 * ((c01 ushr 8) and 0xFF) +
            w11 * ((c11 ushr 8) and 0xFF) + 0.5).toInt().coerceIn(0, 255)
        val b = (w00 * (c00 and 0xFF) +
            w10 * (c10 and 0xFF) +
            w01 * (c01 and 0xFF) +
            w11 * (c11 and 0xFF) + 0.5).toInt().coerceIn(0, 255)

        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * Gentle 0.5%-99.5% luminance contrast stretch blended at 55% so Polaroid
     * tones remain natural while removing flat scan haze.
     */
    private fun applyGentleClarityEnhance(pixels: IntArray) {
        val hist = IntArray(256)
        val step = max(1, pixels.size / 150_000)
        var sampled = 0
        var i = 0
        while (i < pixels.size) {
            val c = pixels[i]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val lum = (77 * r + 150 * g + 29 * b) ushr 8
            hist[lum]++
            sampled++
            i += step
        }
        if (sampled == 0) return

        val lowTarget = (sampled * 0.005).toInt()
        val highTarget = (sampled * 0.995).toInt()
        var acc = 0
        var low = 0
        var high = 255
        for (bin in 0..255) {
            acc += hist[bin]
            if (acc >= lowTarget) {
                low = bin
                break
            }
        }
        acc = 0
        for (bin in 0..255) {
            acc += hist[bin]
            if (acc >= highTarget) {
                high = bin
                break
            }
        }

        if (high - low < 24) return
        val span = (high - low).toDouble()
        val blend = 0.55

        for (idx in pixels.indices) {
            val c = pixels[idx]
            val r = (c ushr 16) and 0xFF
            val g = (c ushr 8) and 0xFF
            val b = c and 0xFF
            val lum = (77 * r + 150 * g + 29 * b) ushr 8
            if (lum <= 1) continue
            val stretched = (((lum - low) / span) * 255.0).coerceIn(0.0, 255.0)
            val targetLum = lum + blend * (stretched - lum)
            val ratio = (targetLum / lum).coerceIn(0.65, 1.45)
            val nr = (r * ratio).roundToInt().coerceIn(0, 255)
            val ng = (g * ratio).roundToInt().coerceIn(0, 255)
            val nb = (b * ratio).roundToInt().coerceIn(0, 255)
            pixels[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
    }
}
