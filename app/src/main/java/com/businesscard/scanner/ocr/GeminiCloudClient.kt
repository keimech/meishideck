package com.businesscard.scanner.ocr

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import android.util.Log
import com.businesscard.scanner.BuildConfig
import com.businesscard.scanner.util.GeminiApiSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Google Gemini Developer API（REST / HTTPS）を用いて名刺画像を直接マルチモーダル解析するクライアント。
 * 外部 HTTP ライブラリを使わず標準の [HttpURLConnection] と [org.json] のみで動作する。
 */
object GeminiCloudClient {

    private const val TAG = "GeminiCloudClient"
    private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 35_000
    private const val MAX_IMAGE_DIMENSION = 1600
    private const val JPEG_QUALITY = 85
    private const val MAX_RETRY_ATTEMPTS = 2
    private const val INITIAL_RETRY_BACKOFF_MS = 1_500L

    sealed class ConnectionTestResult {
        data object Success : ConnectionTestResult()
        data class Failure(val errorType: CloudErrorType, val detail: String = "") : ConnectionTestResult()
    }

    sealed class ListModelsResult {
        data class Success(val models: List<String>) : ListModelsResult()
        data class Failure(val errorType: CloudErrorType, val detail: String = "") : ListModelsResult()
    }

    enum class CloudErrorType {
        MISSING_KEY,
        INVALID_MODEL,
        OFFLINE,
        AUTH_ERROR,
        MODEL_NOT_FOUND,
        RATE_LIMITED,
        NETWORK_ERROR,
        API_ERROR
    }

