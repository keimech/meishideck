package com.businesscard.scanner.ui

import android.Manifest
import android.app.AlarmManager
import android.app.DatePickerDialog
import android.app.PendingIntent
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.ContactsContract
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.businesscard.scanner.R
import com.businesscard.scanner.data.BusinessCard
import com.businesscard.scanner.data.InteractionLog
import com.businesscard.scanner.databinding.ActivityContactDetailBinding
import com.businesscard.scanner.ocr.TextParser
import com.businesscard.scanner.util.VCardUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class ContactDetailActivity : AppCompatActivity() {

    private lateinit var binding: ActivityContactDetailBinding
    private val viewModel: BusinessCardViewModel by viewModels()
    private var card: BusinessCard? = null
    private var showingBackSide: Boolean = false

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) card?.let { showReminderPicker(it) }
        else Toast.makeText(this, getString(R.string.notification_permission_needed), Toast.LENGTH_LONG).show()
    }

    private val requestRecordAudioPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) openMeetingRecorder()
        else Toast.makeText(this, getString(R.string.record_permission_denied), Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityContactDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        val cardId = intent.getLongExtra(EXTRA_CARD_ID, -1L)
        if (cardId == -1L) { finish(); return }

        viewModel.getLogsForCard(cardId).observe(this) { logs ->
            displayLogs(logs)
        }

        binding.toggleCardSide.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                showingBackSide = (checkedId == R.id.btnSideBack)
                card?.let { updateHeroCardImage(it) }
            }
        }

        binding.btnAddInteraction.setOnClickListener { showAddInteractionDialog() }
        binding.btnSetReminder.setOnClickListener { card?.let { checkAndShowReminderPicker(it) } }
        binding.btnRecordMeeting.setOnClickListener { checkAndOpenMeetingRecorder() }

        // 生 OCR・デバッグのアコーディオン開閉
        binding.btnToggleRawOcr.setOnClickListener {
            val expanded = binding.rawOcrContentContainer.visibility == View.VISIBLE
            if (!expanded) {
                card?.let {
                    binding.textParseDebug.text = TextParser.debugParse(it.rawTextFront, it.rawTextBack)
                }
            }
            binding.rawOcrContentContainer.visibility = if (expanded) View.GONE else View.VISIBLE
            binding.btnToggleRawOcr.text = getString(
                if (expanded) R.string.raw_ocr_toggle_show else R.string.raw_ocr_toggle_hide
            )
        }
    }

    override fun onResume() {
        super.onResume()
        val cardId = intent.getLongExtra(EXTRA_CARD_ID, -1L)
        if (cardId != -1L) loadCard(cardId)
    }

    private fun loadCard(cardId: Long) {
        lifecycleScope.launch {
            card = viewModel.getCardById(cardId)
            card?.let { displayCard(it) } ?: finish()
        }
    }

    private fun displayCard(card: BusinessCard) {
        supportActionBar?.title = card.personName.ifBlank { getString(R.string.contact_details) }

        // ヒーロー名刺カード領域
        val hasFront = card.frontImagePath.isNotBlank()
        val hasBack = card.backImagePath.isNotBlank()
        if (hasFront || hasBack) {
            binding.heroCardContainer.visibility = View.VISIBLE
            if (hasFront && hasBack) {
                binding.toggleCardSideContainer.visibility = View.VISIBLE
                val targetId = if (showingBackSide) R.id.btnSideBack else R.id.btnSideFront
                if (binding.toggleCardSide.checkedButtonId != targetId) {
                    binding.toggleCardSide.check(targetId)
                }
            } else {
                binding.toggleCardSideContainer.visibility = View.GONE
                showingBackSide = !hasFront
            }
            updateHeroCardImage(card)
        } else {
            binding.heroCardContainer.visibility = View.GONE
        }

        // プロフィール表示（ふりがなを分離）
        binding.textPersonName.text = card.personName.ifBlank { getString(R.string.fallback_unknown_name) }
        if (card.phoneticName.isNotBlank()) {
            binding.textPhoneticName.text = card.phoneticName
            binding.textPhoneticName.visibility = View.VISIBLE
        } else {
            binding.textPhoneticName.visibility = View.GONE
        }
        if (card.companyName.isNotBlank()) {
            binding.textCompanyName.text = card.companyName
            binding.textCompanyName.visibility = View.VISIBLE
        } else {
            binding.textCompanyName.visibility = View.GONE
        }
        if (card.jobTitle.isNotBlank()) {
            binding.textJobTitle.text = card.jobTitle
            binding.textJobTitle.visibility = View.VISIBLE
        } else {
            binding.textJobTitle.visibility = View.GONE
        }

        // クイックアクション（Call / Email / Map / Share）
        val primaryPhone = card.phone.ifBlank { card.mobile }
        val hasPhone = primaryPhone.isNotBlank()
        setQuickActionEnabled(binding.quickActionCall, hasPhone)
        binding.quickActionCall.setOnClickListener {
            if (hasPhone) {
                dialNumber(primaryPhone)
            }
        }

        val hasEmail = card.email.isNotBlank()
        setQuickActionEnabled(binding.quickActionEmail, hasEmail)
        binding.quickActionEmail.setOnClickListener {
            if (hasEmail) {
                sendEmail(card.email)
            }
        }

        val hasAddress = card.address.isNotBlank()
        setQuickActionEnabled(binding.quickActionMap, hasAddress)
        binding.quickActionMap.setOnClickListener {
            if (hasAddress) {
                openMap(card.address)
            }
        }

        setQuickActionEnabled(binding.quickActionShare, true)
        binding.quickActionShare.setOnClickListener {
            shareVCard(card)
        }

        // 連絡先情報カード
        setField(binding.rowPhone, binding.textPhone, card.phone)
        setField(binding.rowMobile, binding.textMobile, card.mobile)
        setField(binding.rowEmail, binding.textEmail, card.email)
        setField(binding.rowWebsite, binding.textWebsite, card.website)
        setField(binding.rowAddress, binding.textAddress, card.address)
        setField(binding.rowNotes, binding.textNotes, card.notes)

        val tagList = card.tags.split(",").map { it.trim() }.filter { it.isNotBlank() }
        if (tagList.isNotEmpty()) {
            binding.chipGroupDetailTags.removeAllViews()
            tagList.forEach { tag ->
                val chip = com.google.android.material.chip.Chip(this).apply {
                    text = tag
                    isClickable = false
                }
                binding.chipGroupDetailTags.addView(chip)
            }
            binding.rowTags.visibility = View.VISIBLE
        } else {
            binding.rowTags.visibility = View.GONE
        }

        val hasAnyContactInfo = card.phone.isNotBlank() ||
            card.mobile.isNotBlank() ||
            card.email.isNotBlank() ||
            card.website.isNotBlank() ||
            card.address.isNotBlank() ||
            card.notes.isNotBlank() ||
            tagList.isNotEmpty()
        binding.cardContactInfo.visibility = if (hasAnyContactInfo) View.VISIBLE else View.GONE

        // 各行全体をタップ可能にしてアクション起動
        binding.rowPhone.setOnClickListener { dialNumber(card.phone) }
        binding.rowMobile.setOnClickListener { dialNumber(card.mobile) }
        binding.rowEmail.setOnClickListener { sendEmail(card.email) }
        binding.rowWebsite.setOnClickListener { openWebsite(card.website) }
        binding.rowAddress.setOnClickListener { openMap(card.address) }

        // 生 OCR & パーサーデバッグ（デフォルト折りたたみ）
        if (card.rawTextFront.isNotBlank() || card.rawTextBack.isNotBlank()) {
            binding.textRawOcr.text = buildString {
                if (card.rawTextFront.isNotBlank()) append("--- Front ---\n${card.rawTextFront}\n\n")
                if (card.rawTextBack.isNotBlank()) append("--- Back ---\n${card.rawTextBack}")
            }
            if (binding.rawOcrContentContainer.visibility == View.VISIBLE) {
                binding.textParseDebug.text = TextParser.debugParse(card.rawTextFront, card.rawTextBack)
            }
            binding.rawOcrAccordionCard.visibility = View.VISIBLE
        } else {
            binding.rawOcrContentContainer.visibility = View.GONE
            binding.btnToggleRawOcr.text = getString(R.string.raw_ocr_toggle_show)
            binding.rawOcrAccordionCard.visibility = View.GONE
        }
    }

    private fun updateHeroCardImage(card: BusinessCard) {
        val imagePaths = ArrayList<String>()
        if (card.frontImagePath.isNotBlank()) imagePaths.add(card.frontImagePath)
        if (card.backImagePath.isNotBlank()) imagePaths.add(card.backImagePath)
        if (imagePaths.isEmpty()) return

        val showBack = showingBackSide && card.backImagePath.isNotBlank()
        val activePath = if (showBack) card.backImagePath else card.frontImagePath
        val activeIndex = if (showBack && card.frontImagePath.isNotBlank()) 1 else 0

        Glide.with(this)
            .load(File(activePath))
            .diskCacheStrategy(DiskCacheStrategy.RESOURCE)
            .into(binding.imageHeroCard)

        binding.imageHeroCard.contentDescription = getString(
            if (showBack) R.string.back_image_tap else R.string.front_image_tap
        )
        binding.imageHeroCard.setOnClickListener {
            openImageViewer(imagePaths, activeIndex)
        }
    }

    private fun setQuickActionEnabled(view: View, enabled: Boolean) {
        view.isEnabled = enabled
        view.isClickable = enabled
        view.alpha = if (enabled) 1.0f else 0.4f
    }

    private fun dialNumber(rawPhone: String) {
        val dialable = VCardUtils.dialable(rawPhone.lines().firstOrNull { it.isNotBlank() }.orEmpty())
        safeLaunch(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$dialable")))
    }

    private fun sendEmail(email: String) {
        // Uri.fromParts prevents query-parameter injection in mailto: URIs.
        safeLaunch(Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", email, null)))
    }

    private fun openWebsite(raw: String) {
        val url = if (raw.startsWith("https://") || raw.startsWith("http://")) raw else "https://$raw"
        val parsed = Uri.parse(url)
        val scheme = parsed.scheme ?: ""
        if (scheme != "http" && scheme != "https") return
        safeLaunch(Intent(Intent.ACTION_VIEW, parsed))
    }

    private fun openMap(address: String) {
        safeLaunch(Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(address)}")))
    }

    private fun safeLaunch(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, getString(R.string.no_app_for_action), Toast.LENGTH_SHORT).show()
        }
    }

    private fun displayLogs(logs: List<InteractionLog>) {
        binding.logContainer.removeAllViews()
        if (logs.isEmpty()) {
            binding.textNoInteractions.visibility = View.VISIBLE
            return
        }

        binding.textNoInteractions.visibility = View.GONE
        val fmt = SimpleDateFormat("MMM d, yyyy", Locale.getDefault())
        val density = resources.displayMetrics.density
        val primaryColor = ContextCompat.getColor(this, R.color.m3_primary)
        val onSurfaceColor = ContextCompat.getColor(this, R.color.m3_on_surface)
        val onSurfaceVariantColor = ContextCompat.getColor(this, R.color.m3_on_surface_variant)
        val outlineColor = ContextCompat.getColor(this, R.color.m3_outline_variant)

        val selectableBg = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, selectableBg, true)

        logs.forEachIndexed { index, log ->
            val isLast = index == logs.lastIndex

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                isBaselineAligned = false
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setBackgroundResource(selectableBg.resourceId)
                setOnLongClickListener {
                    AlertDialog.Builder(this@ContactDetailActivity)
                        .setTitle(R.string.delete_interaction_title)
                        .setPositiveButton(R.string.delete) { _, _ -> viewModel.deleteLog(log) }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                    true
                }
            }

            // タイムラインインジケーター（ドット＋縦ライン）
            val timelineColumn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    (20 * density).toInt(),
                    LinearLayout.LayoutParams.MATCH_PARENT
                )
            }

            val dot = View(this).apply {
                val dotSize = (8 * density).toInt()
                layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                    topMargin = (6 * density).toInt()
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(primaryColor)
                }
            }
            timelineColumn.addView(dot)

            if (!isLast) {
                val line = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        (2 * density).toInt(),
                        0,
                        1f
                    ).apply {
                        topMargin = (4 * density).toInt()
                    }
                    setBackgroundColor(outlineColor)
                }
                timelineColumn.addView(line)
            }

            // 履歴テキスト本体
            val contentColumn = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                ).apply {
                    marginStart = (10 * density).toInt()
                    bottomMargin = if (isLast) 0 else (14 * density).toInt()
                }
            }

            val headerLine = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val typeText = TextView(this).apply {
                text = log.type
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                setTextColor(primaryColor)
            }

            val dateText = TextView(this).apply {
                text = "  •  ${fmt.format(Date(log.timestamp))}"
                textSize = 12f
                setTextColor(onSurfaceVariantColor)
            }

            headerLine.addView(typeText)
            headerLine.addView(dateText)
            contentColumn.addView(headerLine)

            if (log.note.isNotBlank()) {
                val noteText = TextView(this).apply {
                    text = log.note
                    textSize = 14f
                    setTextColor(onSurfaceColor)
                    setPadding(0, (3 * density).toInt(), 0, 0)
                }
                contentColumn.addView(noteText)
            }

            row.addView(timelineColumn)
            row.addView(contentColumn)
            binding.logContainer.addView(row)
        }
    }

    private fun showAddInteractionDialog() {
        val cardId = card?.id ?: return
        val types = resources.getStringArray(R.array.interaction_types)
        var selectedType = types[0]

        val density = resources.displayMetrics.density
        val sidePad = (24 * density).toInt()
        val topPad = (16 * density).toInt()

        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@ContactDetailActivity, android.R.layout.simple_spinner_item, types).also {
                it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) {}
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    selectedType = types[position]
                }
            }
        }
        val noteInput = EditText(this).apply {
            hint = getString(R.string.interaction_note_hint)
            maxLines = 3
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(sidePad, topPad, sidePad, 0)
            addView(spinner)
            addView(noteInput)
        }

        AlertDialog.Builder(this)
            .setTitle(getString(R.string.log_interaction_title))
            .setView(container)
            .setPositiveButton(R.string.save_contact) { _, _ ->
                viewModel.insertLog(
                    InteractionLog(cardId = cardId, type = selectedType, note = noteInput.text.toString().trim())
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openImageViewer(paths: ArrayList<String>, startIndex: Int) {
        startActivity(
            Intent(this, ImageViewerActivity::class.java)
                .putStringArrayListExtra(ImageViewerActivity.EXTRA_PATHS, paths)
                .putExtra(ImageViewerActivity.EXTRA_START_INDEX, startIndex)
        )
    }

    private fun setField(row: View, textView: TextView, value: String) {
        if (value.isNotBlank()) {
            textView.text = value
            row.visibility = View.VISIBLE
        } else {
            row.visibility = View.GONE
        }
    }

    private fun saveToPhoneContacts(card: BusinessCard) {
        val intent = Intent(ContactsContract.Intents.Insert.ACTION).apply {
            type = ContactsContract.RawContacts.CONTENT_TYPE
            putExtra(ContactsContract.Intents.Insert.NAME, card.personName)
            putExtra(ContactsContract.Intents.Insert.COMPANY, card.companyName)
            putExtra(ContactsContract.Intents.Insert.JOB_TITLE, card.jobTitle)
            if (card.phone.isNotBlank()) {
                putExtra(ContactsContract.Intents.Insert.PHONE, card.phone.lines().firstOrNull { it.isNotBlank() }.orEmpty())
                putExtra(ContactsContract.Intents.Insert.PHONE_TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_WORK)
            }
            if (card.mobile.isNotBlank()) {
                putExtra(ContactsContract.Intents.Insert.SECONDARY_PHONE, card.mobile.lines().firstOrNull { it.isNotBlank() }.orEmpty())
                putExtra(ContactsContract.Intents.Insert.SECONDARY_PHONE_TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
            }
            if (card.email.isNotBlank()) {
                putExtra(ContactsContract.Intents.Insert.EMAIL, card.email)
                putExtra(ContactsContract.Intents.Insert.EMAIL_TYPE, ContactsContract.CommonDataKinds.Email.TYPE_WORK)
            }
            if (card.address.isNotBlank()) {
                putExtra(ContactsContract.Intents.Insert.POSTAL, card.address)
                putExtra(ContactsContract.Intents.Insert.POSTAL_TYPE, ContactsContract.CommonDataKinds.StructuredPostal.TYPE_WORK)
            }
            if (card.notes.isNotBlank()) {
                putExtra(ContactsContract.Intents.Insert.NOTES, card.notes)
            }
        }
        safeLaunch(intent)
    }

    private fun shareVCard(card: BusinessCard) {
        val vcard = buildVCardText(card)
        lifecycleScope.launch {
            val file = File(cacheDir, "exports/contact.vcf")
            withContext(Dispatchers.IO) {
                file.parentFile?.mkdirs()
                file.writeText(vcard)
            }
            if (isDestroyed || isFinishing) return@launch
            val uri = FileProvider.getUriForFile(this@ContactDetailActivity, "${packageName}.fileprovider", file)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/x-vcard"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            safeLaunch(Intent.createChooser(shareIntent, getString(R.string.share_contact_via)))
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_detail, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_edit -> {
                val id = card?.id ?: return false
                startActivity(
                    Intent(this, EditContactActivity::class.java)
                        .putExtra(EditContactActivity.EXTRA_CARD_ID, id)
                )
                true
            }
            R.id.action_rescan -> {
                val c = card ?: return false
                if (c.frontImagePath.isBlank() && c.backImagePath.isBlank()) {
                    Toast.makeText(this, getString(R.string.rescan_no_images), Toast.LENGTH_LONG).show()
                    return true
                }
                AlertDialog.Builder(this)
                    .setTitle(R.string.rescan_dialog_title)
                    .setMessage(R.string.rescan_dialog_message)
                    .setPositiveButton(R.string.btn_rescan) { _, _ ->
                        startActivity(
                            Intent(this, EditContactActivity::class.java)
                                .putExtra(EditContactActivity.EXTRA_CARD_ID, c.id)
                                .putExtra(EditContactActivity.EXTRA_AUTO_RESCAN, true)
                        )
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                true
            }
            R.id.action_qr_code -> {
                card?.let { c -> lifecycleScope.launch { showQrCode(c) } }
                true
            }
            R.id.action_save_contact -> {
                card?.let { saveToPhoneContacts(it) }
                true
            }
            R.id.action_share_vcard -> {
                card?.let { shareVCard(it) }
                true
            }
            R.id.action_linkedin -> {
                card?.let { openLinkedIn(it) }
                true
            }
            R.id.action_delete -> {
                AlertDialog.Builder(this)
                    .setTitle(R.string.delete_contact)
                    .setMessage(R.string.delete_confirm)
                    .setPositiveButton(R.string.delete) { _, _ ->
                        card?.let { viewModel.delete(it) }
                        finish()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    private fun openLinkedIn(card: BusinessCard) {
        val query = listOf(card.personName, card.companyName)
            .filter { it.isNotBlank() }
            .joinToString(" ")
        if (query.isBlank()) {
            Toast.makeText(this, getString(R.string.no_name_to_search), Toast.LENGTH_SHORT).show()
            return
        }
        val uri = Uri.parse("https://www.linkedin.com/search/results/people/?keywords=${Uri.encode(query)}")
        safeLaunch(Intent(Intent.ACTION_VIEW, uri))
    }

    private suspend fun showQrCode(card: BusinessCard) {
        val vcard = buildVCardText(card)
        val bitmap = try {
            withContext(Dispatchers.Default) {
                val size = 512
                val hints = mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 1)
                val bits = QRCodeWriter().encode(vcard, BarcodeFormat.QR_CODE, size, size, hints)
                Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565).also { bmp ->
                    val pixels = IntArray(size * size) { i -> if (bits[i % size, i / size]) Color.BLACK else Color.WHITE }
                    bmp.setPixels(pixels, 0, size, 0, 0, size, size)
                }
            }
        } catch (e: Exception) {
            Toast.makeText(this, getString(R.string.qr_generate_failed), Toast.LENGTH_SHORT).show()
            return
        }

        if (isDestroyed || isFinishing) return

        val imageView = ImageView(this).apply {
            setImageBitmap(bitmap)
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            contentDescription = getString(R.string.card_image_desc)
        }

        AlertDialog.Builder(this)
            .setTitle(card.personName.ifBlank { getString(R.string.contact_details) })
            .setView(imageView)
            .setPositiveButton(R.string.share) { _, _ -> shareVCard(card) }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun buildVCardText(card: BusinessCard) = VCardUtils.buildVCardText(card)

    private fun checkAndOpenMeetingRecorder() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestRecordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            openMeetingRecorder()
        }
    }

    private fun openMeetingRecorder() {
        val id = card?.id ?: return
        startActivity(
            Intent(this, MeetingRecorderActivity::class.java)
                .putExtra(MeetingRecorderActivity.EXTRA_CARD_ID, id)
        )
    }

    private fun checkAndShowReminderPicker(card: BusinessCard) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            showReminderPicker(card)
        }
    }

    private fun showReminderPicker(card: BusinessCard) {
        val cal = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d ->
            cal.set(y, m, d)
            TimePickerDialog(this, { _, h, min ->
                cal.set(Calendar.HOUR_OF_DAY, h)
                cal.set(Calendar.MINUTE, min)
                cal.set(Calendar.SECOND, 0)
                scheduleReminder(card, cal.timeInMillis)
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    private fun scheduleReminder(card: BusinessCard, triggerMs: Long) {
        val intent = Intent(this, ReminderReceiver::class.java).apply {
            putExtra(ReminderReceiver.EXTRA_CARD_NAME, card.personName)
            putExtra(ReminderReceiver.EXTRA_CARD_ID, card.id)
        }
        val pending = PendingIntent.getBroadcast(
            this, (card.id and 0x7FFFFFFF).toInt(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val alarmManager = getSystemService(AlarmManager::class.java)
        val exactGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
        if (exactGranted) {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
        } else {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
        }
        val msg = if (exactGranted) R.string.reminder_set else R.string.reminder_set_inexact
        Toast.makeText(this, getString(msg), Toast.LENGTH_LONG).show()
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }

    companion object {
        const val EXTRA_CARD_ID = "extra_card_id"
    }
}
