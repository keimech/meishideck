package com.businesscard.scanner.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.room.withTransaction
import com.businesscard.scanner.R
import com.businesscard.scanner.data.AppDatabase
import com.businesscard.scanner.data.BusinessCard
import com.businesscard.scanner.data.InteractionLog
import com.businesscard.scanner.data.VCardParser
import com.businesscard.scanner.ui.BusinessCardViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * バックアップ（ZIP v3）・復元（ZIP / 旧形式 JSON）・vCard / CSV の
 * インポートおよびエクスポート処理を集約するユーティリティ。
 */
object BackupManager {

    /**
     * バックアップ JSON スキーマバージョン。
     * より新しいバージョンで作られたバックアップの誤復元を防ぐため、
     * 復元時に上位バージョンを拒否する。
     */
    const val BACKUP_VERSION = 3

    private const val MAX_IMAGE_TOTAL_BYTES = 2L * 1024 * 1024 * 1024 // 2 GB
    private const val MAX_BACKUP_JSON_BYTES = 50 * 1024 * 1024        // 50 MB
    private const val MAX_LEGACY_JSON_BYTES = 10 * 1024 * 1024        // 10 MB
    private const val MAX_IMPORT_FILE_BYTES = 5 * 1024 * 1024         // 5 MB

    data class BackupZipResult(
        val file: File,
        val dateStamp: String
    )

    sealed class CsvImportResult {
        data class Imported(val count: Int) : CsvImportResult()
        data object NoColumns : CsvImportResult()
    }

