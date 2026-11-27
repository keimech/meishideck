package com.businesscard.scanner.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.businesscard.scanner.R
import com.businesscard.scanner.data.BusinessCard
import com.businesscard.scanner.databinding.ActivityEditContactBinding
import com.businesscard.scanner.ocr.GeminiContactParser
import com.businesscard.scanner.ocr.OcrHelper
import kotlinx.coroutines.launch
import java.io.File

class EditContactActivity : AppCompatActivity() {

    private lateinit var binding: ActivityEditContactBinding
    private val viewModel: BusinessCardViewModel by viewModels()
    private val ocrHelper = OcrHelper()
    private val geminiParser = GeminiContactParser()

    private val speechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val words = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!words.isNullOrBlank()) {
                val current = binding.editNotes.text.toString()
                val updated = if (current.isBlank()) words else "$current\n$words"
                binding.editNotes.setText(updated)
                binding.editNotes.setSelection(updated.length)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityEditContactBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.edit_contact)

        lifecycleScope.launch { geminiParser.warmup() }

        val cardId = intent.getLongExtra(EXTRA_CARD_ID, -1L)
        if (cardId == -1L) { finish(); return }

        lifecycleScope.launch load@{
            val card = viewModel.getCardById(cardId)
            if (card == null) { finish(); return@load }

            binding.editPersonName.setText(card.personName)
            binding.editPhoneticName.setText(card.phoneticName)
            binding.editCompanyName.setText(card.companyName)
            binding.editJobTitle.setText(card.jobTitle)
            binding.editPhone.setText(card.phone)
            binding.editMobile.setText(card.mobile)
            binding.editEmail.setText(card.email)
            binding.editWebsite.setText(card.website)
            binding.editAddress.setText(card.address)
            binding.editNotes.setText(card.notes)
            setupTagChips(card)

            val imagePaths = ArrayList<String>()
            if (card.frontImagePath.isNotBlank()) imagePaths.add(card.frontImagePath)
            if (card.backImagePath.isNotBlank()) imagePaths.add(card.backImagePath)

            if (card.frontImagePath.isNotBlank()) {
                Glide.with(this@EditContactActivity).load(File(card.frontImagePath))
                    .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
                    .into(binding.imageFront)
                binding.cardFrontContainer.visibility = View.VISIBLE
                binding.imageFront.setOnClickListener { openImageViewer(imagePaths, 0) }
            } else {
                binding.cardFrontContainer.visibility = View.GONE
            }
            if (card.backImagePath.isNotBlank()) {
                Glide.with(this@EditContactActivity).load(File(card.backImagePath))
                    .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
                    .into(binding.imageBack)
                binding.cardBackContainer.visibility = View.VISIBLE
                val backIndex = if (card.frontImagePath.isNotBlank()) 1 else 0
                binding.imageBack.setOnClickListener { openImageViewer(imagePaths, backIndex) }
            } else {
                binding.cardBackContainer.visibility = View.GONE
            }

            val hasImages = card.frontImagePath.isNotBlank() || card.backImagePath.isNotBlank()
            binding.labelCardImages.visibility = if (hasImages) View.VISIBLE else View.GONE
            binding.btnRescan.visibility = if (hasImages) View.VISIBLE else View.GONE

            binding.btnRescan.setOnClickListener {
                lifecycleScope.launch {
                    setBusy(true)
                    try {
                        val outcome = viewModel.rescanCardWithDetails(this@EditContactActivity, card, ocrHelper, geminiParser)
                        if (outcome != null) {
                            val updated = outcome.card
                            binding.editPersonName.setText(updated.personName)
                            binding.editPhoneticName.setText(updated.phoneticName)
                            binding.editCompanyName.setText(updated.companyName)
                            binding.editJobTitle.setText(updated.jobTitle)
                            binding.editPhone.setText(updated.phone)
                            binding.editMobile.setText(updated.mobile)
                            binding.editEmail.setText(updated.email)
                            binding.editWebsite.setText(updated.website)
                            binding.editAddress.setText(updated.address)
                            if (outcome.usedCloud) {
                                val updatedTags = com.businesscard.scanner.util.TagUtils.markCloudParsed(
                                    binding.editTags.text.toString()
                                )
                                binding.editTags.setText(updatedTags)
                                renderTagChips(updatedTags)
                            }
                            val msg = if (outcome.usedCloud) {
                                getString(
                                    R.string.rescan_success_cloud,
                                    com.businesscard.scanner.util.GeminiApiSettings.getModel(this@EditContactActivity)
                                )
                            } else {
                                getString(R.string.rescan_success)
                            }
                            Toast.makeText(this@EditContactActivity, msg, Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(this@EditContactActivity, getString(R.string.rescan_no_images), Toast.LENGTH_LONG).show()
                        }
                    } finally {
                        setBusy(false)
                    }
                }
            }

            if (intent.getBooleanExtra(EXTRA_AUTO_RESCAN, false)) {
                binding.btnRescan.performClick()
            }

            binding.btnDictateNotes.setOnClickListener { startSpeechRecognition() }

            binding.btnSave.setOnClickListener {
                val updated = card.copy(
                    personName = binding.editPersonName.text.toString().trim(),
                    phoneticName = binding.editPhoneticName.text.toString().trim(),
                    companyName = binding.editCompanyName.text.toString().trim(),
                    jobTitle = binding.editJobTitle.text.toString().trim(),
                    phone = binding.editPhone.text.toString().trim(),
                    mobile = binding.editMobile.text.toString().trim(),
                    email = binding.editEmail.text.toString().trim(),
                    website = binding.editWebsite.text.toString().trim(),
                    address = binding.editAddress.text.toString().trim(),
                    notes = binding.editNotes.text.toString().trim(),
                    tags = binding.editTags.text.toString().trim()
                )
                lifecycleScope.launch {
                    viewModel.updateNow(updated)
                    Toast.makeText(this@EditContactActivity, getString(R.string.saved), Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }
    }

    private fun setBusy(busy: Boolean) {
        binding.rescanProgress.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnRescan.isEnabled = !busy
        binding.btnSave.isEnabled = !busy
    }

    private fun setupTagChips(card: BusinessCard) {
        binding.editTags.setText(card.tags)
        renderTagChips(card.tags)
        binding.chipAddTag.setOnClickListener {
            val density = resources.displayMetrics.density
            val sidePad = (24 * density).toInt()
            val topPad = (12 * density).toInt()
            val input = android.widget.EditText(this).apply {
                hint = getString(R.string.tag_name_hint)
            }
            val container = FrameLayout(this).apply {
                setPadding(sidePad, topPad, sidePad, 0)
                addView(input)
            }
            AlertDialog.Builder(this)
                .setTitle(R.string.add_tag_title)
                .setView(container)
                .setPositiveButton(R.string.add) { _, _ ->
                    val newTag = input.text.toString().trim()
                    if (newTag.isNotBlank()) {
                        val updated = com.businesscard.scanner.util.TagUtils.add(
                            binding.editTags.text.toString(),
                            newTag
                        )
                        binding.editTags.setText(updated)
                        renderTagChips(updated)
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun renderTagChips(tagsStr: String) {
        val addChip = binding.chipAddTag
        binding.chipGroupTags.removeAllViews()
        binding.chipGroupTags.addView(addChip)
        com.businesscard.scanner.util.TagUtils.parse(tagsStr).forEach { tag ->
            val chip = com.google.android.material.chip.Chip(this).apply {
                text = tag
                isCloseIconVisible = true
                setOnCloseIconClickListener {
                    val updated = com.businesscard.scanner.util.TagUtils.remove(
                        binding.editTags.text.toString(),
                        tag
                    )
                    binding.editTags.setText(updated)
                    renderTagChips(updated)
                }
            }
            binding.chipGroupTags.addView(chip, binding.chipGroupTags.childCount - 1)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ocrHelper.close()
        geminiParser.close()
    }

    private fun openImageViewer(paths: ArrayList<String>, startIndex: Int) {
        ImageViewerActivity.start(this, paths, startIndex)
    }

    private fun startSpeechRecognition() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, getString(R.string.speech_prompt))
        }
        try {
            speechLauncher.launch(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.speech_unavailable), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    companion object {
        const val EXTRA_CARD_ID = "extra_card_id"
        const val EXTRA_AUTO_RESCAN = "extra_auto_rescan"
    }
}
