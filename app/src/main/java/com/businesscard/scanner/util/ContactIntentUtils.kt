package com.businesscard.scanner.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract
import androidx.core.content.FileProvider
import com.businesscard.scanner.data.BusinessCard
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 端末の連絡先登録および vCard 共有インテント生成を共通化するユーティリティ。
 */
object ContactIntentUtils {

    /**
     * [BusinessCard] から Android 連絡先アプリの登録画面を起動するための Intent を生成する。
     */
    fun buildInsertContactIntent(card: BusinessCard): Intent =
        Intent(ContactsContract.Intents.Insert.ACTION).apply {
            type = ContactsContract.RawContacts.CONTENT_TYPE
            putExtra(ContactsContract.Intents.Insert.NAME, card.personName)
            putExtra(ContactsContract.Intents.Insert.COMPANY, card.companyName)
            putExtra(ContactsContract.Intents.Insert.JOB_TITLE, card.jobTitle)
            if (card.phone.isNotBlank()) {
                val primaryPhone = card.phone.lines().firstOrNull { it.isNotBlank() }.orEmpty()
                putExtra(ContactsContract.Intents.Insert.PHONE, primaryPhone)
                putExtra(
                    ContactsContract.Intents.Insert.PHONE_TYPE,
                    ContactsContract.CommonDataKinds.Phone.TYPE_WORK
                )
            }
            if (card.mobile.isNotBlank()) {
                val primaryMobile = card.mobile.lines().firstOrNull { it.isNotBlank() }.orEmpty()
                putExtra(ContactsContract.Intents.Insert.SECONDARY_PHONE, primaryMobile)
                putExtra(
                    ContactsContract.Intents.Insert.SECONDARY_PHONE_TYPE,
                    ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                )
            }
            if (card.email.isNotBlank()) {
                putExtra(ContactsContract.Intents.Insert.EMAIL, card.email)
                putExtra(
                    ContactsContract.Intents.Insert.EMAIL_TYPE,
                    ContactsContract.CommonDataKinds.Email.TYPE_WORK
                )
            }
            if (card.address.isNotBlank()) {
                putExtra(ContactsContract.Intents.Insert.POSTAL, card.address)
                putExtra(
                    ContactsContract.Intents.Insert.POSTAL_TYPE,
                    ContactsContract.CommonDataKinds.StructuredPostal.TYPE_WORK
                )
            }
            if (card.notes.isNotBlank()) {
                putExtra(ContactsContract.Intents.Insert.NOTES, card.notes)
            }
        }

    /**
     * vCard 文字列をキャッシュ領域に書き出し、共有チューザー用 Intent を生成する。
     */
    suspend fun createVCardShareIntent(
        context: Context,
        vcardText: String,
        fileName: String,
        chooserTitle: String
    ): Intent {
        val file = File(context.cacheDir, "exports/$fileName")
        withContext(Dispatchers.IO) {
            file.parentFile?.mkdirs()
            file.writeText(vcardText)
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/x-vcard"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(shareIntent, chooserTitle)
    }

    /**
     * ActivityNotFoundException を安全に捕捉して Intent を起動する。
     */
    fun startActivitySafely(context: Context, intent: Intent, onUnavailable: () -> Unit) {
        try {
            context.startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            onUnavailable()
        }
    }
}