    /**
     * 全連絡先・対応履歴・カード画像を含む ZIP v3 バックアップを生成する。
     */
    suspend fun createBackupZip(
        context: Context,
        cards: List<BusinessCard>,
        logs: List<InteractionLog>
    ): BackupZipResult = withContext(Dispatchers.IO) {
        val logsByCard = logs.groupBy { it.cardId }
        // ファイル名と JSON 内 exportDate が必ず一致するよう現在時刻を一度だけ取得する
        val now = Date()
        val dateStamp = SimpleDateFormat("yyyyMMdd", Locale.getDefault()).format(now)
        val zipFile = File(context.cacheDir, "exports/bizcard_backup_$dateStamp.zip")
        zipFile.parentFile?.mkdirs()

        ZipOutputStream(zipFile.outputStream().buffered()).use { zos ->
            // 画像パス -> ZIP 内の重複しない相対パスへマッピング
            val imageEntries = mutableMapOf<String, String>()
            val usedEntryNames = mutableSetOf<String>()
            cards.forEach { card ->
                for (imgPath in listOf(card.frontImagePath, card.backImagePath)) {
                    if (imgPath.isNotBlank() && imgPath !in imageEntries) {
                        val imgFile = File(imgPath)
                        if (imgFile.exists()) {
                            var entryName = "images/${imgFile.name}"
                            var suffix = 0
                            while (entryName in usedEntryNames) {
                                suffix++
                                entryName = "images/${imgFile.nameWithoutExtension}_$suffix.${imgFile.extension}"
                            }
                            usedEntryNames.add(entryName)
                            imageEntries[imgPath] = entryName
                            zos.putNextEntry(ZipEntry(entryName))
                            imgFile.inputStream().use { it.copyTo(zos) }
                            zos.closeEntry()
                        }
                    }
                }
            }

            // 相対画像パスを埋め込んだ backup.json を書き出す
            val json = JSONObject().apply {
                put("version", BACKUP_VERSION)
                put("exportDate", SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(now))
                put("contacts", JSONArray().also { arr ->
                    cards.forEach { card ->
                        arr.put(JSONObject().apply {
                            put("personName", card.personName)
                            put("phoneticName", card.phoneticName)
                            put("companyName", card.companyName)
                            put("jobTitle", card.jobTitle)
                            put("phone", card.phone)
                            put("mobile", card.mobile)
                            put("email", card.email)
                            put("website", card.website)
                            put("address", card.address)
                            put("notes", card.notes)
                            put("tags", card.tags)
                            put("rawTextFront", card.rawTextFront)
                            put("rawTextBack", card.rawTextBack)
                            put("frontImagePath", imageEntries[card.frontImagePath] ?: "")
                            put("backImagePath", imageEntries[card.backImagePath] ?: "")
                            put("createdAt", card.createdAt)
                            put("interactionLogs", JSONArray().also { logsArr ->
                                logsByCard[card.id].orEmpty().forEach { log ->
                                    logsArr.put(JSONObject().apply {
                                        put("timestamp", log.timestamp)
                                        put("type", log.type)
                                        put("note", log.note)
                                    })
                                }
                            })
                        })
                    }
                })
            }.toString(2)

            zos.putNextEntry(ZipEntry("backup.json"))
            zos.write(json.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        BackupZipResult(zipFile, dateStamp)
    }

    /**
     * ZIP バックアップまたは旧形式 JSON バックアップから連絡先を復元する。
     * トランザクション内で一括登録し、失敗時は新規作成された画像ファイルを削除する。
     */
    suspend fun restoreFromUri(
        context: Context,
        uri: Uri,
        viewModel: BusinessCardViewModel
    ): Int = withContext(Dispatchers.IO) {
        // 単一読み込み SAF URI にも対応するためストリームを1回だけ開き mark/reset で形式判定する
        val stream = context.contentResolver.openInputStream(uri)?.buffered()
            ?: throw Exception(context.getString(R.string.backup_error_open))
        stream.use { s ->
            s.mark(2)
            val b0 = s.read()
            val b1 = s.read()
            val isZip = b0 == 0x50 && b1 == 0x4B
            s.reset()
            if (isZip) {
                restoreFromZip(context, s, viewModel)
            } else {
                restoreFromLegacyJson(context, s, viewModel)
            }
        }
    }

    private suspend fun restoreFromZip(
        context: Context,
        stream: InputStream,
        viewModel: BusinessCardViewModel
    ): Int {
        val imageEntryToPath = mutableMapOf<String, String>()
        var jsonBytes: ByteArray? = null
        val filesDir = context.filesDir
        val filesCanonical = filesDir.canonicalPath + File.separator
        var totalImageBytes = 0L

        val createdFiles = mutableListOf<File>()
        var committed = false
        try {
            // 外側の stream.use{} と二重クローズになるのを防ぐため close を無効化するラッパーを使用
            ZipInputStream(object : FilterInputStream(stream) {
                override fun close() {}
            }).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        when {
                            entry.name.startsWith("images/") -> {
                                val imageName = entry.name.removePrefix("images/")
                                val original = File(filesDir, imageName)
                                // パストラバーサル防止および既存画像の上書き防止
                                if (original.canonicalPath.startsWith(filesCanonical)) {
                                    val dest = File.createTempFile("restore_", ".img", filesDir)
                                    createdFiles.add(dest)
                                    dest.parentFile?.mkdirs()
                                    dest.outputStream().use { out ->
                                        val buf = ByteArray(8192)
                                        var n: Int
                                        while (zis.read(buf).also { n = it } != -1) {
                                            totalImageBytes += n
                                            if (totalImageBytes > MAX_IMAGE_TOTAL_BYTES) {
                                                throw Exception(context.getString(R.string.backup_error_images_limit))
                                            }
                                            out.write(buf, 0, n)
                                        }
                                    }
                                    imageEntryToPath[entry.name] = dest.absolutePath
                                }
                            }
                            entry.name == "backup.json" -> {
                                jsonBytes = zis.readBytesWithLimit(MAX_BACKUP_JSON_BYTES)
                                    ?: throw Exception(context.getString(R.string.backup_error_json_limit))
                            }
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            val text = jsonBytes?.toString(Charsets.UTF_8)
                ?: throw Exception(context.getString(R.string.backup_error_json_missing))
            val count = AppDatabase.getDatabase(context.applicationContext).withTransaction {
                parseAndInsertCards(context, text, imageEntryToPath, viewModel)
            }
            committed = true
            // 重複スキップ等で参照されなかった一時画像ファイルを掃除する
            val referenced = viewModel.getAllCardsList()
                .flatMap { listOf(it.frontImagePath, it.backImagePath) }
                .toSet()
            createdFiles.filter { it.absolutePath !in referenced }.forEach { it.delete() }
            return count
        } finally {
            if (!committed) {
                createdFiles.forEach { it.delete() }
            }
        }
    }

    private suspend fun restoreFromLegacyJson(
        context: Context,
        stream: InputStream,
        viewModel: BusinessCardViewModel
    ): Int {
        val bytes = stream.readBytesWithLimit(MAX_LEGACY_JSON_BYTES)
            ?: throw Exception(context.getString(R.string.backup_error_read_10mb))
        return AppDatabase.getDatabase(context.applicationContext).withTransaction {
            parseAndInsertCards(context, bytes.toString(Charsets.UTF_8), emptyMap(), viewModel)
        }
    }

    private suspend fun parseAndInsertCards(
        context: Context,
        jsonText: String,
        imageEntryToPath: Map<String, String>,
        viewModel: BusinessCardViewModel
    ): Int {
        val root = JSONObject(jsonText)
        val version = if (root.has("version")) root.getInt("version") else 1
        if (version > BACKUP_VERSION) {
            throw Exception(context.getString(R.string.backup_error_newer_version, version))
        }
        val arr = root.getJSONArray("contacts")

        // 重複判定用セットを事前構築しループ内の Room 往復を削減する
        val existing = viewModel.getAllCardsList()
        val exactKeys = existing
            .map { "${it.personName.trim().lowercase()}|${it.email.trim().lowercase()}" }
            .toHashSet()
        val existingNames = existing
            .mapTo(HashSet()) { it.personName.trim().lowercase() }
            .also { it.remove("") }
        val existingEmails = existing
            .mapTo(HashSet()) { it.email.trim().lowercase() }
            .also { it.remove("") }

        var count = 0
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            fun str(key: String) = o.optString(key, "")
            fun long(key: String) = if (o.has(key)) o.getLong(key) else System.currentTimeMillis()
            val frontRel = str("frontImagePath")
            val backRel = str("backImagePath")
            val card = BusinessCard(
                personName = str("personName"),
                phoneticName = str("phoneticName"),
                companyName = str("companyName"),
                jobTitle = str("jobTitle"),
                phone = str("phone"),
                mobile = str("mobile"),
                email = str("email"),
                website = str("website"),
                address = str("address"),
                notes = str("notes"),
                tags = str("tags"),
                rawTextFront = str("rawTextFront"),
                rawTextBack = str("rawTextBack"),
                frontImagePath = imageEntryToPath[frontRel] ?: "",
                backImagePath = imageEntryToPath[backRel] ?: "",
                createdAt = long("createdAt")
            )
            val nameL = card.personName.trim().lowercase()
            val emailL = card.email.trim().lowercase()
            // 氏名・メール両方がある場合は AND 一致、片方のみなら単一項目一致で重複判定（両方空は常に新規扱い）
            val isDup = when {
                nameL.isNotEmpty() && emailL.isNotEmpty() -> "$nameL|$emailL" in exactKeys
                else -> (nameL.isNotEmpty() && nameL in existingNames) ||
                    (emailL.isNotEmpty() && emailL in existingEmails)
            }
            if (!isDup) {
                val cardId = viewModel.insertNow(card)
                check(cardId > 0) { "Unable to restore contact" }
                val logs = o.optJSONArray("interactionLogs")
                if (logs != null) {
                    for (logIndex in 0 until logs.length()) {
                        val log = logs.getJSONObject(logIndex)
                        viewModel.insertLogNow(
                            InteractionLog(
                                cardId = cardId,
                                timestamp = log.getLong("timestamp"),
                                type = log.getString("type"),
                                note = log.optString("note", "")
                            )
                        )
                    }
                }
                count++
                exactKeys.add("$nameL|$emailL")
                if (nameL.isNotEmpty()) existingNames.add(nameL)
                if (emailL.isNotEmpty()) existingEmails.add(emailL)
            }
        }
        return count
    }

    /**
     * vCard (.vcf) ファイルから重複を除いて連絡先をインポートする。
     */
    suspend fun importVCard(
        context: Context,
        uri: Uri,
        viewModel: BusinessCardViewModel
    ): Int {
        val bytes = withContext(Dispatchers.IO) {
            context.contentResolver.openInputStream(uri)?.use {
                it.readBytesWithLimit(MAX_IMPORT_FILE_BYTES)
            }
        } ?: throw Exception(context.getString(R.string.backup_error_read_5mb))

        val text = bytes.toString(Charsets.UTF_8)
        val parsed = withContext(Dispatchers.Default) { VCardParser.parse(text) }
        var imported = 0
        for (card in parsed) {
            val dup = viewModel.findExactDuplicate(card.personName, card.email)
                ?: if (card.personName.isBlank() || card.email.isBlank()) {
                    viewModel.findDuplicate(card.personName, card.email)
                } else {
                    null
                }
            if (dup == null) {
                viewModel.insertNow(card)
                imported++
            }
        }
        return imported
    }

    /**
     * CSV ファイルから重複を除いて連絡先をインポートする。
     */
    suspend fun importCsv(
        context: Context,
        uri: Uri,
        viewModel: BusinessCardViewModel
    ): CsvImportResult {
        val text = withContext(Dispatchers.IO) {
            context.contentResolver.openInputStream(uri)?.use {
                it.readBytesWithLimit(MAX_IMPORT_FILE_BYTES)
            } ?: throw Exception(context.getString(R.string.backup_error_read_5mb))
        }.toString(Charsets.UTF_8)

        val csvRows = CsvUtils.parseCsvRows(text)
        if (csvRows.isEmpty()) throw Exception(context.getString(R.string.backup_error_empty_file))

        val headers = csvRows[0]
        val colMap = CsvUtils.mapCsvHeaders(headers)
        if (colMap.isEmpty()) return CsvImportResult.NoColumns

        fun cell(row: List<String>, key: String) = colMap[key]?.let { row.getOrNull(it)?.trim() }.orEmpty()

        var imported = 0
        for (i in 1 until csvRows.size) {
            val row = csvRows[i]
            if (row.all { it.isBlank() }) continue

            val firstName = cell(row, "firstName")
            val lastName = cell(row, "lastName")
            val fullName = cell(row, "fullName")
            val name = when {
                fullName.isNotBlank() -> fullName
                firstName.isNotBlank() || lastName.isNotBlank() ->
                    listOf(firstName, lastName).filter { it.isNotBlank() }.joinToString(" ")
                else -> ""
            }
            val email = cell(row, "email")

            val card = BusinessCard(
                personName = name,
                companyName = cell(row, "company"),
                jobTitle = cell(row, "jobTitle"),
                phone = cell(row, "phone"),
                mobile = cell(row, "mobile"),
                email = email,
                website = cell(row, "website"),
                address = cell(row, "address"),
                notes = cell(row, "notes"),
                tags = cell(row, "tags")
            )

            val dup = viewModel.findExactDuplicate(name, email)
                ?: if (name.isBlank() || email.isBlank()) {
                    viewModel.findDuplicate(name, email)
                } else {
                    null
                }
            if (dup == null) {
                viewModel.insertNow(card)
                imported++
            }
        }
        return CsvImportResult.Imported(imported)
    }

    /**
     * 指定された連絡先リストをキャッシュディレクトリに CSV ファイルとして書き出す。
     */
    suspend fun createCsvFile(context: Context, cards: List<BusinessCard>): File =
        withContext(Dispatchers.IO) {
            val file = File(context.cacheDir, "exports/contacts_export.csv")
            file.parentFile?.mkdirs()
            file.writeText(CsvUtils.buildCsv(cards))
            file
        }

    /**
     * FileProvider 経由でエクスポート・バックアップファイルを他アプリへ共有する。
     */
    fun shareFile(
        context: Context,
        file: File,
        mimeType: String,
        subject: String,
        chooserTitle: String
    ) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, subject)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            context.startActivity(Intent.createChooser(intent, chooserTitle))
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, context.getString(R.string.no_app_for_action), Toast.LENGTH_SHORT).show()
        }
    }

    // 上限バイト数を超えてメモリ確保しない安全読み込みヘルパー
    private fun InputStream.readBytesWithLimit(limit: Int): ByteArray? {
        val buf = ByteArrayOutputStream()
        val tmp = ByteArray(8192)
        var totalRead = 0
        var n: Int
        while (read(tmp).also { n = it } != -1) {
            totalRead += n
            if (totalRead > limit) return null
            buf.write(tmp, 0, n)
        }
        return buf.toByteArray()
    }
}
