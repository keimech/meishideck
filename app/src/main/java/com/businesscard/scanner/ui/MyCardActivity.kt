package com.businesscard.scanner.ui

import android.app.PendingIntent
import android.content.Intent
import android.nfc.NdefMessage
import android.nfc.NdefRecord
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.nfc.tech.NdefFormatable
import android.os.Build
import android.os.Bundle
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.businesscard.scanner.R
import com.businesscard.scanner.data.BusinessCard
import com.businesscard.scanner.databinding.ActivityMyCardBinding
import com.businesscard.scanner.util.ContactIntentUtils
import com.businesscard.scanner.util.QrCodeUtils
import com.businesscard.scanner.util.VCardUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MyCardActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMyCardBinding

    private val prefs by lazy { getSharedPreferences("my_card", MODE_PRIVATE) }

    private var nfcAdapter: NfcAdapter? = null
    @Volatile private var nfcWritePending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMyCardBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.my_card_title)

        nfcAdapter = NfcAdapter.getDefaultAdapter(this)

        loadFromPrefs()

        binding.btnSave.setOnClickListener {
            saveToPrefs()
            Toast.makeText(this, getString(R.string.my_card_saved), Toast.LENGTH_SHORT).show()
        }
        binding.btnShowQr.setOnClickListener { saveToPrefs(); lifecycleScope.launch { showQrCode() } }
        binding.btnShare.setOnClickListener { saveToPrefs(); shareVCard() }
        binding.btnSaveToContacts.setOnClickListener { saveToPrefs(); saveToContacts() }
        binding.btnNfcShare.setOnClickListener { saveToPrefs(); startNfcWrite() }
    }

    override fun onResume() {
        super.onResume()
        if (nfcWritePending) enableNfcForegroundDispatch()
    }

    override fun onPause() {
        super.onPause()
        nfcAdapter?.disableForegroundDispatch(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (!nfcWritePending) return
        val action = intent.action ?: return
        if (action != NfcAdapter.ACTION_TAG_DISCOVERED &&
            action != NfcAdapter.ACTION_NDEF_DISCOVERED &&
            action != NfcAdapter.ACTION_TECH_DISCOVERED) return
        val tag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG, Tag::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(NfcAdapter.EXTRA_TAG)
        } ?: return
        writeVCardToTag(tag)
    }

    private fun startNfcWrite() {
        val adapter = nfcAdapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, getString(R.string.nfc_unavailable), Toast.LENGTH_SHORT).show()
            return
        }
        if (binding.editName.text.toString().trim().isBlank()) {
            Toast.makeText(this, getString(R.string.my_card_name_required), Toast.LENGTH_SHORT).show()
            return
        }
        nfcWritePending = true
        Toast.makeText(this, getString(R.string.nfc_hold_to_tag), Toast.LENGTH_LONG).show()
        enableNfcForegroundDispatch()
    }

    private fun enableNfcForegroundDispatch() {
        val adapter = nfcAdapter ?: return
        val intent = Intent(this, javaClass).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        adapter.enableForegroundDispatch(this, pending, null, null)
    }

    private fun writeVCardToTag(tag: Tag) {
        val vcard = buildVCard()
        val record = NdefRecord.createMime("text/x-vcard", vcard.toByteArray(Charsets.UTF_8))
        val message = NdefMessage(record)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val ndef = Ndef.get(tag)
                if (ndef != null) {
                    ndef.connect()
                    try {
                        if (!ndef.isWritable) throw Exception(getString(R.string.nfc_error_read_only))
                        if (ndef.maxSize < message.byteArrayLength) throw Exception(getString(R.string.nfc_error_too_small))
                        ndef.writeNdefMessage(message)
                    } finally {
                        ndef.close()
                    }
                } else {
                    val formatable = NdefFormatable.get(tag)
                        ?: throw Exception(getString(R.string.nfc_error_not_ndef))
                    formatable.connect()
                    try {
                        formatable.format(message)
                    } finally {
                        formatable.close()
                    }
                }
                withContext(Dispatchers.Main) {
                    nfcWritePending = false
                    Toast.makeText(this@MyCardActivity, getString(R.string.nfc_write_success), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    nfcWritePending = false
                    Toast.makeText(this@MyCardActivity, getString(R.string.nfc_write_failed, e.message), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun buildCurrentCard(): BusinessCard = BusinessCard(
        personName = binding.editName.text.toString().trim(),
        companyName = binding.editCompany.text.toString().trim(),
        jobTitle = binding.editTitle.text.toString().trim(),
        phone = binding.editPhone.text.toString().trim(),
        mobile = binding.editMobile.text.toString().trim(),
        email = binding.editEmail.text.toString().trim(),
        website = binding.editWebsite.text.toString().trim()
    )

    private fun saveToContacts() {
        val card = buildCurrentCard()
        if (card.personName.isBlank()) {
            Toast.makeText(this, getString(R.string.my_card_name_required), Toast.LENGTH_SHORT).show()
            return
        }
        ContactIntentUtils.startActivitySafely(this, ContactIntentUtils.buildInsertContactIntent(card)) {
            Toast.makeText(this, getString(R.string.no_app_for_action), Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadFromPrefs() {
        binding.editName.setText(prefs.getString("name", ""))
        binding.editCompany.setText(prefs.getString("company", ""))
        binding.editTitle.setText(prefs.getString("title", ""))
        binding.editPhone.setText(prefs.getString("phone", ""))
        binding.editMobile.setText(prefs.getString("mobile", ""))
        binding.editEmail.setText(prefs.getString("email", ""))
        binding.editWebsite.setText(prefs.getString("website", ""))
    }

    private fun saveToPrefs() {
        prefs.edit()
            .putString("name", binding.editName.text.toString().trim())
            .putString("company", binding.editCompany.text.toString().trim())
            .putString("title", binding.editTitle.text.toString().trim())
            .putString("phone", binding.editPhone.text.toString().trim())
            .putString("mobile", binding.editMobile.text.toString().trim())
            .putString("email", binding.editEmail.text.toString().trim())
            .putString("website", binding.editWebsite.text.toString().trim())
            .apply()
    }

    private fun buildVCard(): String = VCardUtils.buildVCardText(buildCurrentCard())

    private suspend fun showQrCode() {
        val name = binding.editName.text.toString().trim()
        if (name.isBlank()) {
            Toast.makeText(this, getString(R.string.my_card_name_required), Toast.LENGTH_SHORT).show()
            return
        }
        val bitmap = try {
            QrCodeUtils.generateQrBitmap(buildVCard())
        } catch (_: Exception) {
            Toast.makeText(this, getString(R.string.qr_generate_failed), Toast.LENGTH_SHORT).show()
            return
        }

        if (isDestroyed || isFinishing) return

        val imageView = ImageView(this).apply {
            setImageBitmap(bitmap)
            val pad = (16 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            contentDescription = getString(R.string.my_card_qr_desc)
        }

        AlertDialog.Builder(this)
            .setTitle(name)
            .setView(imageView)
            .setPositiveButton(R.string.share) { _, _ -> shareVCard() }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun shareVCard() {
        val name = binding.editName.text.toString().trim()
        if (name.isBlank()) {
            Toast.makeText(this, getString(R.string.my_card_name_required), Toast.LENGTH_SHORT).show()
            return
        }
        val vcard = buildVCard()
        lifecycleScope.launch {
            val chooser = ContactIntentUtils.createVCardShareIntent(
                context = this@MyCardActivity,
                vcardText = vcard,
                fileName = "my_card.vcf",
                chooserTitle = getString(R.string.my_card_share_chooser)
            )
            if (isDestroyed || isFinishing) return@launch
            ContactIntentUtils.startActivitySafely(this@MyCardActivity, chooser) {
                Toast.makeText(this@MyCardActivity, getString(R.string.no_app_for_share), Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        onBackPressedDispatcher.onBackPressed()
        return true
    }
}
