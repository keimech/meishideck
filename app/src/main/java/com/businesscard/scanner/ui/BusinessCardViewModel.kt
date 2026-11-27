package com.businesscard.scanner.ui

import android.app.Application
import androidx.lifecycle.*
import androidx.lifecycle.MediatorLiveData
import com.businesscard.scanner.data.AppDatabase
import com.businesscard.scanner.data.BusinessCard
import com.businesscard.scanner.data.BusinessCardRepository
import com.businesscard.scanner.data.InteractionLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

enum class SortOrder { NAME_ASC, COMPANY_ASC, DATE_NEWEST, DATE_OLDEST }

class BusinessCardViewModel(application: Application) : AndroidViewModel(application) {

    private val db = AppDatabase.getDatabase(application)
    private val repository: BusinessCardRepository =
        BusinessCardRepository(db.businessCardDao(), db.interactionLogDao())

    val allCards: LiveData<List<BusinessCard>> = repository.allCards

    val duplicateIds: LiveData<Set<Long>> = MediatorLiveData<Set<Long>>().also { mediator ->
        mediator.addSource(allCards) { cards ->
            val ids = mutableSetOf<Long>()
            cards.filter { it.personName.isNotBlank() }
                .groupBy { it.personName.trim().lowercase() }
                .values.filter { it.size > 1 }
                .forEach { group -> group.forEach { ids.add(it.id) } }
            cards.filter { it.email.isNotBlank() }
                .groupBy { it.email.trim().lowercase() }
                .values.filter { it.size > 1 }
                .forEach { group -> group.forEach { ids.add(it.id) } }
            mediator.value = ids
        }
    }

    private val _searchQuery = MutableLiveData<String>("")
    private val _tagFilter   = MutableLiveData<String>("")
    private val _sortOrder   = MutableLiveData<SortOrder>(SortOrder.NAME_ASC)

    val displayCards: LiveData<List<BusinessCard>> = MediatorLiveData<List<BusinessCard>>().also { mediator ->
        var currentSource: LiveData<List<BusinessCard>>? = null
        fun sorted(list: List<BusinessCard>): List<BusinessCard> = when (_sortOrder.value) {
            SortOrder.COMPANY_ASC  -> list.sortedBy { it.companyName.lowercase() }
            SortOrder.DATE_NEWEST  -> list.sortedByDescending { it.createdAt }
            SortOrder.DATE_OLDEST  -> list.sortedBy { it.createdAt }
            else                   -> list.sortedBy { it.personName.lowercase() }
        }
        fun refresh() {
            val query = _searchQuery.value.orEmpty()
            val tag   = _tagFilter.value.orEmpty()
            val source = when {
                tag.isNotBlank()   -> repository.getCardsByTag(escapeLike(tag))
                query.isNotBlank() -> repository.search(escapeLike(query))
                else               -> repository.allCards
            }
            if (currentSource != source) {
                currentSource?.let { mediator.removeSource(it) }
                currentSource = source
                mediator.addSource(source) { mediator.value = sorted(it) }
            } else {
                mediator.value = sorted(mediator.value ?: emptyList())
            }
        }
        mediator.addSource(_searchQuery) { refresh() }
        mediator.addSource(_tagFilter)   { refresh() }
        mediator.addSource(_sortOrder)   { refresh() }
    }

    // Escapes SQL LIKE wildcard characters so a literal '%' or '_' typed by the user
    // doesn't get interpreted as a wildcard (paired with ESCAPE '\' in BusinessCardDao.search).
    private fun escapeLike(s: String) = s
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_")

    fun setSearchQuery(query: String) { _searchQuery.value = query }
    fun setTagFilter(tag: String)     { _tagFilter.value = tag }
    fun getTagFilter(): String        = _tagFilter.value.orEmpty()
    fun setSortOrder(order: SortOrder) { _sortOrder.value = order }
    fun getSortOrder(): SortOrder = _sortOrder.value ?: SortOrder.NAME_ASC

    suspend fun getAllTags(): List<String> =
        com.businesscard.scanner.util.TagUtils.parseAllSorted(repository.getAllTagStrings())

