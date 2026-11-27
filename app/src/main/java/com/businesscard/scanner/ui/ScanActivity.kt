package com.businesscard.scanner.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.businesscard.scanner.BuildConfig
import com.businesscard.scanner.R
import com.businesscard.scanner.databinding.ActivityScanBinding
import com.businesscard.scanner.ocr.BatchResultWrapper
import com.businesscard.scanner.ocr.GeminiContactParser
import com.businesscard.scanner.ocr.OcrHelper
import com.businesscard.scanner.ocr.ParsedResult
import com.businesscard.scanner.ocr.TextParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.Collections

class ScanActivity : AppCompatActivity() {

    private lateinit var binding: ActivityScanBinding
    private var imageCapture: ImageCapture? = null
    private var currentCamera: Camera? = null

    private var isScanningBack = false
    private var eventTag = ""
    private var isBatchMode = false
    private var isUpdatingZoomFromPinch = false

    private val ocrHelper = OcrHelper()
    private val geminiParser = GeminiContactParser()

    private data class ScanJob(val path: String, val back: Boolean, val tag: String, val cardId: Int)
    private var nextCardId = 0
    private var currentCardId = -1
    private val resultIds = mutableListOf<Int>()
    private val annotatedFrontByCardId = mutableMapOf<Int, String>()
    private val annotatedBackByCardId = mutableMapOf<Int, String>()
    private var ocrQueue = Channel<ScanJob>(Channel.UNLIMITED)
    private var capturePending = false

    private fun newScanJob(path: String, back: Boolean, tag: String): ScanJob {
        if (!back || currentCardId < 0) currentCardId = nextCardId++
        return ScanJob(path, back, tag, currentCardId)
    }

    private var queueProcessorJob: Job? = null

    // スレッドセーフなバッチ結果管理
    private var capturedCount = 0
    private val batchResults: MutableList<ParsedResult> = Collections.synchronizedList(mutableListOf())

