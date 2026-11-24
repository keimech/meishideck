package com.businesscard.scanner.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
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
import androidx.lifecycle.lifecycleScope
import com.businesscard.scanner.BuildConfig
import com.businesscard.scanner.R
import com.businesscard.scanner.databinding.ActivitySettingsBinding
import com.businesscard.scanner.ocr.GeminiContactParser
import com.businesscard.scanner.ocr.OcrHelper
import com.businesscard.scanner.util.BackupManager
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
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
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
            showBatchReparseDialog()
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

    private fun showBatchReparseDialog() {
        val options = arrayOf(
            getString(R.string.reparse_mode_low_accuracy),
            getString(R.string.reparse_mode_all)
        )
        var selectedMode = 0
        AlertDialog.Builder(this)
            .setTitle(R.string.reparse_dialog_title)
            .setMessage(R.string.reparse_dialog_message)
            .setSingleChoiceItems(options, 0) { _, which ->
                selectedMode = which
            }
            .setPositiveButton(R.string.add) { _, _ ->
                performBatchReparse(lowAccuracyOnly = (selectedMode == 0))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun performBatchReparse(lowAccuracyOnly: Boolean) {
        val progressDialog = AlertDialog.Builder(this)
            .setTitle(R.string.reparse_dialog_title)
            .setMessage(getString(R.string.reparse_progress, 0, 0))
            .setCancelable(false)
            .create()

        progressDialog.show()

        lifecycleScope.launch {
            val ocrHelper = OcrHelper()
            val geminiParser = GeminiContactParser()
            try {
                geminiParser.warmup()
                val count = viewModel.batchReparseCards(
                    this@SettingsActivity,
                    lowAccuracyOnly,
                    ocrHelper,
                    geminiParser
                ) { current, total ->
                    progressDialog.setMessage(getString(R.string.reparse_progress, current, total))
                }
                progressDialog.dismiss()
                if (count > 0) {
                    Toast.makeText(
                        this@SettingsActivity,
                        getString(R.string.reparse_completed, count),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(
                        this@SettingsActivity,
                        getString(R.string.reparse_no_eligible),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (e: Exception) {
                progressDialog.dismiss()
                Toast.makeText(
                    this@SettingsActivity,
                    getString(R.string.reparse_failed, e.message ?: ""),
                    Toast.LENGTH_LONG
                ).show()
            } finally {
                ocrHelper.close()
                geminiParser.close()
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
                            Uri.parse("https://github.com/keimech/gemini-contactcard-scanner")
                        )
                    )
                } catch (e: ActivityNotFoundException) {
                    Toast.makeText(this, getString(R.string.no_app_for_action), Toast.LENGTH_SHORT).show()
                }
            }
            .show()
    }
}