    /**
     * ネットワーク接続が利用可能か簡易判定する（オフライン時の不要な待機を防ぐ）。
     */
    fun isNetworkAvailable(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Throwable) {
            true
        }
    }

    /**
     * 登録済み API キーとモデルを使って名刺画像（表・裏）をクラウド Gemini で直接解析する。
     * 未設定・オフライン・API エラー時は null を返し、呼び出し元がオンデバイス解析へフォールバックする。
     */
    suspend fun parseCardImages(
        context: Context,
        ocrHelper: OcrHelper,
        frontImagePath: String,
        backImagePath: String = "",
        frontOcrHint: String = "",
        backOcrHint: String = ""
    ): TextParser.ParsedContact? = withContext(Dispatchers.IO) {
        if (!GeminiApiSettings.isReadyToUse(context)) return@withContext null
        if (frontImagePath.isBlank() && backImagePath.isBlank()) return@withContext null
        if (!isNetworkAvailable(context)) return@withContext null

        val apiKey = GeminiApiSettings.getApiKey(context)
        val model = GeminiApiSettings.getModel(context)
        if (apiKey.isBlank() || !GeminiApiSettings.isValidModelName(model)) return@withContext null

        val encodedImages = mutableListOf<Pair<String, String>>() // Pair(label, base64Jpeg)
        if (frontImagePath.isNotBlank()) {
            encodeImageForUpload(ocrHelper, frontImagePath)?.let { encodedImages.add("Front" to it) }
        }
        if (backImagePath.isNotBlank()) {
            encodeImageForUpload(ocrHelper, backImagePath)?.let { encodedImages.add("Back" to it) }
        }
        if (encodedImages.isEmpty()) return@withContext null

        val requestBody = buildRequestJson(
            encodedImages = encodedImages,
            frontOcrHint = frontOcrHint,
            backOcrHint = backOcrHint
        )

        return@withContext try {
            var lastCode = 0
            for (attempt in 0..MAX_RETRY_ATTEMPTS) {
                val (code, body) = postGenerateContent(apiKey, model, requestBody)
                lastCode = code
                if (code in 200..299) {
                    return@withContext parseResponseJson(body)
                }
                // 429 (レート制限) / 503 (一時過負荷) のみ指数バックオフで自動リトライ
                if ((code == 429 || code == 503) && attempt < MAX_RETRY_ATTEMPTS) {
                    val backoffMs = INITIAL_RETRY_BACKOFF_MS * (1L shl attempt)
                    kotlinx.coroutines.delay(backoffMs)
                    continue
                }
                break
            }
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "Gemini Cloud API returned HTTP $lastCode")
            }
            null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (BuildConfig.DEBUG) {
                Log.w(TAG, "Gemini Cloud API request failed: ${e.javaClass.simpleName}")
            }
            null
        }
    }

    /**
     * 設定画面からの疎通確認用テストリクエストを送信する。
     */
    suspend fun testConnection(
        context: Context,
        apiKey: String,
        model: String
    ): ConnectionTestResult = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        val trimmedModel = model.trim()
        if (trimmedKey.isBlank()) {
            return@withContext ConnectionTestResult.Failure(CloudErrorType.MISSING_KEY)
        }
        if (!GeminiApiSettings.isValidModelName(trimmedModel)) {
            return@withContext ConnectionTestResult.Failure(CloudErrorType.INVALID_MODEL)
        }
        if (!isNetworkAvailable(context)) {
            return@withContext ConnectionTestResult.Failure(CloudErrorType.OFFLINE)
        }

        val testPayload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", "Reply with OK."))
                    })
                })
            })
            put("generationConfig", JSONObject().apply {
                put("maxOutputTokens", 8)
                put("temperature", 0.0)
            })
        }.toString()

        return@withContext try {
            val (code, body) = postGenerateContent(trimmedKey, trimmedModel, testPayload)
            if (code in 200..299) {
                ConnectionTestResult.Success
            } else {
                val errType = classifyHttpError(code, body)
                val detail = extractErrorMessage(body)
                ConnectionTestResult.Failure(errType, detail)
            }
        } catch (e: IOException) {
            ConnectionTestResult.Failure(CloudErrorType.NETWORK_ERROR, e.localizedMessage.orEmpty())
        } catch (e: Throwable) {
            ConnectionTestResult.Failure(CloudErrorType.API_ERROR, e.localizedMessage.orEmpty())
        }
    }

    /**
     * ユーザーの API キーで利用可能な `generateContent` 対応の Gemini モデル一覧を取得する。
     */
    suspend fun listAvailableModels(
        context: Context,
        apiKey: String
    ): ListModelsResult = withContext(Dispatchers.IO) {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isBlank()) {
            return@withContext ListModelsResult.Failure(CloudErrorType.MISSING_KEY)
        }
        if (!isNetworkAvailable(context)) {
            return@withContext ListModelsResult.Failure(CloudErrorType.OFFLINE)
        }

        return@withContext try {
            val endpoint = URL("$BASE_URL?pageSize=100")
            val conn = (endpoint.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("x-goog-api-key", trimmedKey)
            }
            val (code, body) = try {
                val statusCode = conn.responseCode
                val stream = if (statusCode in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                statusCode to text
            } finally {
                conn.disconnect()
            }

            if (code in 200..299) {
                ListModelsResult.Success(parseAvailableModelsJson(body))
            } else {
                ListModelsResult.Failure(classifyHttpError(code, body), extractErrorMessage(body))
            }
        } catch (e: IOException) {
            ListModelsResult.Failure(CloudErrorType.NETWORK_ERROR, e.localizedMessage.orEmpty())
        } catch (e: Throwable) {
            ListModelsResult.Failure(CloudErrorType.API_ERROR, e.localizedMessage.orEmpty())
        }
    }

    internal fun parseAvailableModelsJson(responseBody: String): List<String> {
        return try {
            val root = JSONObject(responseBody)
            val models = root.optJSONArray("models") ?: return emptyList()
            val result = mutableListOf<String>()
            for (i in 0 until models.length()) {
                val item = models.optJSONObject(i) ?: continue
                val fullName = item.optString("name", "")
                val modelId = fullName.removePrefix("models/").trim()
                if (!modelId.startsWith("gemini-")) continue
                // 画像生成専用・音声専用・埋め込み専用モデルは名刺抽出候補から除外
                val lower = modelId.lowercase()
                if (lower.contains("-tts") || lower.contains("-image") || lower.contains("-live") ||
                    lower.contains("transcribe") || lower.contains("embedding")
                ) continue

                val methods = item.optJSONArray("supportedGenerationMethods")
                var supportsGenerate = false
                if (methods != null) {
                    for (m in 0 until methods.length()) {
                        if (methods.optString(m) == "generateContent") {
                            supportsGenerate = true
                            break
                        }
                    }
                }
                if (supportsGenerate && GeminiApiSettings.isValidModelName(modelId)) {
                    result.add(modelId)
                }
            }
            result.distinct().sortedDescending()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun postGenerateContent(apiKey: String, model: String, jsonBody: String): Pair<Int, String> {
        val endpoint = URL("$BASE_URL/$model:generateContent")
        val conn = (endpoint.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            // URL クエリには乗せず、公式ヘッダーで API キーを送信する
            setRequestProperty("x-goog-api-key", apiKey)
        }
        return try {
            conn.outputStream.use { out ->
                out.write(jsonBody.toByteArray(Charsets.UTF_8))
            }
            val statusCode = conn.responseCode
            val stream = if (statusCode in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            statusCode to body
        } finally {
            conn.disconnect()
        }
    }

    private fun encodeImageForUpload(ocrHelper: OcrHelper, path: String): String? {
        val file = File(path)
        if (!file.exists()) return null
        val bitmap = ocrHelper.decodeBitmapWithExif(file.absolutePath) ?: return null
        val scaled = scaleDownIfNeeded(bitmap, MAX_IMAGE_DIMENSION)
        return try {
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled !== bitmap) scaled.recycle()
            bitmap.recycle()
        }
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxDim: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longest = maxOf(w, h)
        if (longest <= maxDim || w <= 0 || h <= 0) return bitmap
        val ratio = maxDim.toFloat() / longest.toFloat()
        val targetW = (w * ratio).toInt().coerceAtLeast(1)
        val targetH = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    internal fun buildRequestJson(
        encodedImages: List<Pair<String, String>>,
        frontOcrHint: String = "",
        backOcrHint: String = ""
    ): String {
        val prompt = buildString {
            appendLine("You are an expert multilingual business card parser (especially Japanese, English, Chinese, Korean).")
            appendLine("Carefully read the attached business card image(s) — including vertical text, stylized fonts, small text, and handwritten notes — and extract contact information strictly matching the JSON schema.")
            appendLine("Rules:")
            appendLine("1. NEVER invent or hallucinate contact details (company, phone, email, address, etc.) not visible on the card. Leave absent fields as \"\". (Exception: for phoneticName, standard Hiragana reading inference from the visible Japanese Kanji personName is explicitly required as described in Rule 3.)")
            appendLine("2. personName: Full name of the person ONLY (normalize spaces, e.g. 山田 太郎 or John Smith). Exclude honorifics (様/殿), department names, job titles, and company names. If both Japanese and English names appear, prefer the Japanese name.")
            appendLine("3. phoneticName: Hiragana reading of personName ONLY, with a single space between surname and given name (e.g. やまだ たろう). Priority order:")
            appendLine("   (a) If furigana (hiragana/katakana) or romaji for the person's name is printed on the card, convert it to hiragana.")
            appendLine("   (b) Cross-check the email local part (e.g. taro.yamada@... or t-sato@...) to confirm the exact reading of surname/given name.")
            appendLine("   (c) If no furigana or romaji is printed, and personName contains Japanese Kanji/Kana, ALWAYS infer and output the most standard natural Japanese Hiragana reading of personName (e.g. 山田 太郎 -> やまだ たろう).")
            appendLine("   NEVER derive phoneticName from company names, department names, job titles, logos, addresses, or URLs. Output \"\" only if personName is empty or a non-Japanese Latin name without printed kana.")
            appendLine("4. companyName: Official company or organization name including legal suffix (株式会社, 有限会社, 合同会社, 一般社団法人, Inc., Ltd., etc.).")
            appendLine("5. jobTitle: Department / division and job title combined cleanly (e.g. 営業本部 部長, Senior Engineer).")
            appendLine("6. phone: Office/landline telephone number ONLY. Strictly EXCLUDE FAX numbers (FAX/F:/ファックス) and EXCLUDE mobile numbers.")
            appendLine("7. mobile: Mobile/cellular number ONLY (e.g. 090/080/070, +81-90/80/70, 04xx, or labeled Mobile/M:/携帯). Strictly EXCLUDE FAX numbers.")
            appendLine("8. email: Email address verbatim.")
            appendLine("9. website: Explicitly printed website URL ONLY. Do NOT derive a website from the email domain unless printed separately.")
            appendLine("10. address: Full postal address including postal code (〒xxx-xxxx), prefecture, city, street, and building/floor joined cleanly.")
            appendLine("11. handwrittenNote & handwrittenDate: Any handwritten memos/annotations and dates written on the card.")
            if (frontOcrHint.isNotBlank() || backOcrHint.isNotBlank()) {
                appendLine()
                appendLine("Optional on-device OCR reference (trust the image over OCR if they conflict):")
                if (frontOcrHint.isNotBlank()) appendLine("Front OCR:\n$frontOcrHint")
                if (backOcrHint.isNotBlank()) appendLine("Back OCR:\n$backOcrHint")
            }
        }

        val parts = JSONArray().apply {
            put(JSONObject().put("text", prompt))
            for ((label, base64) in encodedImages) {
                put(JSONObject().put("text", "Business card image ($label):"))
                put(JSONObject().put("inline_data", JSONObject().apply {
                    put("mime_type", "image/jpeg")
                    put("data", base64)
                }))
            }
        }

        val properties = JSONObject().apply {
            put("personName", stringSchema("Full name of the person only"))
            put("phoneticName", stringSchema("Hiragana reading of personName only"))
            put("companyName", stringSchema("Full company or organization name"))
            put("jobTitle", stringSchema("Department and/or job title"))
            put("phone", stringSchema("Office/landline phone number only, excluding FAX and mobile"))
            put("mobile", stringSchema("Mobile phone number only, excluding FAX"))
            put("email", stringSchema("Email address"))
            put("website", stringSchema("Explicitly printed website URL"))
            put("address", stringSchema("Full postal address"))
            put("handwrittenNote", stringSchema("Handwritten note or marginalia"))
            put("handwrittenDate", stringSchema("Handwritten date"))
        }

        val required = JSONArray(
            listOf(
                "personName", "phoneticName", "companyName", "jobTitle",
                "phone", "mobile", "email", "website", "address",
                "handwrittenNote", "handwrittenDate"
            )
        )

        val responseSchema = JSONObject().apply {
            put("type", "OBJECT")
            put("properties", properties)
            put("required", required)
        }

        val generationConfig = JSONObject().apply {
            put("temperature", 0.0)
            put("responseMimeType", "application/json")
            put("responseSchema", responseSchema)
        }

        return JSONObject().apply {
            put("contents", JSONArray().put(JSONObject().put("parts", parts)))
            put("generationConfig", generationConfig)
        }.toString()
    }

    private fun stringSchema(description: String): JSONObject = JSONObject().apply {
        put("type", "STRING")
        put("description", description)
    }

    internal fun parseResponseJson(responseBody: String): TextParser.ParsedContact? {
        return try {
            val root = JSONObject(responseBody)
            val candidates = root.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val parts = candidates.getJSONObject(0)
                .optJSONObject("content")
                ?.optJSONArray("parts") ?: return null

            val rawJsonText = buildString {
                for (i in 0 until parts.length()) {
                    val text = parts.optJSONObject(i)?.optString("text", "").orEmpty()
                    if (text.isNotBlank()) append(text)
                }
            }.trim()

            if (rawJsonText.isBlank()) return null

            val cleaned = stripMarkdownCodeFence(rawJsonText)
            val obj = JSONObject(cleaned)

            val personName = CjkUtils.normalizeSpacing(obj.optString("personName", "").trim())
            val rawPhonetic = CjkUtils.normalizeSpacing(obj.optString("phoneticName", "").trim())
            val phoneticConverted = CjkUtils.katakanaToHiragana(rawPhonetic)
            val hasKanjiInPhonetic = phoneticConverted.any { it.code in 0x4E00..0x9FFF }
            val phoneticName = if (hasKanjiInPhonetic || phoneticConverted.contains("@") || phoneticConverted.contains("http")) {
                ""
            } else {
                phoneticConverted
            }

            val companyName = CjkUtils.normalizeSpacing(obj.optString("companyName", "").trim())
            val jobTitle = CjkUtils.normalizeSpacing(obj.optString("jobTitle", "").trim())
            val email = obj.optString("email", "").trim()
            val emailDomain = email.substringAfter("@", "").lowercase()

            var phone = obj.optString("phone", "").trim()
            var mobile = obj.optString("mobile", "").trim()
            if (phone.isNotBlank() && TextParser.isMobile(phone)) {
                if (mobile.isBlank()) mobile = phone
                phone = ""
            }

            val rawWebsite = obj.optString("website", "").trim()
            val websiteLower = rawWebsite.lowercase()
            val website = if (
                rawWebsite.isBlank() ||
                websiteLower.contains("@") ||
                (emailDomain.isNotBlank() && websiteLower == emailDomain && !websiteLower.startsWith("www.") && !rawWebsite.contains("://"))
            ) {
                ""
            } else {
                rawWebsite
            }

            val address = CjkUtils.normalizeSpacing(obj.optString("address", "").trim())
            val handwrittenNote = obj.optString("handwrittenNote", "").trim()
            val handwrittenDate = obj.optString("handwrittenDate", "").trim()

            val contact = TextParser.ParsedContact(
                personName = personName,
                phoneticName = phoneticName,
                companyName = companyName,
                jobTitle = jobTitle,
                phone = phone,
                mobile = mobile,
                email = email,
                website = website,
                address = address,
                handwrittenNote = handwrittenNote,
                handwrittenDate = handwrittenDate
            )

            // すべて空の場合は失敗扱いにしてローカルフォールバックへ委ねる
            val hasAnyData = listOf(
                contact.personName, contact.companyName, contact.phone,
                contact.mobile, contact.email, contact.address
            ).any { it.isNotBlank() }

            if (hasAnyData) contact else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun stripMarkdownCodeFence(text: String): String {
        val trimmed = text.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val firstNewline = trimmed.indexOf('\n')
        if (firstNewline == -1) return trimmed
        val withoutStart = trimmed.substring(firstNewline + 1)
        val endFence = withoutStart.lastIndexOf("```")
        return if (endFence >= 0) withoutStart.substring(0, endFence).trim() else withoutStart.trim()
    }

    internal fun classifyHttpError(statusCode: Int, errorBody: String): CloudErrorType {
        val lower = errorBody.lowercase()
        return when {
            statusCode == 401 || statusCode == 403 -> CloudErrorType.AUTH_ERROR
            statusCode == 400 && (lower.contains("api_key") || lower.contains("api key")) -> CloudErrorType.AUTH_ERROR
            statusCode == 404 -> CloudErrorType.MODEL_NOT_FOUND
            statusCode == 429 -> CloudErrorType.RATE_LIMITED
            else -> CloudErrorType.API_ERROR
        }
    }

    internal fun extractErrorMessage(errorBody: String): String {
        return try {
            val err = JSONObject(errorBody).optJSONObject("error")
            err?.optString("message", "").orEmpty().take(160)
        } catch (_: Throwable) {
            ""
        }
    }
}
