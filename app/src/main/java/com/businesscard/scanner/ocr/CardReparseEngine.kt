package com.businesscard.scanner.ocr

import android.content.Context
import android.util.Log
import com.businesscard.scanner.data.BusinessCard
import com.businesscard.scanner.data.BusinessCardRepository
import com.businesscard.scanner.ui.BusinessCardViewModel
import com.businesscard.scanner.util.GeminiApiSettings
import com.businesscard.scanner.util.TagUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 保存済み名刺画像の単体・一括再解析ロジック。
 * ViewModel（個別再スキャン）と BatchReparseService（バックグラウンド一括再解析）の双方から利用される。
 */
object CardReparseEngine {

    private const val TAG = "CardReparseEngine"

    // クラウド Gemini API 一括再解析時の同時並列数（高速化とレート制限のバランス）
    private const val CLOUD_BATCH_CONCURRENCY = 4

    fun hasExistingImage(card: BusinessCard): Boolean {
        val frontOk = card.frontImagePath.isNotBlank() && File(card.frontImagePath).exists()
        val backOk = card.backImagePath.isNotBlank() && File(card.backImagePath).exists()
        return frontOk || backOk
    }

    fun isLowAccuracyCard(card: BusinessCard): Boolean {
        val missingName = card.personName.isBlank()
        val missingFurigana = card.phoneticName.isBlank()
        val missingCompany = card.companyName.isBlank()
        val missingContact = card.phone.isBlank() && card.mobile.isBlank() && card.email.isBlank()
        return missingName || missingFurigana || missingCompany || missingContact
    }

    suspend fun countReparseTargets(
        repository: BusinessCardRepository,
        excludeCloudParsedForLowAccuracy: Boolean = false
    ): BusinessCardViewModel.ReparseTargetCounts = withContext(Dispatchers.IO) {
        val withImages = repository.getAllCardsList().filter { hasExistingImage(it) }
        val unparsed = withImages.filter { !TagUtils.isCloudParsed(it.tags) }
        val lowAccSource = if (excludeCloudParsedForLowAccuracy) unparsed else withImages
        BusinessCardViewModel.ReparseTargetCounts(
            lowAccuracyCount = lowAccSource.count { isLowAccuracyCard(it) },
            cloudUnparsedCount = unparsed.size,
            allWithImagesCount = withImages.size
        )
    }

    suspend fun rescanCardWithDetails(
        context: Context,
        card: BusinessCard,
        ocrHelper: OcrHelper,
        geminiParser: GeminiContactParser,
        localFallbackMutex: Mutex? = null
    ): BusinessCardViewModel.RescanOutcome? = withContext(Dispatchers.IO) {
        if (!hasExistingImage(card)) return@withContext null

        val validFrontPath = card.frontImagePath.takeIf { it.isNotBlank() && File(it).exists() }.orEmpty()
        val validBackPath = card.backImagePath.takeIf { it.isNotBlank() && File(it).exists() }.orEmpty()

        // 1. クラウド Gemini API 有効時は、先に重い 4 言語ローカル OCR を回さず画像を直接送信して高速化
        val cloudParsed = GeminiCloudClient.parseCardImages(
            context = context,
            ocrHelper = ocrHelper,
            frontImagePath = validFrontPath,
            backImagePath = validBackPath,
            frontOcrHint = card.rawTextFront,
            backOcrHint = card.rawTextBack
        )

        if (cloudParsed != null) {
            val localRule = if (card.rawTextFront.isNotBlank() || card.rawTextBack.isNotBlank()) {
                TextParser.parse(card.rawTextFront, card.rawTextBack)
            } else {
                TextParser.ParsedContact()
            }
            val parsed = TextParser.mergeWithCloudResult(cloudParsed, localRule)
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
                tags         = TagUtils.markCloudParsed(card.tags)
            )
            return@withContext BusinessCardViewModel.RescanOutcome(updated, usedCloud = true)
        }

        // 2. クラウド未設定／オフライン／エラー時のみローカル OCR + オンデバイス AI へフォールバック
        //    （並列バッチ実行時の OOM・AICore 競合を防ぐためローカル処理のみ Mutex で直列化）
        suspend fun runLocalFallback(): BusinessCardViewModel.RescanOutcome? {
            val frontOcr = if (validFrontPath.isNotBlank()) ocrHelper.recognizeFileWithLayout(context, validFrontPath) else OcrResult()
            val backOcr = if (validBackPath.isNotBlank()) ocrHelper.recognizeFileWithLayout(context, validBackPath) else OcrResult()
            if (frontOcr.plainText.isBlank() && backOcr.plainText.isBlank()) {
                return null
            }

            val parsed = TextParser.parseSmart(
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
            return BusinessCardViewModel.RescanOutcome(updated, usedCloud = false)
        }

        if (localFallbackMutex != null) {
            localFallbackMutex.withLock { runLocalFallback() }
        } else {
            runLocalFallback()
        }
    }

    suspend fun batchReparseCards(
        context: Context,
        repository: BusinessCardRepository,
        mode: BusinessCardViewModel.ReparseMode,
        ocrHelper: OcrHelper,
        geminiParser: GeminiContactParser,
        onProgress: (completed: Int, total: Int, updated: Int) -> Unit
    ): BusinessCardViewModel.BatchReparseSummary = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val usingCloud = GeminiApiSettings.isReadyToUse(appContext)
        val allCards = repository.getAllCardsList()
        val eligible = allCards.filter { card ->
            if (!hasExistingImage(card)) return@filter false
            val alreadyCloudParsed = TagUtils.isCloudParsed(card.tags)
            when (mode) {
                BusinessCardViewModel.ReparseMode.LOW_ACCURACY -> {
                    if (usingCloud && alreadyCloudParsed) false else isLowAccuracyCard(card)
                }
                BusinessCardViewModel.ReparseMode.CLOUD_UNPARSED -> !alreadyCloudParsed
                BusinessCardViewModel.ReparseMode.ALL_FORCE -> true
            }
        }

        if (eligible.isEmpty()) {
            onProgress(0, 0, 0)
            return@withContext BusinessCardViewModel.BatchReparseSummary(0, 0, 0)
        }

        val concurrency = if (usingCloud) CLOUD_BATCH_CONCURRENCY else 1
        val semaphore = Semaphore(concurrency)
        val localMutex = Mutex()
        val completedCount = AtomicInteger(0)
        val updatedCount = AtomicInteger(0)
        val cloudCount = AtomicInteger(0)
        val localCount = AtomicInteger(0)
        val total = eligible.size

        onProgress(0, total, 0)

        coroutineScope {
            eligible.map { card ->
                async {
                    semaphore.withPermit {
                        val outcome = try {
                            rescanCardWithDetails(
                                context = appContext,
                                card = card,
                                ocrHelper = ocrHelper,
                                geminiParser = geminiParser,
                                localFallbackMutex = localMutex
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            // 1 枚の破損画像や予期しない例外で全体の一括再解析を止めない
                            Log.w(TAG, "Card id=${card.id} reparse failed: ${e.javaClass.simpleName}")
                            null
                        }
                        if (outcome != null) {
                            repository.update(outcome.card)
                            updatedCount.incrementAndGet()
                            if (outcome.usedCloud) cloudCount.incrementAndGet() else localCount.incrementAndGet()
                        }
                        val done = completedCount.incrementAndGet()
                        onProgress(done, total, updatedCount.get())
                    }
                }
            }.awaitAll()
        }

        BusinessCardViewModel.BatchReparseSummary(updatedCount.get(), cloudCount.get(), localCount.get())
    }
}
