package com.businesscard.scanner.ocr

import android.util.Log
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.google.mlkit.genai.prompt.generateTypedContentRequest
import com.google.mlkit.genai.schema.annotations.Generable
import com.google.mlkit.genai.schema.annotations.Guide

@Generable("Structured contact details extracted from a business card")
data class GenerableParsedContact(
    @Guide(description = "Full name of the person ONLY (e.g. 山田 太郎, John Smith, 張小明, 김철수). Lines tagged [LARGE] are strong candidates. Exclude department names, division names, affiliations, job titles, and company names. If both Japanese and English names are present, ALWAYS prefer the Japanese name. Normalize erratic OCR spaces into a single space between surname and given name. Exclude honorifics like 様, 殿. Leave empty if absent.")
    val personName: String = "",

    @Guide(description = "Furigana or phonetic reading of the person's name in Hiragana ONLY (e.g. やまだ たろう). Convert katakana or romaji reading of the person's name to hiragana if printed on the card. NEVER put company names, department names, URLs, or Kanji here. Leave empty if no reading is present.")
    val phoneticName: String = "",

    @Guide(description = "Full official company or organization name (e.g. 株式会社サンプル, Acme Corp). Include corporate suffixes like 株式会社, 有限会社, 合同会社, 一般社団法人, Ltd., Inc., Co. Leave empty if absent.")
    val companyName: String = "",

    @Guide(description = "Job title, department/division, rank, or position (e.g. 代表取締役社長, 営業部 部長, Director, Senior Engineer). Leave empty if absent.")
    val jobTitle: String = "",

    @Guide(description = "Office or landline telephone number ONLY. NEVER include FAX numbers (labeled FAX, F:, ファックス) and NEVER include mobile numbers (090/080/070). Copy digits exactly from OCR text; never invent numbers.")
    val phone: String = "",

    @Guide(description = "Mobile or cellular telephone number ONLY (e.g. 090-xxxx-xxxx, 080-xxxx-xxxx, 070-xxxx-xxxx, +81-90-..., 04xx, or numbers labeled Mobile/M:/携帯). NEVER include FAX numbers. Copy digits exactly from OCR text.")
    val mobile: String = "",

    @Guide(description = "Email address copied verbatim from OCR text. Leave empty if not present.")
    val email: String = "",

    @Guide(description = "Official website URL explicitly printed on the card (e.g. https://example.com, www.example.com). Do NOT extract the domain part of an email address as website unless explicitly printed separately.")
    val website: String = "",

    @Guide(description = "Full physical postal address including postal code (〒xxx-xxxx), prefecture, city, street, and building/floor if available. Leave empty if absent.")
    val address: String = "",

    @Guide(description = "Any handwritten notes, marginalia, or personal annotations written on the card. Leave empty if none.")
    val handwrittenNote: String = "",

    @Guide(description = "Any handwritten date or meeting date written on the card (e.g. 2024-10-15, 2024年10月15日). Leave empty if none.")
    val handwrittenDate: String = ""
)

class GeminiContactParser {

    private val generativeModel: GenerativeModel by lazy {
        Generation.getClient()
    }

    @Volatile
    private var cachedStatus: Int? = null

    suspend fun checkStatus(forceRefresh: Boolean = false): Int {
        if (!forceRefresh) {
            val cached = cachedStatus
            if (cached != null) return cached
        }
        return try {
            val status = generativeModel.checkStatus()
            cachedStatus = status
            status
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to check Gemini Nano status: ${e.message}")
            FeatureStatus.UNAVAILABLE
        }
    }

    suspend fun isAvailable(): Boolean {
        return checkStatus() == FeatureStatus.AVAILABLE
    }

