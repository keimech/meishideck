package com.businesscard.scanner.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.businesscard.scanner.BuildConfig
import com.businesscard.scanner.R
import com.businesscard.scanner.databinding.ActivitySettingsBinding
import com.businesscard.scanner.ocr.GeminiCloudClient
import com.businesscard.scanner.ocr.GeminiContactParser
import com.businesscard.scanner.service.BatchReparseService
import com.businesscard.scanner.util.BackupManager
import com.businesscard.scanner.util.GeminiApiSettings
import com.google.android.material.color.MaterialColors
import com.google.mlkit.genai.common.FeatureStatus
import kotlinx.coroutines.launch

/**
 * アプリ設定画面。
 * テーマ切替、オンデバイス AI（Gemini Nano）状態確認・準備、既存名刺の一括再解析、
 * バックアップ／復元・各種インポート／エクスポート、アプリ情報を集約する。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private val viewModel: BusinessCardViewModel by viewModels()
    private val statusGeminiParser = GeminiContactParser()
    private var activeProgressDialog: AlertDialog? = null
    private var pendingReparseMode: BusinessCardViewModel.ReparseMode? = null
    private var lastHandledReparseEventId: Long = 0L

    private val requestNotificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            // 通知権限が許可・拒否いずれでも Foreground Service 自体は起動できるためそのまま開始する
            val mode = pendingReparseMode ?: return@registerForActivityResult
            pendingReparseMode = null
            launchBackgroundReparse(mode)
        }

    private val pickBackupFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { restoreFromBackup(it) }
    }

    // legacy ("text/x-vcard") と RFC 6350 ("text/vcard") の双方を選べるよう "*/*" を使用
    private val pickVcfFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { importVCard(it) }
    }

    private val pickCsvFile = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { importCsv(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        setupAppearanceSection()
        setupAiSection()
        setupDataManagementSection()
        setupAboutSection()
        observeBatchReparseState()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        safeDismissProgressDialog()
        statusGeminiParser.close()
        super.onDestroy()
    }

    // -------------------------------------------------------------------------
    // 1. Appearance
    // -------------------------------------------------------------------------

    private fun setupAppearanceSection() {
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        val currentMode = prefs.getInt("night_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        val checkedId = when (currentMode) {
            AppCompatDelegate.MODE_NIGHT_NO -> R.id.btnThemeLight
            AppCompatDelegate.MODE_NIGHT_YES -> R.id.btnThemeDark
            else -> R.id.btnThemeSystem
        }
        binding.toggleTheme.check(checkedId)

        binding.toggleTheme.addOnButtonCheckedListener { _, buttonId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val targetMode = when (buttonId) {
                R.id.btnThemeLight -> AppCompatDelegate.MODE_NIGHT_NO
                R.id.btnThemeDark -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            val savedMode = prefs.getInt("night_mode", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
            if (targetMode != savedMode) {
                prefs.edit().putInt("night_mode", targetMode).apply()
                AppCompatDelegate.setDefaultNightMode(targetMode)
            }
        }

        // アプリ内表示言語の切替（システム / 日本語 / English）
        val currentLocales = AppCompatDelegate.getApplicationLocales()
        val currentTag = if (currentLocales.isEmpty) "" else currentLocales.toLanguageTags()
        val langCheckedId = when {
            currentTag.startsWith("ja") -> R.id.btnLangJa
            currentTag.startsWith("en") -> R.id.btnLangEn
            else -> R.id.btnLangSystem
        }
        binding.toggleLanguage.check(langCheckedId)

        binding.toggleLanguage.addOnButtonCheckedListener { _, buttonId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val targetTag = when (buttonId) {
                R.id.btnLangJa -> "ja"
                R.id.btnLangEn -> "en"
                else -> ""
            }
            val nowLocales = AppCompatDelegate.getApplicationLocales()
            val nowTag = if (nowLocales.isEmpty) "" else nowLocales.toLanguageTags()
            val same = when (targetTag) {
                "" -> nowTag.isEmpty()
                else -> nowTag.startsWith(targetTag)
            }
            if (!same) {
                val locales = if (targetTag.isEmpty()) {
                    LocaleListCompat.getEmptyLocaleList()
                } else {
                    LocaleListCompat.forLanguageTags(targetTag)
                }
                AppCompatDelegate.setApplicationLocales(locales)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. On-Device AI & OCR
    // -------------------------------------------------------------------------

    private fun setupAiSection() {
        setupCloudGeminiControls()
        refreshAiStatus()

        binding.btnPrepareAi.setOnClickListener {
            binding.btnPrepareAi.isEnabled = false
            applyAiStatusStyle(
                text = getString(R.string.settings_ai_downloading),
                bgColor = ContextCompat.getColor(this, R.color.status_warn_bg),
                textColor = ContextCompat.getColor(this, R.color.status_warn_text)
            )
            lifecycleScope.launch {
                try {
                    statusGeminiParser.downloadIfNeeded { progress ->
                        runOnUiThread {
                            if (!isDestroyed) {
                                binding.textAiStatus.text = progress.ifBlank {
                                    getString(R.string.settings_ai_downloading)
                                }
                            }
                        }
                    }
                } finally {
                    binding.btnPrepareAi.isEnabled = true
                    refreshAiStatus()
                }
            }
        }

        binding.rowBatchReparse.setOnClickListener {
            val running = BatchReparseService.state.value as? BatchReparseService.State.Running
            if (running != null) {
                showReparseProgressDialog(running)
            } else {
                showBatchReparseDialog()
            }
        }
    }

    private fun refreshAiStatus() {
        applyAiStatusStyle(
            text = getString(R.string.settings_ai_checking),
            bgColor = MaterialColors.getColor(binding.cardAiStatusPill, com.google.android.material.R.attr.colorSurfaceContainer),
            textColor = MaterialColors.getColor(binding.textAiStatus, com.google.android.material.R.attr.colorOnSurfaceVariant)
        )
        binding.btnPrepareAi.visibility = View.GONE

        lifecycleScope.launch {
            val status = statusGeminiParser.checkStatus(forceRefresh = true)
            when (status) {
                FeatureStatus.AVAILABLE -> {
                    applyAiStatusStyle(
                        text = getString(R.string.settings_ai_available),
                        bgColor = ContextCompat.getColor(this@SettingsActivity, R.color.status_ok_bg),
                        textColor = ContextCompat.getColor(this@SettingsActivity, R.color.status_ok_text)
                    )
                    binding.btnPrepareAi.visibility = View.GONE
                }
                FeatureStatus.DOWNLOADABLE -> {
                    applyAiStatusStyle(
                        text = getString(R.string.settings_ai_downloadable),
                        bgColor = ContextCompat.getColor(this@SettingsActivity, R.color.status_warn_bg),
                        textColor = ContextCompat.getColor(this@SettingsActivity, R.color.status_warn_text)
                    )
                    binding.btnPrepareAi.visibility = View.VISIBLE
                }
                FeatureStatus.DOWNLOADING -> {
                    applyAiStatusStyle(
                        text = getString(R.string.settings_ai_downloading),
                        bgColor = ContextCompat.getColor(this@SettingsActivity, R.color.status_warn_bg),
                        textColor = ContextCompat.getColor(this@SettingsActivity, R.color.status_warn_text)
                    )
                    binding.btnPrepareAi.visibility = View.GONE
                }
                else -> {
                    applyAiStatusStyle(
                        text = getString(R.string.settings_ai_unavailable),
                        bgColor = MaterialColors.getColor(binding.cardAiStatusPill, com.google.android.material.R.attr.colorSurfaceContainer),
                        textColor = MaterialColors.getColor(binding.textAiStatus, com.google.android.material.R.attr.colorOnSurfaceVariant)
                    )
                    binding.btnPrepareAi.visibility = View.GONE
                }
            }
        }
    }

    private fun applyAiStatusStyle(text: String, bgColor: Int, textColor: Int) {
        binding.textAiStatus.text = text
        binding.textAiStatus.setTextColor(textColor)
        binding.cardAiStatusPill.setCardBackgroundColor(bgColor)
    }

    private fun setupCloudGeminiControls() {
        val enabled = GeminiApiSettings.isEnabled(this)
        val savedModel = GeminiApiSettings.getModel(this)

        binding.switchCloudGemini.isChecked = enabled
        binding.cloudConfigContainer.visibility = if (enabled) View.VISIBLE else View.GONE
        binding.editCloudModel.setText(savedModel)
        syncModelToggleSelection(savedModel)
        refreshCloudStatusUi()

        binding.switchCloudGemini.setOnCheckedChangeListener { _, isChecked ->
            GeminiApiSettings.setEnabled(this, isChecked)
            binding.cloudConfigContainer.visibility = if (isChecked) View.VISIBLE else View.GONE
            refreshCloudStatusUi()
        }

        binding.toggleCloudModel.addOnButtonCheckedListener { _, buttonId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val preset = when (buttonId) {
                R.id.btnModelFlash -> GeminiApiSettings.MODEL_FLASH
                R.id.btnModelLite -> GeminiApiSettings.MODEL_FLASH_LITE
                R.id.btnModelPro -> GeminiApiSettings.MODEL_PRO
                else -> return@addOnButtonCheckedListener
            }
            if (binding.editCloudModel.text.toString().trim() != preset) {
                binding.editCloudModel.setText(preset)
            }
            GeminiApiSettings.setModel(this, preset)
            refreshCloudStatusUi()
        }

        binding.btnSaveApiKey.setOnClickListener {
            val enteredKey = binding.editCloudApiKey.text.toString().trim()
            val enteredModel = binding.editCloudModel.text.toString().trim()
            if (!GeminiApiSettings.isValidModelName(enteredModel)) {
                Toast.makeText(this, getString(R.string.settings_cloud_model_invalid), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            GeminiApiSettings.setModel(this, enteredModel)
            syncModelToggleSelection(enteredModel)

            if (enteredKey.isNotBlank()) {
                val ok = GeminiApiSettings.saveApiKey(this, enteredKey)
                if (ok) {
                    binding.editCloudApiKey.text?.clear()
                    Toast.makeText(this, getString(R.string.settings_cloud_key_saved), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, getString(R.string.settings_cloud_key_save_failed), Toast.LENGTH_LONG).show()
                }
            } else if (!GeminiApiSettings.hasApiKey(this)) {
                Toast.makeText(this, getString(R.string.settings_cloud_err_missing_key), Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, getString(R.string.saved), Toast.LENGTH_SHORT).show()
            }
            refreshCloudStatusUi()
        }

        binding.btnClearApiKey.setOnClickListener {
            GeminiApiSettings.clearApiKey(this)
            binding.editCloudApiKey.text?.clear()
            binding.textCloudTestResult.visibility = View.GONE
            Toast.makeText(this, getString(R.string.settings_cloud_key_cleared), Toast.LENGTH_SHORT).show()
            refreshCloudStatusUi()
        }

        binding.btnTestCloudApi.setOnClickListener {
            runCloudConnectionTest()
        }

        binding.btnFetchModels.setOnClickListener {
            fetchAvailableCloudModels()
        }

        binding.btnGetApiKey.setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://aistudio.google.com/apikey")))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, getString(R.string.no_app_for_action), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun syncModelToggleSelection(model: String) {
        when (model) {
            GeminiApiSettings.MODEL_FLASH -> binding.toggleCloudModel.check(R.id.btnModelFlash)
            GeminiApiSettings.MODEL_FLASH_LITE -> binding.toggleCloudModel.check(R.id.btnModelLite)
            GeminiApiSettings.MODEL_PRO -> binding.toggleCloudModel.check(R.id.btnModelPro)
            else -> binding.toggleCloudModel.clearChecked()
        }
    }

    private fun refreshCloudStatusUi() {
        val enabled = GeminiApiSettings.isEnabled(this)
        val masked = GeminiApiSettings.getMaskedApiKey(this)
        val model = GeminiApiSettings.getModel(this)

        if (masked.isNotBlank()) {
            binding.textSavedKeyHint.text = getString(R.string.settings_cloud_api_key_saved_hint, masked)
            binding.textSavedKeyHint.visibility = View.VISIBLE
            binding.btnClearApiKey.isEnabled = true
        } else {
            binding.textSavedKeyHint.visibility = View.GONE
            binding.btnClearApiKey.isEnabled = false
        }

        when {
            !enabled -> {
                binding.textCloudStatus.text = getString(R.string.settings_cloud_status_off)
                binding.cardCloudStatusPill.setCardBackgroundColor(
                    MaterialColors.getColor(binding.cardCloudStatusPill, com.google.android.material.R.attr.colorSurfaceContainer)
                )
                binding.textCloudStatus.setTextColor(
                    MaterialColors.getColor(binding.textCloudStatus, com.google.android.material.R.attr.colorOnSurfaceVariant)
                )
            }
            masked.isNotBlank() -> {
                binding.textCloudStatus.text = getString(R.string.settings_cloud_status_ready, model)
                binding.cardCloudStatusPill.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_ok_bg))
                binding.textCloudStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok_text))
            }
            else -> {
                binding.textCloudStatus.text = getString(R.string.settings_cloud_status_no_key)
                binding.cardCloudStatusPill.setCardBackgroundColor(ContextCompat.getColor(this, R.color.status_warn_bg))
                binding.textCloudStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn_text))
            }
        }
    }

    private fun runCloudConnectionTest() {
        val enteredKey = binding.editCloudApiKey.text.toString().trim()
        val effectiveKey = enteredKey.ifBlank { GeminiApiSettings.getApiKey(this) }
        val model = binding.editCloudModel.text.toString().trim().ifBlank { GeminiApiSettings.getModel(this) }

        if (effectiveKey.isBlank()) {
            showCloudTestResult(getString(R.string.settings_cloud_err_missing_key), isSuccess = false)
            return
        }
        if (!GeminiApiSettings.isValidModelName(model)) {
            showCloudTestResult(getString(R.string.settings_cloud_err_invalid_model), isSuccess = false)
            return
        }

        binding.btnTestCloudApi.isEnabled = false
        binding.textCloudTestResult.visibility = View.VISIBLE
        binding.textCloudTestResult.text = getString(R.string.settings_cloud_testing)
        binding.textCloudTestResult.setTextColor(
            MaterialColors.getColor(binding.textCloudTestResult, com.google.android.material.R.attr.colorOnSurfaceVariant)
        )

        lifecycleScope.launch {
            val result = GeminiCloudClient.testConnection(this@SettingsActivity, effectiveKey, model)
            if (isDestroyed || isFinishing) return@launch
            binding.btnTestCloudApi.isEnabled = true

            when (result) {
                is GeminiCloudClient.ConnectionTestResult.Success -> {
                    // テスト成功時に入力中の新しいキー／モデルがあればそのまま暗号化保存する
                    GeminiApiSettings.setModel(this@SettingsActivity, model)
                    syncModelToggleSelection(model)
                    if (enteredKey.isNotBlank()) {
                        GeminiApiSettings.saveApiKey(this@SettingsActivity, enteredKey)
                        binding.editCloudApiKey.text?.clear()
                    }
                    refreshCloudStatusUi()
                    showCloudTestResult(getString(R.string.settings_cloud_test_ok, model), isSuccess = true)
                }
                is GeminiCloudClient.ConnectionTestResult.Failure -> {
                    showCloudTestResult(formatCloudError(result.errorType, result.detail), isSuccess = false)
                }
            }
        }
    }

    private fun fetchAvailableCloudModels() {
        val enteredKey = binding.editCloudApiKey.text.toString().trim()
        val effectiveKey = enteredKey.ifBlank { GeminiApiSettings.getApiKey(this) }
        if (effectiveKey.isBlank()) {
            showCloudTestResult(getString(R.string.settings_cloud_err_missing_key), isSuccess = false)
            return
        }

        binding.btnFetchModels.isEnabled = false
        binding.textCloudTestResult.visibility = View.VISIBLE
        binding.textCloudTestResult.text = getString(R.string.settings_cloud_fetching_models)
        binding.textCloudTestResult.setTextColor(
            MaterialColors.getColor(binding.textCloudTestResult, com.google.android.material.R.attr.colorOnSurfaceVariant)
        )

        lifecycleScope.launch {
            val result = GeminiCloudClient.listAvailableModels(this@SettingsActivity, effectiveKey)
            if (isDestroyed || isFinishing) return@launch
            binding.btnFetchModels.isEnabled = true

            when (result) {
                is GeminiCloudClient.ListModelsResult.Success -> {
                    if (result.models.isEmpty()) {
                        showCloudTestResult(getString(R.string.settings_cloud_no_models), isSuccess = false)
                        return@launch
                    }
                    binding.textCloudTestResult.visibility = View.GONE
                    val modelArray = result.models.toTypedArray()
                    val current = binding.editCloudModel.text.toString().trim()
                    val checkedIndex = result.models.indexOf(current).coerceAtLeast(0)
                    var selectedIndex = checkedIndex
                    AlertDialog.Builder(this@SettingsActivity)
                        .setTitle(R.string.settings_cloud_select_model_title)
                        .setSingleChoiceItems(modelArray, checkedIndex) { _, which ->
                            selectedIndex = which
                        }
                        .setPositiveButton(R.string.set) { _, _ ->
                            val picked = modelArray[selectedIndex]
                            binding.editCloudModel.setText(picked)
                            GeminiApiSettings.setModel(this@SettingsActivity, picked)
                            syncModelToggleSelection(picked)
                            refreshCloudStatusUi()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
                is GeminiCloudClient.ListModelsResult.Failure -> {
                    showCloudTestResult(formatCloudError(result.errorType, result.detail), isSuccess = false)
                }
            }
        }
    }

    private fun formatCloudError(errorType: GeminiCloudClient.CloudErrorType, detail: String): String =
        when (errorType) {
            GeminiCloudClient.CloudErrorType.MISSING_KEY -> getString(R.string.settings_cloud_err_missing_key)
            GeminiCloudClient.CloudErrorType.INVALID_MODEL -> getString(R.string.settings_cloud_err_invalid_model)
            GeminiCloudClient.CloudErrorType.OFFLINE -> getString(R.string.settings_cloud_err_offline)
            GeminiCloudClient.CloudErrorType.AUTH_ERROR -> getString(R.string.settings_cloud_err_auth)
            GeminiCloudClient.CloudErrorType.MODEL_NOT_FOUND -> getString(R.string.settings_cloud_err_model_not_found)
            GeminiCloudClient.CloudErrorType.RATE_LIMITED -> getString(R.string.settings_cloud_err_rate_limited)
            GeminiCloudClient.CloudErrorType.NETWORK_ERROR -> getString(R.string.settings_cloud_err_network, detail)
            GeminiCloudClient.CloudErrorType.API_ERROR -> getString(R.string.settings_cloud_err_api, detail)
        }

    private fun showCloudTestResult(message: String, isSuccess: Boolean) {
        binding.textCloudTestResult.visibility = View.VISIBLE
        binding.textCloudTestResult.text = message
        binding.textCloudTestResult.setTextColor(
            ContextCompat.getColor(
                this,
                if (isSuccess) R.color.status_ok_text else R.color.badge_duplicate_text
            )
        )
    }

    private fun showBatchReparseDialog() {
        lifecycleScope.launch {
            val cloudReady = GeminiApiSettings.isReadyToUse(this@SettingsActivity)
            val counts = viewModel.countReparseTargets(excludeCloudParsedForLowAccuracy = cloudReady)
            if (isDestroyed || isFinishing) return@launch

            val model = GeminiApiSettings.getModel(this@SettingsActivity)
            val message = if (cloudReady) {
                getString(R.string.reparse_dialog_message_cloud, model)
            } else {
                getString(R.string.reparse_dialog_message)
            }

            // AlertDialog で setMessage() と setSingleChoiceItems() を併用すると選択肢が非表示になるため
            // 説明文と RadioGroup をまとめたカスタム View を構築する
            val density = resources.displayMetrics.density
            val padH = (24 * density).toInt()
            val padTop = (12 * density).toInt()
            val gap = (12 * density).toInt()

            val container = android.widget.LinearLayout(this@SettingsActivity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(padH, padTop, padH, 0)
            }
            val msgView = android.widget.TextView(this@SettingsActivity).apply {
                text = message
                textSize = 14f
                setTextColor(
                    MaterialColors.getColor(
                        this@SettingsActivity,
                        com.google.android.material.R.attr.colorOnSurfaceVariant,
                        android.graphics.Color.GRAY
                    )
                )
            }
            val radioLow = android.widget.RadioButton(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = getString(R.string.reparse_mode_low_accuracy_count, counts.lowAccuracyCount)
                setPadding((8 * density).toInt(), (8 * density).toInt(), 0, (8 * density).toInt())
            }
            val radioUnparsed = android.widget.RadioButton(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = getString(R.string.reparse_mode_cloud_unparsed_count, counts.cloudUnparsedCount)
                setPadding((8 * density).toInt(), (8 * density).toInt(), 0, (8 * density).toInt())
            }
            val radioAll = android.widget.RadioButton(this@SettingsActivity).apply {
                id = View.generateViewId()
                text = getString(
                    if (cloudReady) R.string.reparse_mode_all_force_count else R.string.reparse_mode_all_count,
                    counts.allWithImagesCount
                )
                setPadding((8 * density).toInt(), (8 * density).toInt(), 0, (8 * density).toInt())
            }
            val radioGroup = android.widget.RadioGroup(this@SettingsActivity).apply {
                orientation = android.widget.RadioGroup.VERTICAL
                val lp = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = gap }
                layoutParams = lp
                addView(radioLow)
                if (cloudReady) {
                    addView(radioUnparsed)
                }
                addView(radioAll)
                // クラウド有効時は「クラウド未解析のすべて」をデフォルト選択（解析済みタグ付きを自動スキップ）
                check(if (cloudReady) radioUnparsed.id else radioLow.id)
            }
            container.addView(msgView)
            container.addView(radioGroup)

            AlertDialog.Builder(this@SettingsActivity)
                .setTitle(R.string.reparse_dialog_title)
                .setView(container)
                .setPositiveButton(R.string.btn_rescan) { _, _ ->
                    val mode = when (radioGroup.checkedRadioButtonId) {
                        radioLow.id -> BusinessCardViewModel.ReparseMode.LOW_ACCURACY
                        radioUnparsed.id -> BusinessCardViewModel.ReparseMode.CLOUD_UNPARSED
                        else -> BusinessCardViewModel.ReparseMode.ALL_FORCE
                    }
                    performBatchReparse(mode)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun performBatchReparse(mode: BusinessCardViewModel.ReparseMode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingReparseMode = mode
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchBackgroundReparse(mode)
    }

    private fun launchBackgroundReparse(mode: BusinessCardViewModel.ReparseMode) {
        val cloudReady = GeminiApiSettings.isReadyToUse(this)
        val model = GeminiApiSettings.getModel(this)
        BatchReparseService.start(this, mode)
        showReparseProgressDialog(
            BatchReparseService.State.Running(
                current = 0,
                total = 0,
                updatedCount = 0,
                usingCloud = cloudReady,
                model = model
            )
        )
    }

    private fun formatReparseProgressText(state: BatchReparseService.State.Running): String =
        if (state.usingCloud) {
            getString(R.string.reparse_progress_cloud, state.model, state.current, state.total)
        } else {
            getString(R.string.reparse_progress, state.current, state.total)
        }

    private fun formatReparseDialogMessage(state: BatchReparseService.State.Running): String =
        "${formatReparseProgressText(state)}\n\n${getString(R.string.reparse_progress_bg_note)}"

    private fun showReparseProgressDialog(state: BatchReparseService.State.Running) {
        if (isDestroyed || isFinishing) return
        val existing = activeProgressDialog
        if (existing != null && existing.isShowing) {
            existing.setMessage(formatReparseDialogMessage(state))
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.reparse_dialog_title)
            .setMessage(formatReparseDialogMessage(state))
            .setCancelable(true)
            .setPositiveButton(R.string.reparse_continue_in_background) { d, _ ->
                runCatching { d.dismiss() }
                Toast.makeText(this, getString(R.string.reparse_started_background), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel) { d, _ ->
                BatchReparseService.cancel(this)
                runCatching { d.dismiss() }
            }
            .setOnDismissListener {
                if (activeProgressDialog == it) {
                    activeProgressDialog = null
                }
            }
            .create()
        activeProgressDialog = dialog
        dialog.show()
    }

    private fun safeDismissProgressDialog() {
        val dialog = activeProgressDialog ?: return
        activeProgressDialog = null
        if (!isDestroyed && dialog.isShowing) {
            runCatching { dialog.dismiss() }
        }
    }

    private fun observeBatchReparseState() {
        // 画面起動時にすでに完了済みの過去イベントが再トーストされないよう記録しておく
        lastHandledReparseEventId = when (val initial = BatchReparseService.state.value) {
            is BatchReparseService.State.Completed -> initial.eventId
            is BatchReparseService.State.Cancelled -> initial.eventId
            is BatchReparseService.State.Failed -> initial.eventId
            else -> 0L
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                BatchReparseService.state.collect { state ->
                    when (state) {
                        is BatchReparseService.State.Idle -> {
                            binding.textBatchReparseStatus.visibility = View.GONE
                        }
                        is BatchReparseService.State.Running -> {
                            val progress = formatReparseProgressText(state)
                            binding.textBatchReparseStatus.visibility = View.VISIBLE
                            binding.textBatchReparseStatus.text = getString(R.string.reparse_row_running_hint, progress)
                            activeProgressDialog?.takeIf { it.isShowing }?.setMessage(
                                formatReparseDialogMessage(state)
                            )
                        }
                        is BatchReparseService.State.Completed -> {
                            binding.textBatchReparseStatus.visibility = View.GONE
                            safeDismissProgressDialog()
                            if (state.eventId != lastHandledReparseEventId) {
                                lastHandledReparseEventId = state.eventId
                                val msg = if (state.updatedCount > 0) {
                                    if (state.usingCloud) {
                                        getString(
                                            R.string.reparse_completed_cloud,
                                            state.updatedCount,
                                            state.cloudSuccessCount,
                                            state.localFallbackCount
                                        )
                                    } else {
                                        getString(R.string.reparse_completed, state.updatedCount)
                                    }
                                } else {
                                    getString(R.string.reparse_no_eligible)
                                }
                                Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
                            }
                        }
                        is BatchReparseService.State.Cancelled -> {
                            binding.textBatchReparseStatus.visibility = View.GONE
                            safeDismissProgressDialog()
                            if (state.eventId != lastHandledReparseEventId) {
                                lastHandledReparseEventId = state.eventId
                                Toast.makeText(
                                    this@SettingsActivity,
                                    getString(R.string.reparse_cancelled, state.updatedCount),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        is BatchReparseService.State.Failed -> {
                            binding.textBatchReparseStatus.visibility = View.GONE
                            safeDismissProgressDialog()
                            if (state.eventId != lastHandledReparseEventId) {
                                lastHandledReparseEventId = state.eventId
                                Toast.makeText(
                                    this@SettingsActivity,
                                    getString(R.string.reparse_failed, state.errorMessage),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. Data Management
    // -------------------------------------------------------------------------

    private fun setupDataManagementSection() {
        binding.rowMergeDuplicates.setOnClickListener {
            startActivity(Intent(this, MergeDuplicatesActivity::class.java))
        }
        binding.rowImportVcard.setOnClickListener {
            pickVcfFile.launch("*/*")
        }
        binding.rowImportCsv.setOnClickListener {
            pickCsvFile.launch("*/*")
        }
        binding.rowExportCsv.setOnClickListener {
            exportCsv()
        }
        binding.rowBackupZip.setOnClickListener {
            backupZip()
        }
        binding.rowRestoreBackup.setOnClickListener {
            pickBackupFile.launch("*/*")
        }
    }

    private fun exportCsv() {
        lifecycleScope.launch {
            val cards = viewModel.getAllCardsList()
            if (cards.isEmpty()) {
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.no_contacts_to_export),
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            val file = BackupManager.createCsvFile(this@SettingsActivity, cards)
            BackupManager.shareFile(
                context = this@SettingsActivity,
                file = file,
                mimeType = "text/csv",
                subject = getString(R.string.export_csv_subject),
                chooserTitle = getString(R.string.export_via_chooser)
            )
        }
    }

    private fun backupZip() {
        lifecycleScope.launch {
            val cards = viewModel.getAllCardsList()
            val logs = viewModel.getAllLogs()
            if (cards.isEmpty()) {
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.no_contacts_to_backup),
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            val result = try {
                BackupManager.createBackupZip(this@SettingsActivity, cards, logs)
            } catch (e: Exception) {
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.backup_failed, e.message),
                    Toast.LENGTH_LONG
                ).show()
                return@launch
            }
            BackupManager.shareFile(
                context = this@SettingsActivity,
                file = result.file,
                mimeType = "application/zip",
                subject = getString(R.string.backup_subject_format, result.dateStamp),
                chooserTitle = getString(R.string.backup_via_chooser)
            )
        }
    }

    private fun restoreFromBackup(uri: Uri) {
        lifecycleScope.launch {
            try {
                val count = BackupManager.restoreFromUri(this@SettingsActivity, uri, viewModel)
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.restored_contacts, count),
                    Toast.LENGTH_LONG
                ).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.restore_failed, e.message),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun importVCard(uri: Uri) {
        lifecycleScope.launch {
            try {
                val imported = BackupManager.importVCard(this@SettingsActivity, uri, viewModel)
                val msg = if (imported > 0) {
                    getString(R.string.import_vcard_success, imported)
                } else {
                    getString(R.string.import_vcard_none)
                }
                Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.import_vcard_failed, e.message),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun importCsv(uri: Uri) {
        lifecycleScope.launch {
            try {
                when (val result = BackupManager.importCsv(this@SettingsActivity, uri, viewModel)) {
                    is BackupManager.CsvImportResult.NoColumns -> {
                        Toast.makeText(
                            this@SettingsActivity,
                            getString(R.string.import_csv_no_columns),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is BackupManager.CsvImportResult.Imported -> {
                        val msg = if (result.count > 0) {
                            getString(R.string.import_csv_success, result.count)
                        } else {
                            getString(R.string.import_csv_none)
                        }
                        Toast.makeText(this@SettingsActivity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.import_csv_failed, e.message),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. About & Privacy
    // -------------------------------------------------------------------------

    private fun setupAboutSection() {
        binding.textVersion.text = getString(
            R.string.version_format,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE
        )
        binding.rowAbout.setOnClickListener {
            showAbout()
        }
    }

    private fun showAbout() {
        AlertDialog.Builder(this)
            .setTitle(R.string.app_name)
            .setMessage(
                getString(
                    R.string.about_message,
                    BuildConfig.VERSION_NAME,
                    BuildConfig.VERSION_CODE,
                    BuildConfig.BUILD_DATE
                )
            )
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.about_view_source) { _, _ ->
                try {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("https://github.com/keimech/meishideck")
                        )
                    )
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this, getString(R.string.no_app_for_action), Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }
}
