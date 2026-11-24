package com.businesscard.scanner.ui

import android.app.Application
import androidx.lifecycle.*
import com.businesscard.scanner.data.AppDatabase
import com.businesscard.scanner.data.BusinessCard
import com.businesscard.scanner.data.BusinessCardRepository
import com.businesscard.scanner.data.InteractionLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.MediatorLiveData
import java.io.File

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
        repository.getAllTagStrings()
            .flatMap { it.split(",") }
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()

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

    // Used by swipe-to-delete, which offers an Undo action: removes only the DB row so
    // the UI updates immediately, but leaves the image files in place since Undo
    // re-inserts the same card object pointing at those same paths. Call cleanupImages
    // once the Undo window has passed (see MainActivity's Snackbar.Callback).
    fun deleteRowOnly(card: BusinessCard) = viewModelScope.launch { repository.delete(card) }
    fun cleanupImages(card: BusinessCard) = viewModelScope.launch {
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

    suspend fun rescanCard(
        context: android.content.Context,
        card: BusinessCard,
        ocrHelper: com.businesscard.scanner.ocr.OcrHelper,
        geminiParser: com.businesscard.scanner.ocr.GeminiContactParser
    ): BusinessCard? = withContext(Dispatchers.IO) {
        if (card.frontImagePath.isBlank() && card.backImagePath.isBlank()) return@withContext null
        val frontOcr = if (card.frontImagePath.isNotBlank()) ocrHelper.recognizeFileWithLayout(context, card.frontImagePath) else com.businesscard.scanner.ocr.OcrResult()
        val backOcr = if (card.backImagePath.isNotBlank()) ocrHelper.recognizeFileWithLayout(context, card.backImagePath) else com.businesscard.scanner.ocr.OcrResult()

        if (frontOcr.plainText.isBlank() && backOcr.plainText.isBlank()) return@withContext null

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
        updated
    }

    suspend fun batchReparseCards(
        context: android.content.Context,
        lowAccuracyOnly: Boolean,
        ocrHelper: com.businesscard.scanner.ocr.OcrHelper,
        geminiParser: com.businesscard.scanner.ocr.GeminiContactParser,
        onProgress: (Int, Int) -> Unit
    ): Int = withContext(Dispatchers.IO) {
        val allCards = repository.getAllCardsList()
        val eligible = allCards.filter { card ->
            val hasImages = card.frontImagePath.isNotBlank() || card.backImagePath.isNotBlank()
            if (!hasImages) return@filter false
            if (!lowAccuracyOnly) return@filter true

            val missingName = card.personName.isBlank()
            val missingFurigana = card.phoneticName.isBlank()
            val missingCompany = card.companyName.isBlank()
            val missingContact = card.phone.isBlank() && card.mobile.isBlank() && card.email.isBlank()
            missingName || missingFurigana || missingCompany || missingContact
        }

        if (eligible.isEmpty()) {
            withContext(Dispatchers.Main) { onProgress(0, 0) }
            return@withContext 0
        }

        var updatedCount = 0
        eligible.forEachIndexed { index, card ->
            withContext(Dispatchers.Main) {
                onProgress(index + 1, eligible.size)
            }
            val rescanResult = rescanCard(context, card, ocrHelper, geminiParser)
            if (rescanResult != null) {
                repository.update(rescanResult)
                updatedCount++
            }
        }
        updatedCount
    }
}
