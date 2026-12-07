package com.polaroidscanner.app.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.util.SparseIntArray
import android.view.Surface
import android.view.TextureView
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

data class CameraResolutionInfo(
    val cameraId: String,
    val width: Int,
    val height: Int,
    val isUltraHighRes: Boolean,
    val isSuperRes50Mp: Boolean = false
) {
    val megapixels: Double
        get() = (width.toLong() * height.toLong()) / 1_000_000.0

    fun formatCompactBadge(): String {
        if (isSuperRes50Mp) return "50 MP SR"
        val mp = megapixels.roundToInt().coerceAtLeast(1)
        return "$mp MP"
    }

    fun formatDetail(): String {
        if (isSuperRes50Mp) {
            return "50 MP Super-Res (4× ${width}×${height} Burst-Fusion)"
        }
        val mp = megapixels.roundToInt().coerceAtLeast(1)
        return "$mp MP (${width}×${height})"
    }
}

private enum class ResolutionTier {
    ULTRA_HIGH_RES_MAX_MAP,
    STANDARD_HIGH_RES,
    STANDARD_OUTPUT
}

private data class CaptureCandidate(
    val tier: ResolutionTier,
    val size: Size
)

class Camera2Controller(
    private val context: Context,
    private val textureView: TextureView,
    private val onResolutionChanged: (CameraResolutionInfo) -> Unit,
    private val onZoomChanged: (Float) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val TAG = "Camera2Controller"
        private const val HAL_PIXEL_FORMAT_BLOB = 33
        private val ORIENTATIONS = SparseIntArray().apply {
            append(Surface.ROTATION_0, 90)
            append(Surface.ROTATION_90, 0)
            append(Surface.ROTATION_180, 270)
            append(Surface.ROTATION_270, 180)
        }
    }

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var imageReader: ImageReader? = null

    private var activeCameraId: String? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var sensorOrientation: Int = 90
    private var previewSize: Size = Size(1440, 1080)

    private var candidates: List<CaptureCandidate> = emptyList()
    private var candidateIndex: Int = 0
    private var hasVendorHighResSensor: Boolean = false

    private var torchEnabled: Boolean = false
    private var zoomRatio: Float = 1.0f
    private var minZoomRatio: Float = 1.0f
    private var maxZoomRatio: Float = 4.0f

    private var isOpening: Boolean = false
    private var isStarted: Boolean = false
    private val previewContentRect = RectF()

    @Volatile
    private var pendingCaptureCallback: ((Result<File>) -> Unit)? = null
    private var pendingCaptureFile: File? = null

    fun getPreviewContentRect(): RectF = RectF(previewContentRect)

    fun isSuperResBurstMode(): Boolean = getCurrentResolutionInfo()?.isSuperRes50Mp == true

    fun start() {
        if (isStarted) return
        isStarted = true
        startBackgroundThread()

        if (textureView.isAvailable) {
            openBestCamera()
        } else {
            textureView.surfaceTextureListener = surfaceTextureListener
        }
    }

    fun stop() {
        isStarted = false
        closeCamera()
        stopBackgroundThread()
    }

    fun setTorch(enabled: Boolean) {
        torchEnabled = enabled
        updateRepeatingPreview()
    }

    fun isTorchEnabled(): Boolean = torchEnabled

    fun getZoomRatio(): Float = zoomRatio

    fun getMaxZoomRatio(): Float = maxZoomRatio

    fun setZoomRatio(ratio: Float) {
        val clamped = ratio.coerceIn(minZoomRatio, maxZoomRatio)
        if (abs(clamped - zoomRatio) < 0.01f) return
        zoomRatio = clamped
        updateRepeatingPreview()
        onZoomChanged(zoomRatio)
    }

    fun getCurrentResolutionInfo(): CameraResolutionInfo? {
        val id = activeCameraId ?: return null
        val cand = candidates.getOrNull(candidateIndex) ?: return null
        val pixels = cand.size.width.toLong() * cand.size.height.toLong()
        val nativeUltra = cand.tier == ResolutionTier.ULTRA_HIGH_RES_MAX_MAP && pixels >= 35_000_000L
        val superRes = !nativeUltra && hasVendorHighResSensor && pixels >= 10_000_000L
        return CameraResolutionInfo(
            cameraId = id,
            width = cand.size.width,
            height = cand.size.height,
            isUltraHighRes = nativeUltra,
            isSuperRes50Mp = superRes
        )
    }

    fun focusAt(viewX: Float, viewY: Float) {
        val session = captureSession ?: return
        val chars = activeCharacteristics ?: return
        if (textureView.width <= 0 || textureView.height <= 0) return
        if ((chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) <= 0) return
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
        val builder = previewRequestBuilder ?: return
        val handler = backgroundHandler ?: return

        val viewW = textureView.width.toFloat().coerceAtLeast(1f)
        val viewH = textureView.height.toFloat().coerceAtLeast(1f)

        val invMatrix = Matrix()
        val currentMatrix = Matrix()
        textureView.getTransform(currentMatrix)
        val pts = floatArrayOf(viewX, viewY)
        if (currentMatrix.invert(invMatrix)) {
            invMatrix.mapPoints(pts)
        }
        val nx = (pts[0] / viewW).coerceIn(0f, 1f)
        val ny = (pts[1] / viewH).coerceIn(0f, 1f)

        val sensorNx: Float
        val sensorNy: Float
        when (sensorOrientation) {
            90 -> {
                sensorNx = ny
                sensorNy = 1f - nx
            }
            180 -> {
                sensorNx = 1f - nx
                sensorNy = 1f - ny
            }
            270 -> {
                sensorNx = 1f - ny
                sensorNy = nx
            }
            else -> {
                sensorNx = nx
                sensorNy = ny
            }
        }

        val cx = (activeArray.left + sensorNx * activeArray.width()).roundToInt()
        val cy = (activeArray.top + sensorNy * activeArray.height()).roundToInt()
        val halfBox = (min(activeArray.width(), activeArray.height()) * 0.08f).roundToInt().coerceAtLeast(32)
        val focusRect = Rect(
            (cx - halfBox).coerceIn(activeArray.left, activeArray.right - 1),
            (cy - halfBox).coerceIn(activeArray.top, activeArray.bottom - 1),
            (cx + halfBox).coerceIn(activeArray.left + 1, activeArray.right),
            (cy + halfBox).coerceIn(activeArray.top + 1, activeArray.bottom)
        )
        val region = arrayOf(MeteringRectangle(focusRect, MeteringRectangle.METERING_WEIGHT_MAX - 1))

        try {
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, region)
            builder.set(CaptureRequest.CONTROL_AE_REGIONS, region)
            builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            applyZoomToBuilder(builder)
            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    try {
                        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                        builder.set(
                            CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                        )
                        applyZoomToBuilder(builder)
                        session.setRepeatingRequest(builder.build(), null, handler)
                    } catch (_: Exception) {
                    }
                }
            }, handler)
        } catch (e: Exception) {
            Log.w(TAG, "Tap to focus failed", e)
        }
    }

    fun capturePhoto(outputFile: File, displayRotation: Int, callback: (Result<File>) -> Unit) {
        val device = cameraDevice
        val session = captureSession
        val reader = imageReader
        val handler = backgroundHandler
        val cand = candidates.getOrNull(candidateIndex)

        if (device == null || session == null || reader == null || handler == null || cand == null) {
            callback(Result.failure(IllegalStateException("Kamera ist noch nicht bereit.")))
            return
        }
        if (pendingCaptureCallback != null) {
            callback(Result.failure(IllegalStateException("Aufnahme läuft bereits.")))
            return
        }

        pendingCaptureFile = outputFile
        pendingCaptureCallback = callback

        try {
            val builder = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            builder.addTarget(reader.surface)

            if (cand.tier == ResolutionTier.ULTRA_HIGH_RES_MAX_MAP &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ) {
                builder.set(
                    CaptureRequest.SENSOR_PIXEL_MODE,
                    CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.set(
                    CaptureRequest.SENSOR_PIXEL_MODE,
                    CameraMetadata.SENSOR_PIXEL_MODE_DEFAULT
                )
            }

            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
            builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            builder.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_HIGH_QUALITY)
            builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            )
            applyZoomToBuilder(builder)

            val deviceOrient = ORIENTATIONS.get(displayRotation, 90)
            val jpegOrientation = (deviceOrient + sensorOrientation + 270) % 360
            builder.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)

            session.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    Log.w(TAG, "Capture failed on tier=${cand.tier} ${cand.size}: ${failure.reason}")
                    if (candidateIndex + 1 < candidates.size) {
                        val savedCb = pendingCaptureCallback
                        val savedFile = pendingCaptureFile
                        pendingCaptureCallback = null
                        pendingCaptureFile = null
                        candidateIndex++
                        createCaptureSessionInternal { ok ->
                            if (ok && savedCb != null && savedFile != null) {
                                capturePhoto(savedFile, displayRotation, savedCb)
                            } else {
                                savedCb?.invoke(Result.failure(IllegalStateException("Aufnahme fehlgeschlagen.")))
                            }
                        }
                    } else {
                        val cb = pendingCaptureCallback
                        pendingCaptureCallback = null
                        pendingCaptureFile = null
                        cb?.invoke(Result.failure(IllegalStateException("Kameraaufnahme fehlgeschlagen.")))
                    }
                }
            }, handler)
        } catch (e: Exception) {
            pendingCaptureCallback = null
            pendingCaptureFile = null
            callback(Result.failure(e))
        }
    }

    /**
     * Captures a rapid multi-frame burst at the sensor's highest un-clamped Camera2 resolution
     * (e.g. 4x 4080x3060 on Samsung's 50MP IMX906) for sub-pixel Super-Resolution fusion.
     */
    fun capturePhotoBurst(
        outputFiles: List<File>,
        displayRotation: Int,
        onProgress: (captured: Int, total: Int) -> Unit,
        callback: (Result<List<File>>) -> Unit
    ) {
        if (outputFiles.isEmpty()) {
            callback(Result.failure(IllegalArgumentException("Keine Zieldateien angegeben.")))
            return
        }
        val captured = ArrayList<File>(outputFiles.size)
        val total = outputFiles.size

        fun captureNext(index: Int) {
            if (index >= total) {
                callback(Result.success(captured))
                return
            }
            onProgress(index + 1, total)
            capturePhoto(outputFiles[index], displayRotation) { res ->
                res.onSuccess { file ->
                    captured.add(file)
                    val handler = backgroundHandler
                    if (index + 1 < total && handler != null) {
                        handler.postDelayed({ captureNext(index + 1) }, 55L)
                    } else {
                        captureNext(index + 1)
                    }
                }.onFailure { err ->
                    if (captured.isNotEmpty()) {
                        Log.w(TAG, "Burst frame ${index + 1}/$total failed, continuing with ${captured.size} frames: ${err.message}")
                        callback(Result.success(captured))
                    } else {
                        callback(Result.failure(err))
                    }
                }
            }
        }

        captureNext(0)
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            if (isStarted) {
                openBestCamera()
            }
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            configureTransform(width, height)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    private fun selectBestBackCamera(): Pair<String, List<CaptureCandidate>>? {
        var bestId: String? = null
        var bestCandidates: List<CaptureCandidate> = emptyList()
        var bestPixels = -1L

        for (id in cameraManager.cameraIdList) {
            val chars = cameraManager.getCameraCharacteristics(id)
            val facing = chars.get(CameraCharacteristics.LENS_FACING)
            if (facing != CameraCharacteristics.LENS_FACING_BACK) continue

            val cands = collectCandidatesForCamera(chars)
            if (cands.isEmpty()) continue
            val topPixels = cands.first().size.width.toLong() * cands.first().size.height.toLong()

            val preferThis = when {
                topPixels > bestPixels -> true
                topPixels == bestPixels && id == "0" -> true
                else -> false
            }
            if (preferThis) {
                bestId = id
                bestCandidates = cands
                bestPixels = topPixels
            }
        }
        return if (bestId != null) Pair(bestId, bestCandidates) else null
    }

    private fun collectCandidatesForCamera(chars: CameraCharacteristics): List<CaptureCandidate> {
        val list = ArrayList<CaptureCandidate>()
        val seen = HashSet<String>()

        fun addSizes(sizes: Array<Size>?, tier: ResolutionTier) {
            if (sizes == null) return
            val sorted = sizes.sortedByDescending { it.width.toLong() * it.height.toLong() }
            var addedForTier = 0
            for (s in sorted) {
                val key = "${tier.name}:${s.width}x${s.height}"
                if (seen.add(key)) {
                    list.add(CaptureCandidate(tier, s))
                    addedForTier++
                    if (addedForTier >= 2) break
                }
            }
        }

        // Tier 1: Standard Android 12+ ultra-high-resolution sensor mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            val hasUltraHighRes = caps?.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR
            ) == true
            if (hasUltraHighRes) {
                val maxMap = chars.get(
                    CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION
                )
                if (maxMap != null) {
                    addSizes(maxMap.getOutputSizes(ImageFormat.JPEG), ResolutionTier.ULTRA_HIGH_RES_MAX_MAP)
                    addSizes(
                        maxMap.getHighResolutionOutputSizes(ImageFormat.JPEG),
                        ResolutionTier.ULTRA_HIGH_RES_MAX_MAP
                    )
                }
            }
        }

        // Tier 2 & 3: Standard StreamConfigurationMap (un-clamped native sensor output, e.g. 4080x3060)
        // Note: Passing Samsung-only vendor sizes (like 8160x6120) directly to ImageReader on non-system
        // packages causes Android's CameraDeviceClient to silently clamp Stream[1] down to 1920x1440.
        // Instead, we detect Samsung's 50MP sensor via querySamsungVendorJpegSizes() and run 4-frame
        // sub-pixel Super-Resolution burst fusion on full un-clamped 4080x3060 frames.
        val stdMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (stdMap != null) {
            addSizes(stdMap.getHighResolutionOutputSizes(ImageFormat.JPEG), ResolutionTier.STANDARD_HIGH_RES)
            addSizes(stdMap.getOutputSizes(ImageFormat.JPEG), ResolutionTier.STANDARD_OUTPUT)
        }

        return list.sortedWith(
            compareByDescending<CaptureCandidate> { it.size.width.toLong() * it.size.height.toLong() }
                .thenBy { it.tier.ordinal }
        )
    }

    private fun querySamsungVendorJpegSizes(chars: CameraCharacteristics): List<Size> {
        val result = ArrayList<Size>()
        val keyNames = listOf(
            "samsung.android.scaler.availablePictureStreamConfigurations",
            "samsung.android.scaler.availableTetraPictureStreamConfigurations",
            "samsung.android.scaler.availableFullPictureStreamConfigurations",
            "samsung.android.scaler.availableFullTetraPictureStreamConfigurations"
        )
        for (name in keyNames) {
            try {
                val key = CameraCharacteristics.Key(name, IntArray::class.java)
                val raw = chars.get(key) ?: continue
                var i = 0
                while (i + 3 < raw.size) {
                    val format = raw[i]
                    val w = raw[i + 1]
                    val h = raw[i + 2]
                    val isInput = raw[i + 3]
                    val isJpegOrBlob = format == HAL_PIXEL_FORMAT_BLOB || format == ImageFormat.JPEG
                    if (isJpegOrBlob && isInput == 0 && w >= 4000 && h >= 3000) {
                        val pixels = w.toLong() * h.toLong()
                        if (pixels > 20_000_000L) {
                            result.add(Size(w, h))
                        }
                    }
                    i += 4
                }
            } catch (_: Exception) {
                // Vendor tag not present on non-Samsung devices
            }
        }
        return result.distinctBy { "${it.width}x${it.height}" }
            .sortedByDescending { it.width.toLong() * it.height.toLong() }
    }

    @SuppressLint("MissingPermission")
    private fun openBestCamera() {
        if (isOpening || cameraDevice != null) return
        val handler = backgroundHandler ?: return

        try {
            val selected = selectBestBackCamera()
            if (selected == null) {
                onError("Keine Rückkamera gefunden.")
                return
            }
            val (camId, cands) = selected
            val chars = cameraManager.getCameraCharacteristics(camId)
            activeCameraId = camId
            activeCharacteristics = chars
            hasVendorHighResSensor = querySamsungVendorJpegSizes(chars).isNotEmpty()
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            candidates = cands
            candidateIndex = 0

            // Configure zoom limits (stay >= 1.0x so we keep the main high-res sensor)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
                minZoomRatio = 1.0f
                maxZoomRatio = (range?.upper ?: 4.0f).coerceIn(1.0f, 6.0f)
            } else {
                val maxDig = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4.0f
                minZoomRatio = 1.0f
                maxZoomRatio = maxDig.coerceIn(1.0f, 6.0f)
            }
            zoomRatio = zoomRatio.coerceIn(minZoomRatio, maxZoomRatio)
            onZoomChanged(zoomRatio)

            val stdMap = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val targetAspect = cands.first().size.let { it.width.toDouble() / it.height.toDouble() }
            previewSize = choosePreviewSize(stdMap, targetAspect)

            textureView.post {
                configureTransform(textureView.width, textureView.height)
            }

            isOpening = true
            cameraManager.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    isOpening = false
                    cameraDevice = camera
                    createCaptureSessionInternal()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    isOpening = false
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    isOpening = false
                    camera.close()
                    cameraDevice = null
                    this@Camera2Controller.onError("Kamerafehler ($error).")
                }
            }, handler)
        } catch (e: SecurityException) {
            isOpening = false
            onError("Kameraberechtigung fehlt.")
        } catch (e: Exception) {
            isOpening = false
            onError("Kamera konnte nicht gestartet werden: ${e.message}")
        }
    }

    private fun choosePreviewSize(map: StreamConfigurationMap?, targetAspect: Double): Size {
        val sizes = map?.getOutputSizes(SurfaceTexture::class.java) ?: return Size(1440, 1080)
        val filtered = sizes.filter { it.width <= 1920 && it.height <= 1920 && it.width >= 640 }
        val pool = if (filtered.isNotEmpty()) filtered else sizes.toList()
        return pool.minWithOrNull(
            compareBy<Size> { abs(it.width.toDouble() / it.height.toDouble() - targetAspect) }
                .thenByDescending { it.width * it.height }
        ) ?: Size(1440, 1080)
    }

    private fun createCaptureSessionInternal(onReady: ((Boolean) -> Unit)? = null) {
        val device = cameraDevice ?: run {
            onReady?.invoke(false)
            return
        }
        val handler = backgroundHandler ?: run {
            onReady?.invoke(false)
            return
        }
        val surfaceTexture = textureView.surfaceTexture ?: run {
            onReady?.invoke(false)
            return
        }
        val cand = candidates.getOrNull(candidateIndex) ?: run {
            onError("Keine unterstützte Kameraauflösung gefunden.")
            onReady?.invoke(false)
            return
        }

        Log.i(
            TAG,
            "Trying session cam=$activeCameraId tier=${cand.tier} size=${cand.size.width}x${cand.size.height} vendor50mp=$hasVendorHighResSensor"
        )

        try {
            captureSession?.close()
            captureSession = null
            imageReader?.close()
            imageReader = null

            surfaceTexture.setDefaultBufferSize(previewSize.width, previewSize.height)
            val previewSurface = Surface(surfaceTexture)

            val reader = ImageReader.newInstance(
                cand.size.width,
                cand.size.height,
                ImageFormat.JPEG,
                2
            )
            reader.setOnImageAvailableListener({ ir ->
                val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
                val file = pendingCaptureFile
                val cb = pendingCaptureCallback
                pendingCaptureFile = null
                pendingCaptureCallback = null
                try {
                    val buffer = image.planes[0].buffer
                    val bytes = ByteArray(buffer.remaining())
                    buffer.get(bytes)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    Log.i(TAG, "Captured JPEG: ${bounds.outWidth}x${bounds.outHeight} (${bytes.size / 1024} KB)")
                    if (file != null) {
                        FileOutputStream(file).use { it.write(bytes) }
                        cb?.invoke(Result.success(file))
                    } else {
                        cb?.invoke(Result.failure(IllegalStateException("Zieldatei fehlt.")))
                    }
                } catch (e: Exception) {
                    cb?.invoke(Result.failure(e))
                } finally {
                    image.close()
                }
            }, handler)
            imageReader = reader

            val stateCallback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (cameraDevice == null) {
                        session.close()
                        onReady?.invoke(false)
                        return
                    }
                    Log.i(
                        TAG,
                        "Session configured OK: cam=$activeCameraId tier=${cand.tier} ${cand.size.width}x${cand.size.height} superRes50Mp=${isSuperResBurstMode()}"
                    )
                    captureSession = session
                    try {
                        val previewBuilder =
                            device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                        previewBuilder.addTarget(previewSurface)
                        previewBuilder.set(
                            CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                        )
                        previewBuilder.set(
                            CaptureRequest.CONTROL_AE_MODE,
                            CaptureRequest.CONTROL_AE_MODE_ON
                        )
                        previewBuilder.set(
                            CaptureRequest.FLASH_MODE,
                            if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH
                            else CaptureRequest.FLASH_MODE_OFF
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            previewBuilder.set(
                                CaptureRequest.SENSOR_PIXEL_MODE,
                                CameraMetadata.SENSOR_PIXEL_MODE_DEFAULT
                            )
                        }
                        applyZoomToBuilder(previewBuilder)
                        previewRequestBuilder = previewBuilder
                        session.setRepeatingRequest(previewBuilder.build(), null, handler)

                        getCurrentResolutionInfo()?.let { info ->
                            onResolutionChanged(info)
                        }
                        onReady?.invoke(true)
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed starting preview", e)
                        onReady?.invoke(false)
                    }
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    Log.w(TAG, "Session configure failed for tier=${cand.tier} ${cand.size}")
                    if (candidateIndex + 1 < candidates.size) {
                        candidateIndex++
                        createCaptureSessionInternal(onReady)
                    } else {
                        onError("Kamerasitzung konnte nicht konfiguriert werden.")
                        onReady?.invoke(false)
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val previewOut = OutputConfiguration(previewSurface)
                val captureOut = OutputConfiguration(reader.surface)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    cand.tier == ResolutionTier.ULTRA_HIGH_RES_MAX_MAP
                ) {
                    previewOut.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_DEFAULT)
                    captureOut.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                }
                val executor = Executor { runnable -> handler.post(runnable) }
                val sessionConfig = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(previewOut, captureOut),
                    executor,
                    stateCallback
                )
                device.createCaptureSession(sessionConfig)
            } else {
                @Suppress("DEPRECATION")
                device.createCaptureSession(
                    listOf(previewSurface, reader.surface),
                    stateCallback,
                    handler
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "Exception creating session for tier=${cand.tier} ${cand.size}", e)
            if (candidateIndex + 1 < candidates.size) {
                candidateIndex++
                createCaptureSessionInternal(onReady)
            } else {
                onError("Kamerazugriff fehlgeschlagen.")
                onReady?.invoke(false)
            }
        }
    }

    private fun applyZoomToBuilder(builder: CaptureRequest.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoomRatio)
        } else {
            val active = activeCharacteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
                ?: return
            val cropW = (active.width() / zoomRatio).roundToInt().coerceAtLeast(1)
            val cropH = (active.height() / zoomRatio).roundToInt().coerceAtLeast(1)
            val left = active.left + (active.width() - cropW) / 2
            val top = active.top + (active.height() - cropH) / 2
            builder.set(
                CaptureRequest.SCALER_CROP_REGION,
                Rect(left, top, left + cropW, top + cropH)
            )
        }
    }

    private fun updateRepeatingPreview() {
        val session = captureSession ?: return
        val builder = previewRequestBuilder ?: return
        val handler = backgroundHandler ?: return
        try {
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (torchEnabled) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            applyZoomToBuilder(builder)
            session.setRepeatingRequest(builder.build(), null, handler)
        } catch (e: Exception) {
            Log.w(TAG, "Updating repeating preview failed", e)
        }
    }

    fun configureTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0) return
        val bufferW: Float
        val bufferH: Float
        if (sensorOrientation == 90 || sensorOrientation == 270) {
            bufferW = previewSize.height.toFloat()
            bufferH = previewSize.width.toFloat()
        } else {
            bufferW = previewSize.width.toFloat()
            bufferH = previewSize.height.toFloat()
        }

        val viewRect = RectF(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val bufAspect = bufferW / bufferH

        val scaleX: Float
        val scaleY: Float
        if (bufAspect > viewAspect) {
            scaleX = 1f
            scaleY = viewAspect / bufAspect
        } else {
            scaleX = bufAspect / viewAspect
            scaleY = 1f
        }

        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewRect.centerX(), viewRect.centerY())
        previewContentRect.set(0f, 0f, viewWidth.toFloat(), viewHeight.toFloat())
        matrix.mapRect(previewContentRect)
        textureView.setTransform(matrix)
    }

    private fun closeCamera() {
        try {
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            imageReader?.close()
            imageReader = null
            previewRequestBuilder = null
        } catch (_: Exception) {
        }
    }

    private fun startBackgroundThread() {
        if (backgroundThread != null) return
        backgroundThread = HandlerThread("Camera2Bg").also {
            it.start()
            backgroundHandler = Handler(it.looper)
        }
    }

    private fun stopBackgroundThread() {
        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join(500)
        } catch (_: InterruptedException) {
        }
        backgroundThread = null
        backgroundHandler = null
    }
}