    fun insert(card: BusinessCard, onResult: (Long) -> Unit = {}) = viewModelScope.launch {
        val id = repository.insert(card)
        onResult(id)
    }

    suspend fun insertNow(card: BusinessCard): Long = repository.insert(card)

    fun update(card: BusinessCard) = viewModelScope.launch { repository.update(card) }
    suspend fun updateNow(card: BusinessCard) = repository.update(card)

    fun delete(card: BusinessCard) = viewModelScope.launch { deleteNow(card) }
    suspend fun deleteNow(card: BusinessCard) {
        repository.delete(card)
        deleteImageFiles(card.frontImagePath, card.backImagePath)
    }

    // toDelete's image paths may be the very files `updated` now points to (when the
    // surviving card had no image of its own and reused the merged-away card's path),
    // so only delete files that aren't still referenced by the merged result.
    suspend fun mergeNow(updated: BusinessCard, toDelete: BusinessCard) {
        repository.mergeCards(updated, toDelete)
        withContext(Dispatchers.IO) {
            if (toDelete.frontImagePath.isNotBlank() && toDelete.frontImagePath != updated.frontImagePath) {
                File(toDelete.frontImagePath).delete()
            }
            if (toDelete.backImagePath.isNotBlank() && toDelete.backImagePath != updated.backImagePath) {
                File(toDelete.backImagePath).delete()
            }
        }
    }

    private suspend fun deleteImageFiles(frontImagePath: String, backImagePath: String) = withContext(Dispatchers.IO) {
        if (frontImagePath.isNotBlank()) File(frontImagePath).delete()
        if (backImagePath.isNotBlank()) File(backImagePath).delete()
    }

    suspend fun getAllCardsList() = repository.getAllCardsList()

    suspend fun getCardById(id: Long): BusinessCard? = repository.getCardById(id)

    suspend fun findDuplicate(name: String, email: String) = repository.findDuplicate(name, email)

    suspend fun findExactDuplicate(name: String, email: String) = repository.findExactDuplicate(name, email)

    fun getLogsForCard(cardId: Long) = repository.getLogsForCard(cardId)

    suspend fun getAllLogs() = repository.getAllLogs()
    suspend fun insertLogNow(log: InteractionLog) = repository.insertLog(log)


    fun insertLog(log: InteractionLog) = viewModelScope.launch { repository.insertLog(log) }

    fun deleteLog(log: InteractionLog) = viewModelScope.launch { repository.deleteLog(log) }

    data class RescanOutcome(
        val card: BusinessCard,
        val usedCloud: Boolean
    )

    data class BatchReparseSummary(
        val updatedCount: Int,
        val cloudSuccessCount: Int,
        val localFallbackCount: Int
    )

    enum class ReparseMode {
        LOW_ACCURACY,
        CLOUD_UNPARSED,
        ALL_FORCE
    }

    data class ReparseTargetCounts(
        val lowAccuracyCount: Int,
        val cloudUnparsedCount: Int,
        val allWithImagesCount: Int
    )

    private fun hasExistingImage(card: BusinessCard): Boolean {
        val frontOk = card.frontImagePath.isNotBlank() && File(card.frontImagePath).exists()
        val backOk = card.backImagePath.isNotBlank() && File(card.backImagePath).exists()
        return frontOk || backOk
    }

    private fun isLowAccuracyCard(card: BusinessCard): Boolean {
        val missingName = card.personName.isBlank()
        val missingFurigana = card.phoneticName.isBlank()
        val missingCompany = card.companyName.isBlank()
        val missingContact = card.phone.isBlank() && card.mobile.isBlank() && card.email.isBlank()
        return missingName || missingFurigana || missingCompany || missingContact
    }

