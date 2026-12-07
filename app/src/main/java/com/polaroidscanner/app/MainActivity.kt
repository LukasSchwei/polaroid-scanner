package com.polaroidscanner.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.ViewConfiguration
import android.widget.RadioButton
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
import com.polaroidscanner.app.update.AppUpdater
import com.polaroidscanner.app.update.ReleaseInfo
import com.polaroidscanner.app.update.UpdateCheckResult
import com.polaroidscanner.app.vision.AspectPreset
import com.polaroidscanner.app.vision.PolaroidDetector
import com.polaroidscanner.app.vision.PolaroidDewarper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private enum class Stage {
        CAMERA, CROP, PREVIEW, SETTINGS
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var cameraController: Camera2Controller
    private lateinit var cameraScaleDetector: ScaleGestureDetector

    private var currentStage: Stage = Stage.CAMERA
    private var rawCaptureFile: File? = null
    private var burstCaptureFiles: List<File> = emptyList()
    private var previewCropBitmap: Bitmap? = null
    private var dewarpedBitmap: Bitmap? = null
    private var lastResInfo: CameraResolutionInfo? = null

    private var enhanceEnabled: Boolean = false
    private var extraRotationSteps: Int = 0
    private var lastSavedUri: Uri? = null
    private var isSavedCurrentScan: Boolean = false
    private var isPinchingCamera: Boolean = false
    private var availableRelease: ReleaseInfo? = null
    private var pendingUpdateApkFile: File? = null
    private var isCheckingUpdate: Boolean = false
    private var isDownloadingUpdate: Boolean = false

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
            burstCaptureFiles = emptyList()
            processRawImageFile(file)
        }
    }

    private val unknownSourcesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val apk = pendingUpdateApkFile
        if (apk != null && apk.exists()) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls()) {
                pendingUpdateApkFile = null
                launchApkInstaller(apk)
            } else {
                Toast.makeText(
                    this,
                    "Installationsberechtigung für Updates nicht erteilt.",
                    Toast.LENGTH_LONG
                ).show()
            }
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
        AppUpdater.cleanupOldApks(this)

        cameraController = Camera2Controller(
            context = this,
            textureView = binding.cameraTextureView,
            onResolutionChanged = { info ->
                lastResInfo = info
                runOnUiThread {
                    binding.tvResolutionBadge.text = info.formatCompactBadge()
                    binding.tvSettingsCameraInfo.text = "Aktive Kamera: ${info.formatDetail()}"
                    // Hide redundant 50MP system-camera button when native >= 40MP or 50MP SR burst is active
                    binding.btnSystemCam50Mp.visibility =
                        if (info.megapixels >= 40.0 || info.isSuperRes50Mp) View.GONE else View.VISIBLE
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

        setupCameraControls()
        setupCropControls()
        setupPreviewControls()
        setupSettingsControls()
        setupBackNavigation()
        switchStage(Stage.CAMERA)

        if (AppUpdater.isAutoCheckEnabled(this)) {
            checkForUpdates(userInitiated = false)
        }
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
        val topBars = listOf(
            binding.cameraTopBar,
            binding.cropTopBar,
            binding.previewTopBar,
            binding.settingsTopBar
        )
        val bottomBars = listOf(binding.cameraBottomBar, binding.cropBottomBar, binding.previewBottomBar)

        val topBasePaddings = topBars.map {
            intArrayOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom)
        }
        val bottomBasePaddings = bottomBars.map {
            intArrayOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom)
        }
        val settingsScrollBaseBottom = binding.settingsScrollView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val bottomCornerRadiusPx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val raw = windowInsets.toWindowInsets()
                val bl = raw?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0
                val br = raw?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0
                maxOf(bl, br)
            } else {
                0
            }
            val cornerBottomSafe = (bottomCornerRadiusPx * 0.85f).roundToInt()
            val cornerHorizSafe = (bottomCornerRadiusPx * 0.30f).roundToInt()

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
                    base[0] + maxOf(bars.left, cornerHorizSafe),
                    base[1],
                    base[2] + maxOf(bars.right, cornerHorizSafe),
                    base[3] + maxOf(bars.bottom, cornerBottomSafe)
                )
            }
            binding.settingsScrollView.setPadding(
                binding.settingsScrollView.paddingLeft,
                binding.settingsScrollView.paddingTop,
                binding.settingsScrollView.paddingRight,
                settingsScrollBaseBottom + maxOf(bars.bottom, cornerBottomSafe)
            )
            windowInsets
        }

        val syncGuideBounds = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val topBottom = binding.cameraTopBar.bottom.toFloat()
            val bottomDeckHeight = (binding.stageCamera.height - binding.cameraBottomBar.top).toFloat()
            if (topBottom > 0f && bottomDeckHeight > 0f) {
                binding.framingGuide.setSafeVerticalBounds(topBottom, bottomDeckHeight)
            }
        }
        binding.cameraTopBar.addOnLayoutChangeListener(syncGuideBounds)
        binding.cameraBottomBar.addOnLayoutChangeListener(syncGuideBounds)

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
        binding.stageSettings.visibility = if (stage == Stage.SETTINGS) View.VISIBLE else View.GONE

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
                    Stage.SETTINGS -> switchStage(Stage.CAMERA)
                    Stage.CAMERA -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun isInsideVisibleCameraArea(x: Float, y: Float): Boolean {
        val previewRect = cameraController.getPreviewContentRect()
        if (previewRect.width() <= 0f || previewRect.height() <= 0f) return false
        if (!previewRect.contains(x, y)) return false
        val topLimit = binding.cameraTopBar.bottom.toFloat()
        val bottomLimit = binding.cameraBottomBar.top.toFloat()
        if (bottomLimit > topLimit && (y <= topLimit || y >= bottomLimit)) {
            return false
        }
        return true
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCameraControls() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var focusDownInPreview = false
        var focusDownX = 0f
        var focusDownY = 0f

        binding.cameraTextureView.setOnTouchListener { _, event ->
            cameraScaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    focusDownInPreview = isInsideVisibleCameraArea(event.x, event.y)
                    focusDownX = event.x
                    focusDownY = event.y
                }
                MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_CANCEL -> {
                    focusDownInPreview = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (focusDownInPreview && hypot(event.x - focusDownX, event.y - focusDownY) > touchSlop) {
                        focusDownInPreview = false
                    }
                }
                MotionEvent.ACTION_UP -> {
                    if (focusDownInPreview &&
                        !isPinchingCamera &&
                        event.pointerCount == 1 &&
                        isInsideVisibleCameraArea(event.x, event.y)
                    ) {
                        cameraController.focusAt(event.x, event.y)
                        showFocusRing(event.x, event.y)
                    }
                    focusDownInPreview = false
                }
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

        binding.btnSettings.setOnClickListener {
            switchStage(Stage.SETTINGS)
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

    private fun setupSettingsControls() {
        val versionLabel = "v${BuildConfig.VERSION_NAME}"
        binding.tvSettingsVersionBadge.text = versionLabel
        binding.tvUpdateCurrentVersion.text = "Installiert: $versionLabel"

        binding.btnSettingsBack.setOnClickListener {
            switchStage(Stage.CAMERA)
        }

        val currentDir = PolaroidStorage.getSelectedDirectory(this)
        binding.tvSettingsFolderSummary.text = currentDir

        val radioGroup = binding.rgFolderOptions
        radioGroup.removeAllViews()
        val buttonTint = ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            ),
            intArrayOf(
                ContextCompat.getColor(this, R.color.accent_gold),
                ContextCompat.getColor(this, R.color.text_secondary)
            )
        )
        val textColor = ContextCompat.getColor(this, R.color.text_primary)
        var checkedId = View.NO_ID
        PolaroidStorage.KNOWN_POLAROID_DIRS.forEach { dir ->
            val rb = RadioButton(this).apply {
                id = View.generateViewId()
                text = dir
                setTextColor(textColor)
                textSize = 13.5f
                this.buttonTintList = buttonTint
                setPadding(10, 14, 10, 14)
                tag = dir
            }
            if (dir == currentDir) {
                checkedId = rb.id
            }
            radioGroup.addView(rb)
        }
        if (checkedId != View.NO_ID) {
            radioGroup.check(checkedId)
        }
        radioGroup.setOnCheckedChangeListener { group, id ->
            val selected = group.findViewById<RadioButton>(id)?.tag as? String ?: return@setOnCheckedChangeListener
            PolaroidStorage.setSelectedDirectory(this, selected)
            binding.tvSettingsFolderSummary.text = selected
        }

        binding.switchAutoUpdate.isChecked = AppUpdater.isAutoCheckEnabled(this)
        binding.switchAutoUpdate.setOnCheckedChangeListener { _, isChecked ->
            AppUpdater.setAutoCheckEnabled(this, isChecked)
        }

        binding.btnCheckUpdate.setOnClickListener {
            checkForUpdates(userInitiated = true)
        }

        binding.btnInstallUpdate.setOnClickListener {
            val release = availableRelease ?: return@setOnClickListener
            downloadAndInstallUpdate(release)
        }
    }

    private fun checkForUpdates(userInitiated: Boolean) {
        if (isCheckingUpdate || isDownloadingUpdate) return
        isCheckingUpdate = true
        binding.btnCheckUpdate.isEnabled = false
        binding.tvUpdateStatus.text = "Suche nach Updates auf GitHub…"

        lifecycleScope.launch {
            val result = AppUpdater.checkForUpdate()
            isCheckingUpdate = false
            binding.btnCheckUpdate.isEnabled = true

            when (result) {
                is UpdateCheckResult.UpdateAvailable -> {
                    val release = result.release
                    availableRelease = release
                    binding.viewUpdateDot.visibility = View.VISIBLE
                    binding.tvUpdateStatus.text = "Neue Version verfügbar: ${release.tagName}"
                    if (release.notes.isNotBlank()) {
                        binding.tvUpdateNotes.text = release.notes
                        binding.tvUpdateNotes.visibility = View.VISIBLE
                    } else {
                        binding.tvUpdateNotes.visibility = View.GONE
                    }
                    binding.btnInstallUpdate.visibility = View.VISIBLE
                    binding.btnInstallUpdate.text = "Version ${release.tagName} herunterladen & installieren"

                    if (!userInitiated) {
                        promptUpdateDialog(release)
                    }
                }
                is UpdateCheckResult.UpToDate -> {
                    availableRelease = null
                    binding.viewUpdateDot.visibility = View.GONE
                    binding.btnInstallUpdate.visibility = View.GONE
                    binding.tvUpdateNotes.visibility = View.GONE
                    binding.tvUpdateStatus.text = "Aktuell installiert (v${result.currentVersion}). Kein Update verfügbar."
                    if (userInitiated) {
                        Toast.makeText(
                            this@MainActivity,
                            "Du hast bereits die neueste Version (v${result.currentVersion}).",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                is UpdateCheckResult.Error -> {
                    binding.tvUpdateStatus.text = "Update-Prüfung fehlgeschlagen: ${result.message}"
                    if (userInitiated) {
                        Toast.makeText(
                            this@MainActivity,
                            "Update-Prüfung fehlgeschlagen: ${result.message}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun promptUpdateDialog(release: ReleaseInfo) {
        if (isFinishing || isDestroyed) return
        val msg = buildString {
            append("Neue Version ${release.tagName} ist auf GitHub verfügbar.")
            if (release.notes.isNotBlank()) {
                append("\n\n")
                append(release.notes)
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Update verfügbar")
            .setMessage(msg)
            .setPositiveButton("Jetzt aktualisieren") { _, _ ->
                downloadAndInstallUpdate(release)
            }
            .setNegativeButton("Später", null)
            .show()
    }

    private fun downloadAndInstallUpdate(release: ReleaseInfo) {
        if (isDownloadingUpdate) return
        isDownloadingUpdate = true
        binding.btnCheckUpdate.isEnabled = false
        binding.btnInstallUpdate.isEnabled = false
        binding.progressUpdateDownload.visibility = View.VISIBLE
        binding.progressUpdateDownload.progress = 0
        binding.tvUpdateStatus.text = "Lade ${release.tagName} herunter…"

        lifecycleScope.launch {
            val res = AppUpdater.downloadApk(this@MainActivity, release) { pct ->
                runOnUiThread {
                    binding.progressUpdateDownload.progress = pct
                    binding.tvUpdateStatus.text = "Lade ${release.tagName} herunter… $pct%"
                }
            }
            isDownloadingUpdate = false
            binding.btnCheckUpdate.isEnabled = true
            binding.btnInstallUpdate.isEnabled = true

            res.onSuccess { apkFile ->
                binding.progressUpdateDownload.visibility = View.GONE
                binding.tvUpdateStatus.text = "Download abgeschlossen (${release.tagName}). Starte Installation…"
                installDownloadedApk(apkFile)
            }.onFailure { err ->
                binding.progressUpdateDownload.visibility = View.GONE
                binding.tvUpdateStatus.text = "Download fehlgeschlagen: ${err.message}"
                Toast.makeText(
                    this@MainActivity,
                    "Download fehlgeschlagen: ${err.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun installDownloadedApk(apkFile: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            pendingUpdateApkFile = apkFile
            AlertDialog.Builder(this)
                .setTitle("Installation erlauben")
                .setMessage("Bitte erlaube Polaroid Scanner in den Systemeinstellungen das Installieren von App-Updates.")
                .setPositiveButton("Einstellungen öffnen") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                    unknownSourcesLauncher.launch(intent)
                }
                .setNegativeButton("Abbrechen", null)
                .show()
            return
        }
        launchApkInstaller(apkFile)
    }

    private fun launchApkInstaller(apkFile: File) {
        try {
            startActivity(AppUpdater.createInstallIntent(this, apkFile))
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Installer konnte nicht gestartet werden: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun captureFromCamera() {
        val targetFile = rawCaptureFile ?: return
        val displayRot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }

        if (cameraController.isSuperResBurstMode()) {
            val burstFiles = listOf(
                targetFile,
                File(cacheDir, "capture_burst_1.jpg"),
                File(cacheDir, "capture_burst_2.jpg"),
                File(cacheDir, "capture_burst_3.jpg")
            )
            setLoading(true, "50MP Super-Res Aufnahme (1/${burstFiles.size})…")
            cameraController.capturePhotoBurst(
                outputFiles = burstFiles,
                displayRotation = displayRot,
                onProgress = { idx, total ->
                    runOnUiThread {
                        setLoading(true, "50MP Super-Res Aufnahme ($idx/$total)…")
                    }
                },
                callback = { result ->
                    runOnUiThread {
                        result.onSuccess { files ->
                            burstCaptureFiles = files
                            processRawImageFile(files.first())
                        }.onFailure { err ->
                            burstCaptureFiles = emptyList()
                            setLoading(false)
                            Toast.makeText(
                                this,
                                "Aufnahme fehlgeschlagen: ${err.message}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            )
            return
        }

        burstCaptureFiles = emptyList()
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
        burstCaptureFiles = emptyList()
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
        val useMultiFrame = burstCaptureFiles.size >= 2
        setLoading(
            true,
            if (useMultiFrame) "50MP Super-Res Fusion & Entzerrung…"
            else "Entzerre in voller Auflösung…"
        )

        lifecycleScope.launch {
            try {
                val resultBmp = if (useMultiFrame) {
                    PolaroidDewarper.dewarpMultiFrame(
                        imageFiles = burstCaptureFiles,
                        normalizedQuad = quad,
                        aspectPreset = preset,
                        enhance = enhanceEnabled,
                        extraRotationSteps = extraRotationSteps
                    )
                } else {
                    PolaroidDewarper.dewarp(
                        imageFile = file,
                        normalizedQuad = quad,
                        aspectPreset = preset,
                        enhance = enhanceEnabled,
                        extraRotationSteps = extraRotationSteps
                    )
                }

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