    private val requestPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera()
        else {
            Toast.makeText(this, getString(R.string.camera_permission_denied), Toast.LENGTH_LONG).show()
            finish()
        }
    }

    private val pickImage = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { runOcrFromUri(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScanBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 没入カメラ画面に合わせてシステムバーをダークトーンへ統一
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        if (intent.getBooleanExtra(EXTRA_BATCH_MODE, false)) {
            isBatchMode = true
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            requestPermission.launch(Manifest.permission.CAMERA)
        }

        binding.btnCapture.setOnClickListener { captureImage() }
        binding.btnGallery.setOnClickListener { pickImage.launch("image/*") }
        binding.btnFlip.setOnClickListener { flipToBack() }
        binding.btnReviewBatch.setOnClickListener { finishScanAndReview() }

        binding.zoomToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                updateZoomButtonStyles(checkedId)
                if (!isUpdatingZoomFromPinch) {
                    val ratio = when (checkedId) {
                        R.id.btnZoom2x -> 2.0f
                        else -> 1.0f
                    }
                    currentCamera?.cameraControl?.setZoomRatio(ratio)
                }
            }
        }
        updateZoomButtonStyles(binding.zoomToggleGroup.checkedButtonId)

        updateUI()
        updateBatchStatusUI()

        lifecycleScope.launch {
            geminiParser.downloadIfNeeded()
            geminiParser.warmup()
        }

        startQueueProcessor()
    }

    private fun updateZoomButtonStyles(checkedId: Int) {
        val activeBg = ColorStateList.valueOf(Color.WHITE)
        val inactiveBg = ColorStateList.valueOf(0x33FFFFFF)
        val activeText = 0xFF0F172A.toInt()
        val inactiveText = Color.WHITE

        val is2x = checkedId == R.id.btnZoom2x
        binding.btnZoom1x.backgroundTintList = if (!is2x) activeBg else inactiveBg
        binding.btnZoom1x.setTextColor(if (!is2x) activeText else inactiveText)
        binding.btnZoom2x.backgroundTintList = if (is2x) activeBg else inactiveBg
        binding.btnZoom2x.setTextColor(if (is2x) activeText else inactiveText)
    }

    private fun startQueueProcessor() {
        val queue = ocrQueue
        queueProcessorJob = lifecycleScope.launch {
            for (job in queue) {
                processCapturedImageInBackground(job)
            }
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_scan, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_event_tag -> { showEventTagDialog(); true }
            R.id.action_batch_mode -> { toggleBatchMode(); true }
            R.id.action_photoscan -> { openPhotoScan(); true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun toggleBatchMode() {
        isBatchMode = !isBatchMode
        updateBatchStatusUI()
        val msg = if (isBatchMode) getString(R.string.batch_mode_active) else getString(R.string.scan_front_instruction)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun showEventTagDialog() {
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val input = EditText(this).apply {
            hint = getString(R.string.event_name_hint)
            setText(eventTag)
            selectAll()
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.event_mode_title))
            .setView(input)
            .setPositiveButton(R.string.set) { _, _ ->
                eventTag = input.text.toString().trim()
                updateEventUI()
            }
            .setNeutralButton(R.string.clear) { _, _ ->
                eventTag = ""
                updateEventUI()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateEventUI() {
        supportActionBar?.subtitle = if (eventTag.isNotBlank())
            getString(R.string.event_active_subtitle, eventTag)
        else null
    }

    private fun openPhotoScan() {
        val packages = listOf(
            "com.google.android.apps.photos.scanner",
            "com.google.android.apps.photoscan"
        )
        for (pkg in packages) {
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                startActivity(launch)
                return
            }
        }
        try {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("market://details?id=com.google.android.apps.photos.scanner")
                )
            )
        } catch (_: Exception) {
            startActivity(
                Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.apps.photos.scanner")
                )
            )
        }
    }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()

            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()

            val preview = Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                .build().also {
                    it.setSurfaceProvider(binding.viewFinder.surfaceProvider)
                }

            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                .setResolutionSelector(resolutionSelector)
                .build()

            try {
                cameraProvider.unbindAll()
                currentCamera = cameraProvider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture
                )
                val initialRatio = if (binding.zoomToggleGroup.checkedButtonId == R.id.btnZoom2x) 2.0f else 1.0f
                currentCamera?.cameraControl?.setZoomRatio(initialRatio)
                setupPinchToZoom(currentCamera!!)
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.e(TAG, "Camera bind failed", e)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPinchToZoom(camera: Camera) {
        val scaleDetector = android.view.ScaleGestureDetector(
            this,
            object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: android.view.ScaleGestureDetector): Boolean {
                    val currentZoomState = camera.cameraInfo.zoomState.value ?: return false
                    val currentRatio = currentZoomState.zoomRatio
                    val newRatio = (currentRatio * detector.scaleFactor).coerceIn(
                        currentZoomState.minZoomRatio,
                        currentZoomState.maxZoomRatio.coerceAtMost(5.0f)
                    )
                    camera.cameraControl.setZoomRatio(newRatio)
                    isUpdatingZoomFromPinch = true
                    try {
                        if (newRatio >= 1.8f) {
                            if (binding.zoomToggleGroup.checkedButtonId != R.id.btnZoom2x) {
                                binding.zoomToggleGroup.check(R.id.btnZoom2x)
                            }
                        } else {
                            if (binding.zoomToggleGroup.checkedButtonId != R.id.btnZoom1x) {
                                binding.zoomToggleGroup.check(R.id.btnZoom1x)
                            }
                        }
                    } finally {
                        isUpdatingZoomFromPinch = false
                    }
                    return true
                }
            }
        )

        binding.viewFinder.setOnTouchListener { view, event ->
            scaleDetector.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP && !scaleDetector.isInProgress) {
                val factory = binding.viewFinder.meteringPointFactory
                val point = factory.createPoint(event.x, event.y)
                val action = FocusMeteringAction.Builder(
                    point,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                ).setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS).build()
                camera.cameraControl.startFocusAndMetering(action)
                view.performClick()
            }
            true
        }
    }

    private fun captureImage() {
        val imageCapture = imageCapture ?: return
        if (capturePending) return
        capturePending = true
        setBusy(true)
        val back = isScanningBack
        val tag = eventTag
        triggerHapticFeedback()

        val fileName = "card_${if (isScanningBack) "back" else "front"}_${System.currentTimeMillis()}.jpg"
        val file = File(filesDir, fileName)
        val outputOptions = ImageCapture.OutputFileOptions.Builder(file).build()

        imageCapture.takePicture(
            outputOptions,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    capturePending = false
                    setBusy(false)
                    triggerHapticFeedback()
                    capturedCount++

                    val job = newScanJob(file.absolutePath, back, tag)
                    ocrQueue.trySend(job)

                    if (back && isBatchMode) {
                        isScanningBack = false
                        updateUI()
                    }
                    updateBatchStatusUI()

                    if (isBatchMode) {
                        Toast.makeText(this@ScanActivity, getString(R.string.next_card_ready), Toast.LENGTH_SHORT).show()
                    }
                }

                override fun onError(exc: ImageCaptureException) {
                    capturePending = false
                    setBusy(false)
                    Toast.makeText(this@ScanActivity, getString(R.string.capture_failed, exc.message), Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    private fun triggerHapticFeedback() {
        try {
            binding.btnCapture.isHapticFeedbackEnabled = true
            binding.btnCapture.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)

            val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val vibratorManager = getSystemService(VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager
                vibratorManager?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as? android.os.Vibrator
            }

            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_CLICK))
            }
        } catch (_: Exception) {
            // バイブレーション非対応端末では無視
        }
    }

    private fun runOcrFromUri(uri: Uri) {
        val back = isScanningBack
        val tag = eventTag
        setBusy(true)
        lifecycleScope.launch {
            try {
                val fileName = "card_${if (isScanningBack) "back" else "front"}_${System.currentTimeMillis()}.jpg"
                val destFile = File(filesDir, fileName)
                withContext(Dispatchers.IO) {
                    val stream = contentResolver.openInputStream(uri)
                        ?: throw IOException("Could not open image stream")
                    stream.use { input ->
                        destFile.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                capturedCount++
                val job = newScanJob(destFile.absolutePath, back, tag)
                ocrQueue.trySend(job)
                if (back && isBatchMode) {
                    isScanningBack = false
                    updateUI()
                }
                updateBatchStatusUI()
            } catch (e: Exception) {
                Toast.makeText(
                    this@ScanActivity,
                    getString(R.string.image_load_error, e.message ?: ""),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                setBusy(false)
            }
        }
    }

    private suspend fun processCapturedImageInBackground(job: ScanJob) {
        val imagePath = job.path
        val existingIndex = resultIds.indexOf(job.cardId)
        val existing = batchResults.getOrNull(existingIndex)
        val fallback = (existing ?: ParsedResult(
            personName = "", companyName = "", jobTitle = "", phone = "", mobile = "",
            email = "", website = "", address = "", rawTextFront = "", rawTextBack = "",
            frontImagePath = "", backImagePath = "", tags = job.tag
        )).let {
            if (job.back) it.copy(backImagePath = imagePath)
            else it.copy(frontImagePath = imagePath)
        }
        if (existingIndex >= 0) batchResults[existingIndex] = fallback else {
            resultIds.add(job.cardId)
            batchResults.add(fallback)
        }
        try {
            ocrHelper.cropCardImage(imagePath)
            val ocrResult = ocrHelper.recognizeFileWithLayout(this@ScanActivity, imagePath)
            val text = ocrResult.plainText
            val annotatedText = ocrResult.layoutAnnotatedText

            if (text.isNotBlank()) {
                if (!job.back) {
                    annotatedFrontByCardId[job.cardId] = annotatedText
                } else {
                    annotatedBackByCardId[job.cardId] = annotatedText
                }
            }

            val index = resultIds.indexOf(job.cardId)
            val previous = batchResults.getOrNull(index)
            val currentFrontText = if (!job.back) text else previous?.rawTextFront.orEmpty()
            val currentBackText = if (job.back) text else previous?.rawTextBack.orEmpty()
            val annotatedFront = annotatedFrontByCardId[job.cardId].orEmpty()
            val annotatedBack = annotatedBackByCardId[job.cardId].orEmpty()
            val currentFrontPath = previous?.frontImagePath.orEmpty()
            val currentBackPath = previous?.backImagePath.orEmpty()

            // 1. クラウド Gemini API が有効なら画像直接マルチモーダル解析を最優先実行
            //    （ローカル OCR が空だったデザイン名刺・手書き名刺も救済可能）
            val cloudParsed = com.businesscard.scanner.ocr.GeminiCloudClient.parseCardImages(
                context = this@ScanActivity,
                ocrHelper = ocrHelper,
                frontImagePath = currentFrontPath,
                backImagePath = currentBackPath,
                frontOcrHint = currentFrontText,
                backOcrHint = currentBackText
            )

            val parsed = when {
                cloudParsed != null -> {
                    val localRule = if (currentFrontText.isNotBlank() || currentBackText.isNotBlank()) {
                        TextParser.parse(currentFrontText, currentBackText)
                    } else {
                        TextParser.ParsedContact()
                    }
                    TextParser.mergeWithCloudResult(cloudParsed, localRule)
                }
                currentFrontText.isNotBlank() || currentBackText.isNotBlank() -> {
                    TextParser.parseSmart(
                        frontText = currentFrontText,
                        backText = currentBackText,
                        geminiParser = geminiParser,
                        annotatedFrontText = annotatedFront,
                        annotatedBackText = annotatedBack
                    )
                }
                else -> null
            }

            if (parsed != null) {
                val baseTags = previous?.tags ?: job.tag
                val initialTags = if (cloudParsed != null) {
                    com.businesscard.scanner.util.TagUtils.markCloudParsed(baseTags)
                } else {
                    baseTags
                }

                val result = ParsedResult(
                    personName = parsed.personName,
                    phoneticName = parsed.phoneticName,
                    companyName = parsed.companyName,
                    jobTitle = parsed.jobTitle,
                    phone = parsed.phone,
                    mobile = parsed.mobile,
                    email = parsed.email,
                    website = parsed.website,
                    address = parsed.address,
                    rawTextFront = currentFrontText,
                    rawTextBack = currentBackText,
                    frontImagePath = currentFrontPath,
                    backImagePath = currentBackPath,
                    tags = initialTags,
                    handwrittenNote = parsed.handwrittenNote,
                    handwrittenDate = parsed.handwrittenDate
                )
                if (index >= 0) batchResults[index] = result else {
                    resultIds.add(job.cardId)
                    batchResults.add(result)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            if (BuildConfig.DEBUG) Log.e(TAG, "Background parsing error: ${e.message}", e)
        } finally {
            withContext(Dispatchers.Main) {
                updateBatchStatusUI()
            }
        }
    }

    private fun updateBatchStatusUI() {
        if (capturedCount > 0) {
            binding.textBatchStatus.visibility = View.VISIBLE
            binding.textBatchStatus.text = getString(R.string.batch_status_format, capturedCount, batchResults.size)
            binding.btnFlip.visibility = if (!isScanningBack) View.VISIBLE else View.GONE

            val cardCount = nextCardId.coerceAtLeast(1)
            binding.btnReviewBatch.visibility = View.VISIBLE
            binding.btnReviewBatch.text = getString(R.string.scan_done_count, cardCount)
        } else if (isBatchMode) {
            binding.textBatchStatus.visibility = View.VISIBLE
            binding.textBatchStatus.text = getString(R.string.batch_mode_active)
            binding.btnFlip.visibility = View.GONE
            binding.btnReviewBatch.visibility = View.VISIBLE
            binding.btnReviewBatch.text = getString(R.string.finish_batch_scan)
        } else {
            binding.textBatchStatus.visibility = View.GONE
            binding.btnFlip.visibility = View.GONE
            binding.btnReviewBatch.visibility = View.INVISIBLE
        }
    }

    private fun finishScanAndReview() {
        setBusy(true)
        lifecycleScope.launch {
            try {
                ocrQueue.close()
                val job = queueProcessorJob
                if (job != null && job.isActive) {
                    binding.textBatchStatus.visibility = View.VISIBLE
                    binding.textBatchStatus.text = getString(
                        R.string.parsing_remaining,
                        (capturedCount - batchResults.size).coerceAtLeast(1)
                    )
                    job.join()
                }
            } catch (e: Exception) {
                if (BuildConfig.DEBUG) Log.e(TAG, "Error waiting for OCR queue: ${e.message}", e)
            } finally {
                setBusy(false)
            }

            if (batchResults.isEmpty()) {
                ocrQueue = Channel(Channel.UNLIMITED)
                startQueueProcessor()
                Toast.makeText(this@ScanActivity, getString(R.string.no_cards_to_review), Toast.LENGTH_SHORT).show()
                return@launch
            }

            val intent = Intent(this@ScanActivity, ReviewContactsActivity::class.java).apply {
                putExtra(
                    ReviewContactsActivity.EXTRA_BATCH_RESULTS,
                    BatchResultWrapper(ArrayList(batchResults))
                )
            }
            startActivity(intent)
            finish()
        }
    }

    private fun flipToBack() {
        isScanningBack = true
        updateUI()
        updateBatchStatusUI()
        Toast.makeText(this, getString(R.string.flip_card), Toast.LENGTH_SHORT).show()
    }

    private fun setBusy(busy: Boolean) {
        binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnCapture.isEnabled = !busy
        binding.btnCapture.alpha = if (busy) 0.6f else 1.0f
        binding.btnGallery.isEnabled = !busy
        binding.btnGallery.alpha = if (busy) 0.5f else 1.0f
        binding.btnFlip.isEnabled = !busy
        binding.btnReviewBatch.isEnabled = !busy
    }

    private fun updateUI() {
        binding.textScanInstruction.text = if (isScanningBack)
            getString(R.string.scan_back_instruction)
        else
            getString(R.string.scan_front_instruction)
        supportActionBar?.title = if (isScanningBack)
            getString(R.string.scan_back_title)
        else
            getString(R.string.scan_front_title)
    }

    override fun onDestroy() {
        super.onDestroy()
        queueProcessorJob?.cancel()
        ocrQueue.close()
        ocrHelper.close()
        geminiParser.close()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    companion object {
        private const val TAG = "ScanActivity"
        const val EXTRA_BATCH_MODE = "extra_batch_mode"
    }
}