    suspend fun countReparseTargets(excludeCloudParsedForLowAccuracy: Boolean = false): ReparseTargetCounts =
        withContext(Dispatchers.IO) {
            val withImages = repository.getAllCardsList().filter { hasExistingImage(it) }
            val unparsed = withImages.filter { !com.businesscard.scanner.util.TagUtils.isCloudParsed(it.tags) }
            val lowAccSource = if (excludeCloudParsedForLowAccuracy) unparsed else withImages
            ReparseTargetCounts(
                lowAccuracyCount = lowAccSource.count { isLowAccuracyCard(it) },
                cloudUnparsedCount = unparsed.size,
                allWithImagesCount = withImages.size
            )
        }

    suspend fun rescanCardWithDetails(
        context: android.content.Context,
        card: BusinessCard,
        ocrHelper: com.businesscard.scanner.ocr.OcrHelper,
        geminiParser: com.businesscard.scanner.ocr.GeminiContactParser,
        localFallbackMutex: Mutex? = null
    ): RescanOutcome? = withContext(Dispatchers.IO) {
        if (!hasExistingImage(card)) return@withContext null

        val validFrontPath = card.frontImagePath.takeIf { it.isNotBlank() && File(it).exists() }.orEmpty()
        val validBackPath = card.backImagePath.takeIf { it.isNotBlank() && File(it).exists() }.orEmpty()

        // 1. クラウド Gemini API 有効時は、先に重い 4 言語ローカル OCR を回さず画像を直接送信して高速化
        val cloudParsed = com.businesscard.scanner.ocr.GeminiCloudClient.parseCardImages(
            context = context,
            ocrHelper = ocrHelper,
            frontImagePath = validFrontPath,
            backImagePath = validBackPath,
            frontOcrHint = card.rawTextFront,
            backOcrHint = card.rawTextBack
        )

        if (cloudParsed != null) {
            val localRule = if (card.rawTextFront.isNotBlank() || card.rawTextBack.isNotBlank()) {
                com.businesscard.scanner.ocr.TextParser.parse(card.rawTextFront, card.rawTextBack)
            } else {
                com.businesscard.scanner.ocr.TextParser.ParsedContact()
            }
            val parsed = com.businesscard.scanner.ocr.TextParser.mergeWithCloudResult(cloudParsed, localRule)
            val updated = card.copy(
                personName   = parsed.personName.ifBlank { card.personName },
                // クラウドで氏名が認識できた場合はクラウド生成のふりがなを採用し、過去の誤ふりがなを引き継がない
                phoneticName = if (parsed.personName.isNotBlank()) parsed.phoneticName else card.phoneticName,
                companyName  = parsed.companyName.ifBlank { card.companyName },
                jobTitle     = parsed.jobTitle.ifBlank { card.jobTitle },
                phone        = parsed.phone.ifBlank { card.phone },
                mobile       = parsed.mobile.ifBlank { card.mobile },
                email        = parsed.email.ifBlank { card.email },
                website      = parsed.website.ifBlank { card.website },
                address      = parsed.address.ifBlank { card.address },
                tags         = com.businesscard.scanner.util.TagUtils.markCloudParsed(card.tags)
            )
            return@withContext RescanOutcome(updated, usedCloud = true)
        }

        // 2. クラウド未設定／オフライン／エラー時のみローカル OCR + オンデバイス AI へフォールバック
        //    （並列バッチ実行時の OOM・AICore 競合を防ぐためローカル処理のみ Mutex で直列化）
        suspend fun runLocalFallback(): RescanOutcome? {
            val frontOcr = if (validFrontPath.isNotBlank()) ocrHelper.recognizeFileWithLayout(context, validFrontPath) else com.businesscard.scanner.ocr.OcrResult()
            val backOcr = if (validBackPath.isNotBlank()) ocrHelper.recognizeFileWithLayout(context, validBackPath) else com.businesscard.scanner.ocr.OcrResult()
            if (frontOcr.plainText.isBlank() && backOcr.plainText.isBlank()) {
                return null
            }

            val parsed = com.businesscard.scanner.ocr.TextParser.parseSmart(
                frontText = frontOcr.plainText,
                backText = backOcr.plainText,
                geminiParser = geminiParser,
                annotatedFrontText = frontOcr.layoutAnnotatedText,
                annotatedBackText = backOcr.layoutAnnotatedText
            )

            val updated = card.copy(
                personName   = parsed.personName.ifBlank { card.personName },
                phoneticName = parsed.phoneticName.ifBlank { card.phoneticName },
                companyName  = parsed.companyName.ifBlank { card.companyName },
                jobTitle     = parsed.jobTitle.ifBlank { card.jobTitle },
                phone        = parsed.phone.ifBlank { card.phone },
                mobile       = parsed.mobile.ifBlank { card.mobile },
                email        = parsed.email.ifBlank { card.email },
                website      = parsed.website.ifBlank { card.website },
                address      = parsed.address.ifBlank { card.address },
                rawTextFront = frontOcr.plainText.ifBlank { card.rawTextFront },
                rawTextBack  = backOcr.plainText.ifBlank { card.rawTextBack }
            )
            return RescanOutcome(updated, usedCloud = false)
        }

        if (localFallbackMutex != null) {
            localFallbackMutex.withLock { runLocalFallback() }
        } else {
            runLocalFallback()
        }
    }

