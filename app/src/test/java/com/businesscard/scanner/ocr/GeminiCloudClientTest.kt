package com.businesscard.scanner.ocr

import com.businesscard.scanner.util.GeminiApiSettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class GeminiCloudClientTest {

    @Test
    fun `buildRequestJson includes multimodal inline_data and structured responseSchema`() {
        val jsonStr = GeminiCloudClient.buildRequestJson(
            encodedImages = listOf("Front" to "QUJDREVGRw=="),
            frontOcrHint = "山田 太郎\n株式会社サンプル"
        )
        val root = JSONObject(jsonStr)
        val parts = root.getJSONArray("contents").getJSONObject(0).getJSONArray("parts")
        assertTrue(parts.length() >= 3)

        val inlineData = parts.getJSONObject(2).getJSONObject("inline_data")
        assertEquals("image/jpeg", inlineData.getString("mime_type"))
        assertEquals("QUJDREVGRw==", inlineData.getString("data"))

        val genConfig = root.getJSONObject("generationConfig")
        assertEquals("application/json", genConfig.getString("responseMimeType"))
        val props = genConfig.getJSONObject("responseSchema").getJSONObject("properties")
        assertTrue(props.has("personName"))
        assertTrue(props.has("phoneticName"))
        assertTrue(props.has("companyName"))
        assertTrue(props.has("mobile"))
        assertTrue(props.has("handwrittenNote"))
    }

    @Test
    fun `parseResponseJson extracts structured contact and normalizes fields`() {
        val payload = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "{\"personName\":\"山田　太郎\",\"phoneticName\":\"ヤマダ タロウ\",\"companyName\":\"株式会社サンプル\",\"jobTitle\":\"営業本部 部長\",\"phone\":\"03-1234-5678\",\"mobile\":\"090-1111-2222\",\"email\":\"taro@sample.co.jp\",\"website\":\"https://sample.co.jp\",\"address\":\"〒100-0001 東京都千代田区1-1-1\",\"handwrittenNote\":\"展示会で名刺交換\",\"handwrittenDate\":\"2026-11-27\"}"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val contact = GeminiCloudClient.parseResponseJson(payload)
        assertNotNull(contact)
        assertEquals("山田 太郎", contact!!.personName)
        assertEquals("やまだ たろう", contact.phoneticName)
        assertEquals("株式会社サンプル", contact.companyName)
        assertEquals("営業本部 部長", contact.jobTitle)
        assertEquals("03-1234-5678", contact.phone)
        assertEquals("090-1111-2222", contact.mobile)
        assertEquals("taro@sample.co.jp", contact.email)
        assertEquals("https://sample.co.jp", contact.website)
        assertEquals("〒100-0001 東京都千代田区1-1-1", contact.address)
        assertEquals("展示会で名刺交換", contact.handwrittenNote)
        assertEquals("2026-11-27", contact.handwrittenDate)
    }

    @Test
    fun `parseResponseJson handles markdown code fences and fixes mobile and bare email domain`() {
        val inner = """```json
{"personName":"鈴木 花子","phoneticName":"漢字混じり","companyName":"合同会社テスト","jobTitle":"エンジニア","phone":"080-9999-8888","mobile":"","email":"hanako@test.jp","website":"test.jp","address":"","handwrittenNote":"","handwrittenDate":""}
```"""
        val response = JSONObject().put(
            "candidates",
            org.json.JSONArray().put(
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "parts",
                        org.json.JSONArray().put(JSONObject().put("text", inner))
                    )
                )
            )
        ).toString()

        val contact = GeminiCloudClient.parseResponseJson(response)
        assertNotNull(contact)
        assertEquals("鈴木 花子", contact!!.personName)
        assertEquals("", contact.phoneticName)
        assertEquals("", contact.phone)
        assertEquals("080-9999-8888", contact.mobile)
        assertEquals("", contact.website)
    }

    @Test
    fun `parseResponseJson returns null on empty or malformed payload`() {
        assertNull(GeminiCloudClient.parseResponseJson("{}"))
        assertNull(GeminiCloudClient.parseResponseJson("not-json"))
        val emptyFields = """{"candidates":[{"content":{"parts":[{"text":"{\"personName\":\"\",\"companyName\":\"\",\"phone\":\"\",\"mobile\":\"\",\"email\":\"\",\"address\":\"\"}"}]}}]}"""
        assertNull(GeminiCloudClient.parseResponseJson(emptyFields))
    }

    @Test
    fun `classifyHttpError maps status codes accurately`() {
        assertEquals(
            GeminiCloudClient.CloudErrorType.AUTH_ERROR,
            GeminiCloudClient.classifyHttpError(400, """{"error":{"message":"API key not valid."}}""")
        )
        assertEquals(
            GeminiCloudClient.CloudErrorType.AUTH_ERROR,
            GeminiCloudClient.classifyHttpError(403, "")
        )
        assertEquals(
            GeminiCloudClient.CloudErrorType.MODEL_NOT_FOUND,
            GeminiCloudClient.classifyHttpError(404, "")
        )
        assertEquals(
            GeminiCloudClient.CloudErrorType.RATE_LIMITED,
            GeminiCloudClient.classifyHttpError(429, "")
        )
        assertEquals(
            GeminiCloudClient.CloudErrorType.API_ERROR,
            GeminiCloudClient.classifyHttpError(500, "")
        )
    }

    @Test
    fun `GeminiApiSettings validates model names and masks keys`() {
        assertEquals("gemini-3.8-flash", GeminiApiSettings.DEFAULT_MODEL)
        assertTrue(GeminiApiSettings.isValidModelName("gemini-3.8-flash"))
        assertTrue(GeminiApiSettings.isValidModelName("gemini-3.5-flash-lite"))
        assertTrue(GeminiApiSettings.isValidModelName("gemini-4-neon"))
        assertFalse(GeminiApiSettings.isValidModelName("gemini/../../evil"))
        assertFalse(GeminiApiSettings.isValidModelName("gemini 4"))
        assertFalse(GeminiApiSettings.isValidModelName(""))

        assertEquals("AIza••••••••WXYZ", GeminiApiSettings.maskKey("AIzaSy1234567890WXYZ"))
        assertEquals("••••••••", GeminiApiSettings.maskKey("short"))
    }

    @Test
    fun `parseAvailableModelsJson filters generateContent Gemini models and excludes tts or image models`() {
        val body = """
            {
              "models": [
                {"name": "models/gemini-3.8-flash", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-4-neon", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3.8-flash-tts", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/gemini-3-pro-image", "supportedGenerationMethods": ["generateContent"]},
                {"name": "models/text-embedding-004", "supportedGenerationMethods": ["embedContent"]},
                {"name": "models/gemini-3.5-flash-lite", "supportedGenerationMethods": ["generateContent"]}
              ]
            }
        """.trimIndent()

        val models = GeminiCloudClient.parseAvailableModelsJson(body)
        assertEquals(listOf("gemini-4-neon", "gemini-3.8-flash", "gemini-3.5-flash-lite"), models)
    }

    @Test
    fun `mergeWithCloudResult prefers cloud values and fills blanks from local fallback`() {
        val cloud = TextParser.ParsedContact(
            personName = "佐藤 健",
            phoneticName = "",
            companyName = "株式会社クラウド",
            email = "",
            mobile = "090-1234-5678"
        )
        val local = TextParser.ParsedContact(
            personName = "佐藤健(誤認識)",
            phoneticName = "ごにんしきふりがな",
            companyName = "誤認識会社",
            email = "ken@cloud.co.jp",
            phone = "03-5555-6666"
        )
        val merged = TextParser.mergeWithCloudResult(cloud, local)
        assertEquals("佐藤 健", merged.personName)
        // ローカルの誤ふりがなはクラウド結果へ混ぜないこと
        assertEquals("", merged.phoneticName)
        assertEquals("株式会社クラウド", merged.companyName)
        assertEquals("ken@cloud.co.jp", merged.email)
        assertEquals("03-5555-6666", merged.phone)
        assertEquals("090-1234-5678", merged.mobile)
    }
}