    suspend fun warmup() {
        try {
            if (isAvailable()) {
                generativeModel.warmup()
                Log.d(TAG, "Gemini Nano model warmed up into memory")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to warmup Gemini Nano model: ${e.message}")
        }
    }

    suspend fun downloadIfNeeded(onProgress: ((String) -> Unit)? = null) {
        cachedStatus = null
        val status = checkStatus(forceRefresh = true)
        if (status == FeatureStatus.DOWNLOADABLE) {
            try {
                generativeModel.download().collect { downloadStatus ->
                    when (downloadStatus) {
                        is DownloadStatus.DownloadStarted -> onProgress?.invoke("Download started (${downloadStatus.bytesToDownload} bytes)")
                        is DownloadStatus.DownloadProgress -> onProgress?.invoke("Progress: ${downloadStatus.totalBytesDownloaded} bytes")
                        is DownloadStatus.DownloadCompleted -> {
                            cachedStatus = FeatureStatus.AVAILABLE
                            onProgress?.invoke("Download completed")
                        }
                        is DownloadStatus.DownloadFailed -> Log.e(TAG, "Download failed: ${downloadStatus.e.message}")
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Error downloading Gemini Nano model: ${e.message}")
            }
        }
    }

    suspend fun parseWithGemini(
        frontText: String,
        backText: String = "",
        annotatedFrontText: String = "",
        annotatedBackText: String = ""
    ): TextParser.ParsedContact? {
        if (frontText.isBlank() && backText.isBlank()) return null

        return try {
            if (!isAvailable()) {
                Log.d(TAG, "Gemini Nano feature status is not AVAILABLE")
                return null
            }

            if (!generativeModel.isStructuredOutputFeatureAvailable()) {
                Log.d(TAG, "Structured output feature is not available on this device")
                return null
            }

            val effectiveFront = annotatedFrontText.ifBlank { frontText }
            val effectiveBack = annotatedBackText.ifBlank { backText }

            val combinedText = buildString {
                if (effectiveFront.isNotBlank()) append("Front:\n").append(effectiveFront).append("\n")
                if (effectiveBack.isNotBlank()) append("Back:\n").append(effectiveBack)
            }.trim()

            val promptText = buildString {
                appendLine("Extract business card contact fields strictly from the OCR text below.")
                appendLine("Rules:")
                appendLine("1. NEVER invent, guess, or hallucinate values not present in the OCR text. Leave missing fields as \"\".")
                appendLine("2. Lines prefixed with [LARGE] were printed in larger font on the card (strong candidates for personName or companyName). Do NOT include the [LARGE] prefix in output values.")
                appendLine("3. If both Japanese and English/Romaji names exist, set personName to the Japanese name (normalized with one space, e.g. 山田 太郎) and phoneticName to its Hiragana reading.")
                appendLine("4. Exclude FAX numbers (FAX/F:/ファックス) from both phone and mobile.")
                appendLine("5. Put Japanese mobile numbers (090/080/070/+81-90/80/70) or Mobile/M:/携帯 numbers in mobile, and office/landline numbers in phone.")
                appendLine("6. Join split address lines (postal code + prefecture/city + building/floor) into one address string.")
                appendLine()
                append(combinedText)
            }

            val baseRequest = generateContentRequest(TextPart(promptText)) {
                temperature = 0.0f
                maxOutputTokens = MAX_OUTPUT_TOKENS
            }

            val typedRequest = generateTypedContentRequest(
                generateContentRequest = baseRequest,
                outputClass = GenerableParsedContact::class
            )

            val response = generativeModel.generateContent(typedRequest)
            val candidate = response.candidates.firstOrNull()?.response
            if (candidate != null) {
                TextParser.ParsedContact(
                    personName = stripMarker(CjkUtils.normalizeSpacing(candidate.personName)),
                    phoneticName = stripMarker(CjkUtils.normalizeSpacing(candidate.phoneticName)),
                    companyName = stripMarker(CjkUtils.normalizeSpacing(candidate.companyName)),
                    jobTitle = stripMarker(CjkUtils.normalizeSpacing(candidate.jobTitle)),
                    phone = stripMarker(candidate.phone),
                    mobile = stripMarker(candidate.mobile),
                    email = stripMarker(candidate.email),
                    website = stripMarker(candidate.website),
                    address = stripMarker(CjkUtils.normalizeSpacing(candidate.address)),
                    handwrittenNote = stripMarker(candidate.handwrittenNote),
                    handwrittenDate = stripMarker(candidate.handwrittenDate)
                )
            } else {
                Log.w(TAG, "Gemini Nano response candidate was null")
                null
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Gemini Nano extraction failed: ${e.message}", e)
            null
        }
    }

    private fun stripMarker(value: String): String =
        value.replace(OcrHelper.LARGE_PREFIX, "").replace("[LARGE]", "").trim()

    fun close() {
        try {
            generativeModel.close()
        } catch (e: Throwable) {
            Log.e(TAG, "Error closing GenerativeModel instance: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "GeminiContactParser"
        private const val MAX_OUTPUT_TOKENS = 512
    }
}