    suspend fun rescanCard(
        context: android.content.Context,
        card: BusinessCard,
        ocrHelper: com.businesscard.scanner.ocr.OcrHelper,
        geminiParser: com.businesscard.scanner.ocr.GeminiContactParser
    ): BusinessCard? = rescanCardWithDetails(context, card, ocrHelper, geminiParser)?.card

    suspend fun batchReparseCards(
        context: android.content.Context,
        mode: ReparseMode,
        ocrHelper: com.businesscard.scanner.ocr.OcrHelper,
        geminiParser: com.businesscard.scanner.ocr.GeminiContactParser,
        onProgress: (Int, Int) -> Unit
    ): BatchReparseSummary = withContext(Dispatchers.IO) {
        val usingCloud = com.businesscard.scanner.util.GeminiApiSettings.isReadyToUse(context)
        val allCards = repository.getAllCardsList()
        val eligible = allCards.filter { card ->
            if (!hasExistingImage(card)) return@filter false
            val alreadyCloudParsed = com.businesscard.scanner.util.TagUtils.isCloudParsed(card.tags)
            when (mode) {
                ReparseMode.LOW_ACCURACY -> {
                    if (usingCloud && alreadyCloudParsed) false else isLowAccuracyCard(card)
                }
                ReparseMode.CLOUD_UNPARSED -> !alreadyCloudParsed
                ReparseMode.ALL_FORCE -> true
            }
        }

        if (eligible.isEmpty()) {
            withContext(Dispatchers.Main) { onProgress(0, 0) }
            return@withContext BatchReparseSummary(0, 0, 0)
        }

        val concurrency = if (usingCloud) CLOUD_BATCH_CONCURRENCY else 1
        val semaphore = Semaphore(concurrency)
        val localMutex = Mutex()
        val completedCount = AtomicInteger(0)
        val updatedCount = AtomicInteger(0)
        val cloudCount = AtomicInteger(0)
        val localCount = AtomicInteger(0)
        val total = eligible.size

        withContext(Dispatchers.Main) { onProgress(0, total) }

        coroutineScope {
            eligible.map { card ->
                async {
                    semaphore.withPermit {
                        val outcome = rescanCardWithDetails(
                            context = context,
                            card = card,
                            ocrHelper = ocrHelper,
                            geminiParser = geminiParser,
                            localFallbackMutex = localMutex
                        )
                        if (outcome != null) {
                            repository.update(outcome.card)
                            updatedCount.incrementAndGet()
                            if (outcome.usedCloud) cloudCount.incrementAndGet() else localCount.incrementAndGet()
                        }
                        val done = completedCount.incrementAndGet()
                        withContext(Dispatchers.Main) {
                            onProgress(done, total)
                        }
                    }
                }
            }.awaitAll()
        }

        BatchReparseSummary(updatedCount.get(), cloudCount.get(), localCount.get())
    }

    companion object {
        // クラウド Gemini API 一括再解析時の同時並列数（高速化とレート制限のバランス）
        private const val CLOUD_BATCH_CONCURRENCY = 4
    }
}
