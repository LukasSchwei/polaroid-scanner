package com.polaroidscanner.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.polaroidscanner.app.camera.Camera2Controller
import com.polaroidscanner.app.camera.CameraResolutionInfo
import com.polaroidscanner.app.databinding.ActivityMainBinding
import com.polaroidscanner.app.math.CurvedQuad
import com.polaroidscanner.app.storage.PolaroidStorage
import com.polaroidscanner.app.vision.AspectPreset
import com.polaroidscanner.app.vision.PolaroidDetector
import com.polaroidscanner.app.vision.PolaroidDewarper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private enum class Stage {
        CAMERA, CROP, PREVIEW
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraController: Camera2Controller
    private lateinit var cameraScaleDetector: ScaleGestureDetector

    private var currentStage: Stage = Stage.CAMERA
    private var rawCaptureFile: File? = null
    private var previewCropBitmap: Bitmap? = null
    private var dewarpedBitmap: Bitmap? = null
    private var lastResInfo: CameraResolutionInfo? = null

    private var enhanceEnabled: Boolean = false
    private var extraRotationSteps: Int = 0
    private var lastSavedUri: Uri? = null
    private var isSavedCurrentScan: Boolean = false
    private var isPinchingCamera: Boolean = false

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (currentStage == Stage.CAMERA) {
                cameraController.start()
            }
        } else {
            binding.tvResolutionBadge.text = "Kamera!"
            Toast.makeText(
                this,
                "Bitte Kameraberechtigung erlauben, um Polaroids zu scannen.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private val legacyStoragePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            saveCurrentDewarpedScan()
        } else {
            Toast.makeText(this, "Speicherberechtigung abgelehnt.", Toast.LENGTH_SHORT).show()
        }
    }

    private val pickGalleryLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            importGalleryUri(uri)
        }
    }

    private val systemCameraLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val file = rawCaptureFile
        if (success && file != null && file.exists() && file.length() > 0L) {
            processRawImageFile(file)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applySystemBarInsets()

        rawCaptureFile = File(cacheDir, "capture_raw.jpg")

        cameraController = Camera2Controller(
            context = this,
            textureView = binding.cameraTextureView,
            onResolutionChanged = { info ->
                lastResInfo = info
                runOnUiThread {
                    binding.tvResolutionBadge.text = info.formatCompactBadge()
                    // Hide redundant 50MP system-camera button if native Camera2 already runs >= 40MP
                    binding.btnSystemCam50Mp.visibility =
                        if (info.megapixels >= 40.0) View.GONE else View.VISIBLE
                }
            },
            onZoomChanged = { zoom ->
                runOnUiThread {
                    updateZoomPillHighlight(zoom)
                }
            },
            onError = { msg ->
                runOnUiThread {
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        )

        cameraScaleDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    isPinchingCamera = true
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val next = cameraController.getZoomRatio() * detector.scaleFactor
                    cameraController.setZoomRatio(next)
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    isPinchingCamera = false
                }
            }
        )

        updateFolderLabel()
        setupCameraControls()
        setupCropControls()
        setupPreviewControls()
        setupBackNavigation()
        switchStage(Stage.CAMERA)
    }

    override fun onResume() {
        super.onResume()
        if (currentStage == Stage.CAMERA) {
            ensureCameraStarted()
        }
    }

    override fun onPause() {
        cameraController.stop()
        super.onPause()
    }

    override fun onDestroy() {
        cameraController.stop()
        binding.ivDewarpedPreview.setImageDrawable(null)
        dewarpedBitmap?.recycle()
        dewarpedBitmap = null
        previewCropBitmap?.recycle()
        previewCropBitmap = null
        super.onDestroy()
    }

    private fun applySystemBarInsets() {
        val topBars = listOf(binding.cameraTopBar, binding.cropTopBar, binding.previewTopBar)
        val bottomBars = listOf(binding.cameraBottomBar, binding.cropBottomBar, binding.previewBottomBar)

        val topBasePaddings = topBars.map {
            intArrayOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom)
        }
        val bottomBasePaddings = bottomBars.map {
            intArrayOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom)
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            topBars.forEachIndexed { idx, view ->
                val base = topBasePaddings[idx]
                view.setPadding(
                    base[0] + bars.left,
                    base[1] + bars.top,
                    base[2] + bars.right,
                    base[3]
                )
            }
            bottomBars.forEachIndexed { idx, view ->
                val base = bottomBasePaddings[idx]
                view.setPadding(
                    base[0] + bars.left,
                    base[1],
                    base[2] + bars.right,
                    base[3] + bars.bottom
                )
            }
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    private fun ensureCameraStarted() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            cameraController.start()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun switchStage(stage: Stage) {
        currentStage = stage
        binding.stageCamera.visibility = if (stage == Stage.CAMERA) View.VISIBLE else View.GONE
        binding.stageCrop.visibility = if (stage == Stage.CROP) View.VISIBLE else View.GONE
        binding.stagePreview.visibility = if (stage == Stage.PREVIEW) View.VISIBLE else View.GONE

        if (stage == Stage.CAMERA) {
            ensureCameraStarted()
        } else {
            cameraController.stop()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when (currentStage) {
                    Stage.PREVIEW -> switchStage(Stage.CROP)
                    Stage.CROP -> switchStage(Stage.CAMERA)
                    Stage.CAMERA -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCameraControls() {
        binding.cameraTextureView.setOnTouchListener { _, event ->
            cameraScaleDetector.onTouchEvent(event)
            if (event.pointerCount == 1 && !isPinchingCamera && event.actionMasked == MotionEvent.ACTION_UP) {
                cameraController.focusAt(event.x, event.y)
                showFocusRing(event.x, event.y)
            }
            true
        }

        binding.tvResolutionBadge.setOnClickListener {
            val info = lastResInfo ?: return@setOnClickListener
            Toast.makeText(this, "Aktive Kamera: ${info.formatDetail()}", Toast.LENGTH_SHORT).show()
        }

        binding.btnSystemCam50Mp.setOnClickListener {
            launchSystemCameraFor50Mp()
        }

        binding.btnTorch.setOnClickListener {
            val next = !cameraController.isTorchEnabled()
            cameraController.setTorch(next)
            binding.btnTorch.alpha = if (next) 1.0f else 0.75f
            binding.btnTorch.setColorFilter(
                ContextCompat.getColor(
                    this,
                    if (next) R.color.accent_gold else R.color.text_primary
                )
            )
        }

        binding.btnFolderPicker.setOnClickListener {
            showFolderPickerDialog()
        }

        binding.btnZoom1x.setOnClickListener { cameraController.setZoomRatio(1.0f) }
        binding.btnZoom15x.setOnClickListener { cameraController.setZoomRatio(1.5f) }
        binding.btnZoom2x.setOnClickListener { cameraController.setZoomRatio(2.0f) }
        binding.btnZoom3x.setOnClickListener { cameraController.setZoomRatio(3.0f) }

        binding.btnImportGallery.setOnClickListener {
            pickGalleryLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        }

        binding.btnShutter.setOnClickListener {
            captureFromCamera()
        }

        binding.ivLastSaved.setOnClickListener {
            val uri = lastSavedUri ?: return@setOnClickListener
            try {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "image/jpeg")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "Bild in Galerie öffnen nicht verfügbar.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun updateZoomPillHighlight(zoom: Float) {
        val pills = listOf(
            binding.btnZoom1x to 1.0f,
            binding.btnZoom15x to 1.5f,
            binding.btnZoom2x to 2.0f,
            binding.btnZoom3x to 3.0f
        )
        val activeColor = ContextCompat.getColor(this, R.color.accent_gold)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)

        val nearest = pills.minByOrNull { abs(it.second - zoom) }?.first
        for ((view, target) in pills) {
            val isSelected = view === nearest && abs(target - zoom) < 0.35f
            styleZoomPill(view, isSelected, activeColor, inactiveColor)
        }
    }

    private fun styleZoomPill(view: TextView, active: Boolean, activeColor: Int, inactiveColor: Int) {
        view.setTextColor(if (active) activeColor else inactiveColor)
        view.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun launchSystemCameraFor50Mp() {
        val targetFile = rawCaptureFile ?: return
        try {
            cameraController.stop()
            val uri = FileProvider.getUriForFile(
                this,
                "${applicationContext.packageName}.fileprovider",
                targetFile
            )
            systemCameraLauncher.launch(uri)
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "System-Kamera konnte nicht gestartet werden: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
            ensureCameraStarted()
        }
    }

    private fun showFocusRing(x: Float, y: Float) {
        val ring = binding.focusRing
        ring.x = x - ring.layoutParams.width * 0.5f
        ring.y = y - ring.layoutParams.height * 0.5f
        ring.alpha = 1f
        ring.scaleX = 1.25f
        ring.scaleY = 1.25f
        ring.visibility = View.VISIBLE
        ring.animate()
            .scaleX(0.85f)
            .scaleY(0.85f)
            .alpha(0f)
            .setDuration(450L)
            .withEndAction { ring.visibility = View.GONE }
            .start()
    }

    private fun updateFolderLabel() {
        val full = PolaroidStorage.getSelectedDirectory(this)
        binding.tvFolderLabel.text = full.substringAfterLast('/')
    }

    private fun showFolderPickerDialog() {
        val dirs = PolaroidStorage.KNOWN_POLAROID_DIRS
        val current = PolaroidStorage.getSelectedDirectory(this)
        val checkedIdx = dirs.indexOf(current).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("Polaroid-Speicherordner")
            .setSingleChoiceItems(dirs.toTypedArray(), checkedIdx) { dialog, which ->
                PolaroidStorage.setSelectedDirectory(this, dirs[which])
                updateFolderLabel()
                dialog.dismiss()
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun captureFromCamera() {
        val targetFile = rawCaptureFile ?: return
        val displayRot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }

        setLoading(true, "Nehme Polaroid auf…")
        cameraController.capturePhoto(targetFile, displayRot) { result ->
            runOnUiThread {
                result.onSuccess { file ->
                    processRawImageFile(file)
                }.onFailure { err ->
                    setLoading(false)
                    Toast.makeText(
                        this,
                        "Aufnahme fehlgeschlagen: ${err.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun importGalleryUri(uri: Uri) {
        val targetFile = rawCaptureFile ?: return
        setLoading(true, "Lade Bild…")
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(targetFile).use { output ->
                            input.copyTo(output)
                        }
                    } ?: throw IllegalStateException("Datei konnte nicht gelesen werden.")
                }
                processRawImageFile(targetFile)
            } catch (e: Exception) {
                setLoading(false)
                Toast.makeText(
                    this@MainActivity,
                    "Import fehlgeschlagen: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun processRawImageFile(file: File) {
        setLoading(true, "Erkenne Ecken & Wölbung…")
        lifecycleScope.launch {
            try {
                val (previewBmp, detection) = withContext(Dispatchers.Default) {
                    val bmp = PolaroidDewarper.decodeDisplayPreview(file, maxLongSide = 1600)
                    val pixels = IntArray(bmp.width * bmp.height)
                    bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                    val det = PolaroidDetector.detect(pixels, bmp.width, bmp.height)
                    Pair(bmp, det)
                }

                previewCropBitmap?.recycle()
                previewCropBitmap = previewBmp
                extraRotationSteps = 0

                binding.cropOverlay.setImageAndQuad(previewBmp, detection.quad)
                binding.tvCropHint.text = if (detection.confident) {
                    "Erkannt! ● Gold: Ecken · ● Koralle: Wölbung · 2 Finger: Zoom"
                } else {
                    "● Gold: 4 Ecken · ● Koralle: 4 Kantenmitten · 2 Finger: Zoom"
                }

                setLoading(false)
                switchStage(Stage.CROP)
            } catch (e: Exception) {
                setLoading(false)
                Toast.makeText(
                    this@MainActivity,
                    "Bildanalyse fehlgeschlagen: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun setupCropControls() {
        binding.btnCropBack.setOnClickListener {
            switchStage(Stage.CAMERA)
        }

        binding.btnCropAuto.setOnClickListener {
            val bmp = previewCropBitmap ?: return@setOnClickListener
            setLoading(true, "Suche Polaroid-Rahmen…")
            lifecycleScope.launch {
                val det = withContext(Dispatchers.Default) {
                    val pixels = IntArray(bmp.width * bmp.height)
                    bmp.getPixels(pixels, 0, bmp.width, 0, 0, bmp.width, bmp.height)
                    PolaroidDetector.detect(pixels, bmp.width, bmp.height)
                }
                binding.cropOverlay.setQuad(det.quad)
                setLoading(false)
                if (!det.confident) {
                    Toast.makeText(
                        this@MainActivity,
                        "Kein eindeutiger Rahmen erkannt – Standardrahmen gesetzt.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        binding.btnCropFlatten.setOnClickListener {
            binding.cropOverlay.flattenEdges()
        }

        binding.btnCropRotate90.setOnClickListener {
            binding.cropOverlay.rotateQuad90()
        }

        binding.btnDewarp.setOnClickListener {
            runDewarp(binding.cropOverlay.getQuad())
        }
    }

    private fun selectedAspectPreset(): AspectPreset {
        return when (binding.chipGroupAspect.checkedChipId) {
            R.id.chipGo -> AspectPreset.GO
            R.id.chipSquare -> AspectPreset.SQUARE
            R.id.chipAuto -> AspectPreset.AUTO
            else -> AspectPreset.CLASSIC
        }
    }

    private fun runDewarp(quad: CurvedQuad) {
        val file = rawCaptureFile ?: return
        val preset = selectedAspectPreset()
        setLoading(true, "Entzerre in voller Auflösung…")

        lifecycleScope.launch {
            try {
                val resultBmp = PolaroidDewarper.dewarp(
                    imageFile = file,
                    normalizedQuad = quad,
                    aspectPreset = preset,
                    enhance = enhanceEnabled,
                    extraRotationSteps = extraRotationSteps
                )

                val oldBmp = dewarpedBitmap
                binding.ivDewarpedPreview.setImageBitmap(resultBmp)
                dewarpedBitmap = resultBmp
                oldBmp?.recycle()

                isSavedCurrentScan = false
                binding.tvSavedBanner.visibility = View.GONE
                binding.btnSave.isEnabled = true
                binding.btnSave.text = "Speichern"
                binding.tvPreviewResolution.text = "${resultBmp.width}×${resultBmp.height} px"
                updateEnhanceButtonLabel()

                setLoading(false)
                switchStage(Stage.PREVIEW)
            } catch (e: Exception) {
                setLoading(false)
                Toast.makeText(
                    this@MainActivity,
                    "Entzerrung fehlgeschlagen: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun setupPreviewControls() {
        binding.btnPreviewAdjust.setOnClickListener {
            switchStage(Stage.CROP)
        }

        binding.btnPreviewRotate.setOnClickListener {
            extraRotationSteps = (extraRotationSteps + 1) % 4
            runDewarp(binding.cropOverlay.getQuad())
        }

        binding.btnToggleEnhance.setOnClickListener {
            enhanceEnabled = !enhanceEnabled
            updateEnhanceButtonLabel()
            runDewarp(binding.cropOverlay.getQuad())
        }

        binding.btnNextPolaroid.setOnClickListener {
            switchStage(Stage.CAMERA)
        }

        binding.btnSave.setOnClickListener {
            if (isSavedCurrentScan) {
                switchStage(Stage.CAMERA)
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return@setOnClickListener
            }
            saveCurrentDewarpedScan()
        }
    }

    private fun updateEnhanceButtonLabel() {
        binding.btnToggleEnhance.text = if (enhanceEnabled) "Klarheit+: Ein" else "Klarheit+: Aus"
    }

    private fun saveCurrentDewarpedScan() {
        val bmp = dewarpedBitmap ?: return
        val dir = PolaroidStorage.getSelectedDirectory(this)
        setLoading(true, "Speichere nach $dir…")

        lifecycleScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    PolaroidStorage.savePolaroidJpeg(this@MainActivity, bmp, dir)
                }
                lastSavedUri = saved.uri
                isSavedCurrentScan = true

                binding.ivLastSaved.setImageBitmap(bmp)
                binding.ivLastSaved.visibility = View.VISIBLE
                binding.tvLastSavedLabel.visibility = View.VISIBLE
                binding.tvSavedBanner.text = "Gespeichert: ${saved.displayPath}"
                binding.tvSavedBanner.visibility = View.VISIBLE
                binding.btnSave.text = "Gespeichert ✓ (Nächstes scannen)"

                setLoading(false)
            } catch (e: Exception) {
                setLoading(false)
                Toast.makeText(
                    this@MainActivity,
                    "Speichern fehlgeschlagen: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun setLoading(visible: Boolean, message: String = "Wird verarbeitet…") {
        binding.loadingOverlay.visibility = if (visible) View.VISIBLE else View.GONE
        binding.tvLoadingMessage.text = message
    }
}
