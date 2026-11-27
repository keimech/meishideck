package com.businesscard.scanner.ocr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Robolectric is required because TextParser initialises android.util.Patterns at class load.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class TextParserTest {

    // ──── CJK name detection ────
    // These tests cover the two bugs fixed in the last code review:
    // 1. trimmed.length counted OCR-inserted spaces (4-char name "李 明 大 伟" = length 7 → rejected)
    // 2. words.size guard fired before CJK check (5-token name → rejected by 1..4 bound)

    @Test fun `CJK name without spaces detected`() {
        val result = TextParser.parse("张三丰")
        assertEquals("张三丰", result.personName)
    }

    @Test fun `2-char CJK name with OCR space`() {
        val result = TextParser.parse("张 三")
        assertEquals("张 三", result.personName)
    }

    @Test fun `4-char CJK name with 3 OCR spaces - trimmed length was 7 bug`() {
        // Old bug: trimmed.length == 7, "7 in 2..6" == false → name dropped
        val result = TextParser.parse("李 明 大 伟")
        assertEquals("李 明 大 伟", result.personName)
    }

    @Test fun `5-char CJK name with 4 OCR spaces - words-size guard bug`() {
        // Old bug: words.size == 5, "5 in 1..4" == false → early return before CJK check
        val result = TextParser.parse("张 三 李 四 王")
        assertEquals("张 三 李 四 王", result.personName)
    }

    @Test fun `6-char CJK name at upper limit`() {
        val result = TextParser.parse("张三李四王五")
        assertEquals("张三李四王五", result.personName)
    }

    @Test fun `1-char CJK not a name - below lower limit`() {
        val result = TextParser.parse("李")
        assertNotEquals("李", result.personName)
    }

    @Test fun `7-char CJK not a name - above upper limit`() {
        val result = TextParser.parse("张三李四王五陈")
        assertNotEquals("张三李四王五陈", result.personName)
    }

    @Test fun `mixed CJK and non-CJK not detected as CJK name`() {
        // "张3丰" — the '3' digit fails the "all chars are CJK or space" check
        val result = TextParser.parse("张3丰")
        assertNotEquals("张3丰", result.personName)
    }

    @Test fun `hiragana name detected`() {
        val result = TextParser.parse("たなか")
        assertEquals("たなか", result.personName)
    }

    @Test fun `katakana name detected`() {
        val result = TextParser.parse("スズキ")
        assertEquals("スズキ", result.personName)
    }

    @Test fun `Japanese name prioritized over English name when both are present`() {
        val ocr = "Taro Yamada\n山田 太郎\n株式会社サンプル\ntaro@example.com"
        val result = TextParser.parse(ocr)
        assertEquals("山田 太郎", result.personName)
        assertEquals("株式会社サンプル", result.companyName)
    }

    @Test fun `Japanese surname and given name split across lines are merged`() {
        val ocr = "株式会社サンプル\n山田\n太郎\n代表取締役"
        val result = TextParser.parse(ocr)
        assertEquals("山田 太郎", result.personName)
        assertEquals("株式会社サンプル", result.companyName)
    }

    @Test fun `Japanese name with wide gap normalized to single space`() {
        val ocr = "株式会社サンプル\n山田        太郎\nCEO"
        val result = TextParser.parse(ocr)
        assertEquals("山田 太郎", result.personName)
    }

    // ──── Latin name detection ────

    @Test fun `Latin first-last name detected`() {
        val result = TextParser.parse("John Smith")
        assertEquals("John Smith", result.personName)
    }

    @Test fun `Latin 4-word name at upper limit`() {
        val result = TextParser.parse("Mary Jane Watson Parker")
        assertEquals("Mary Jane Watson Parker", result.personName)
    }

    @Test fun `Latin 5-word sequence not a name`() {
        // words.size == 5 → not in 1..4 after CJK check fails → false
        val result = TextParser.parse("John Michael Andrew David Smith")
        assertNotEquals("John Michael Andrew David Smith", result.personName)
    }

    @Test fun `all-lowercase not a name`() {
        val result = TextParser.parse("john smith")
        assertNotEquals("john smith", result.personName)
    }

    // ──── Field extraction ────

    @Test fun `email extracted`() {
        val result = TextParser.parse("John Smith\njohn@example.com")
        assertEquals("john@example.com", result.email)
    }

    @Test fun `company with Ltd indicator`() {
        val ocr = "John Smith\nAcme Pty Ltd\nCEO\njohn@acme.com"
        val result = TextParser.parse(ocr)
        assertEquals("John Smith", result.personName)
        assertFalse(result.companyName.isBlank())
    }

    @Test fun `CJK company indicator 有限公司 extracted`() {
        val ocr = "张三\n上海科技有限公司\nCEO"
        val result = TextParser.parse(ocr)
        assertEquals("张三", result.personName)
    }

    @Test fun `website extracted`() {
        val result = TextParser.parse("John Smith\nwww.acme.com\njohn@acme.com")
        assertFalse(result.website.isBlank())
    }

    @Test fun `department name is not recognized as person name`() {
        val ocr = "営業部\n山田 太郎\n株式会社サンプル\ntaro@example.com"
        val result = TextParser.parse(ocr)
        assertEquals("山田 太郎", result.personName)
        assertNotEquals("営業部", result.personName)
    }

    @Test fun `email local part is not recognized as website`() {
        val ocr = "山田 太郎\njohn.smith@example.com"
        val result = TextParser.parse(ocr)
        assertEquals("山田 太郎", result.personName)
        assertTrue(result.website.isBlank())
    }

    @Test fun `Japanese address extracted`() {
        val ocr = "山田 太郎\n〒100-0001 東京都千代田区千代田1-1\nサンプルビル5F"
        val result = TextParser.parse(ocr)
        assertTrue(result.address.contains("東京都千代田区"))
    }

    @Test fun `Furigana generated from Katakana reading`() {
        val ocr = "山田 太郎\nヤマダ タロウ\n株式会社サンプル"
        val result = TextParser.parse(ocr)
        assertEquals("やまだ たろう", result.phoneticName)
    }

    @Test fun `Furigana generated from Romaji reading`() {
        val ocr = "山田 太郎\nYamada Tarou\n株式会社サンプル"
        val result = TextParser.parse(ocr)
        assertEquals("やまだ たろう", result.phoneticName)
    }

    @Test fun `English words are not converted into bogus furigana`() {
        val ocr = "山田 太郎\nCloud Platform\nTokyo Office\n株式会社サンプル"
        val result = TextParser.parse(ocr)
        assertEquals("山田 太郎", result.personName)
        assertEquals("", result.phoneticName)
    }

    @Test fun `handwritten date and note extracted`() {
        val ocr = "山田 太郎\n株式会社サンプル\n2024-10-15\nMet at convention, follow up next week regarding partnership"
        val result = TextParser.parse(ocr)
        assertEquals("山田 太郎", result.personName)
        assertEquals("2024-10-15", result.handwrittenDate)
        assertTrue(result.handwrittenNote.contains("Met at convention"))
    }

    @Test fun `front and back texts combined`() {
        val result = TextParser.parse(
            frontText = "John Smith\nAcme Corp",
            backText = "john@acme.com\n+61 2 1234 5678"
        )
        assertEquals("John Smith", result.personName)
        assertEquals("john@acme.com", result.email)
    }

    @Test fun `empty input returns blank contact`() {
        val result = TextParser.parse("")
        assertTrue(result.personName.isBlank())
        assertTrue(result.email.isBlank())
        assertTrue(result.phone.isBlank())
    }

    // ──── FAX 番号の除外 ────

    @Test fun `FAX number is excluded from both phone and mobile`() {
        val ocr = "山田 太郎\nTEL: 03-1234-5678\nFAX: 03-1234-5679"
        val result = TextParser.parse(ocr)
        assertEquals("03-1234-5678", result.phone)
        assertEquals("", result.mobile)
        assertFalse(result.phone.contains("03-1234-5679"))
        assertFalse(result.mobile.contains("03-1234-5679"))
    }

    @Test fun `Japanese FAX label is excluded while landline is kept`() {
        val ocr = "山田 太郎\n電話: 03-1234-5678\nファックス: 03-1234-5679"
        val result = TextParser.parse(ocr)
        assertEquals("03-1234-5678", result.phone)
        assertEquals("", result.mobile)
    }

    // ──── 日本の携帯番号・固定電話分類 ────

    @Test fun `Japanese mobile prefixes 090 080 070 and international 81 90 classified as mobile`() {
        val r090 = TextParser.parse("山田 太郎\n090-1234-5678")
        assertEquals("090-1234-5678", r090.mobile)
        assertEquals("", r090.phone)

        val r080 = TextParser.parse("山田 太郎\n080-9876-5432")
        assertEquals("080-9876-5432", r080.mobile)
        assertEquals("", r080.phone)

        val r070 = TextParser.parse("山田 太郎\n070-1111-2222")
        assertEquals("070-1111-2222", r070.mobile)
        assertEquals("", r070.phone)

        val rIntl = TextParser.parse("山田 太郎\n+81 90-1234-5678")
        assertEquals("+81 90-1234-5678", rIntl.mobile)
        assertEquals("", rIntl.phone)
    }

    @Test fun `labeled Japanese mobile and landline separated accurately`() {
        val ocr = "山田 太郎\nTEL: 03-1234-5678\n携帯: 090-1234-5678"
        val result = TextParser.parse(ocr)
        assertEquals("03-1234-5678", result.phone)
        assertEquals("090-1234-5678", result.mobile)
    }

    @Test fun `unlabeled Japanese landline classified as phone`() {
        val ocr = "山田 太郎\n03-5555-6666\ntaro@example.com\n090-7777-8888"
        val result = TextParser.parse(ocr)
        assertEquals("03-5555-6666", result.phone)
        assertEquals("090-7777-8888", result.mobile)
    }

    // ──── 日本語役職の抽出 ────

    @Test fun `Japanese job titles extracted and not misclassified as person name`() {
        val ceoResult = TextParser.parse("株式会社サンプル\n代表取締役社長\n山田 太郎")
        assertEquals("代表取締役社長", ceoResult.jobTitle)
        assertEquals("山田 太郎", ceoResult.personName)
        assertNotEquals("代表取締役社長", ceoResult.personName)

        val managerResult = TextParser.parse("株式会社サンプル\n営業部 部長\n佐藤 花子")
        assertEquals("営業部 部長", managerResult.jobTitle)
        assertEquals("佐藤 花子", managerResult.personName)
        assertNotEquals("営業部 部長", managerResult.personName)

        val engineerResult = TextParser.parse("株式会社サンプル\nシニアエンジニア\n鈴木 一郎")
        assertEquals("シニアエンジニア", engineerResult.jobTitle)
        assertEquals("鈴木 一郎", engineerResult.personName)
        assertNotEquals("シニアエンジニア", engineerResult.personName)
    }

    // ──── 日本語法人格の抽出 ────

    @Test fun `Japanese corporate legal entities extracted as company name`() {
        val assocResult = TextParser.parse("一般社団法人サンプル協会\n山田 太郎\ntaro@example.org")
        assertEquals("一般社団法人サンプル協会", assocResult.companyName)
        assertEquals("山田 太郎", assocResult.personName)

        val llcResult = TextParser.parse("合同会社テスト\n佐藤 花子\nhana@test.co.jp")
        assertEquals("合同会社テスト", llcResult.companyName)
        assertEquals("佐藤 花子", llcResult.personName)
    }

    // ──── 複数行の日本語住所連結 ────

    @Test fun `multi-line Japanese address joins postal code prefecture and building lines`() {
        val ocr = "山田 太郎\n株式会社サンプル\n〒100-0001\n東京都千代田区千代田1-1-1\nサンプルビル 5F\nTEL: 03-1234-5678"
        val result = TextParser.parse(ocr)
        assertEquals("〒100-0001 東京都千代田区千代田1-1-1 サンプルビル 5F", result.address)
        assertEquals("山田 太郎", result.personName)
        assertEquals("株式会社サンプル", result.companyName)
    }

    // ──── sanitizeAndMerge のハルシネーション検出・誤分類防御 ────

    @Test fun `sanitizeAndMerge rejects hallucinated email and phone and falls back`() {
        val rawText = "山田 太郎\n株式会社サンプル\nTEL: 03-1234-5678\ntaro@example.com"
        val fallback = TextParser.parse(rawText)
        val ai = TextParser.ParsedContact(
            personName = "山田 太郎",
            companyName = "株式会社サンプル",
            phone = "03-9999-0000",
            mobile = "090-8888-7777",
            email = "hallucinated@fake.example"
        )

        val merged = TextParser.sanitizeAndMerge(ai, fallback, rawText)
        assertEquals("taro@example.com", merged.email)
        assertEquals("03-1234-5678", merged.phone)
        assertEquals("", merged.mobile)
    }

    @Test fun `sanitizeAndMerge excludes FAX number placed in phone by AI`() {
        val rawText = "山田 太郎\nTEL: 03-1234-5678\nFAX: 03-1234-5679"
        val fallback = TextParser.parse(rawText)
        val ai = TextParser.ParsedContact(
            personName = "山田 太郎",
            phone = "03-1234-5679",
            mobile = "03-1234-5679"
        )

        val merged = TextParser.sanitizeAndMerge(ai, fallback, rawText)
        assertEquals("03-1234-5678", merged.phone)
        assertEquals("", merged.mobile)
    }

    @Test fun `sanitizeAndMerge moves Japanese mobile number from phone to mobile`() {
        val rawText = "山田 太郎\nTEL: 03-1234-5678\n090-1234-5678"
        val fallback = TextParser.ParsedContact(
            personName = "山田 太郎",
            phone = "03-1234-5678",
            mobile = ""
        )
        val ai = TextParser.ParsedContact(
            personName = "山田 太郎",
            phone = "090-1234-5678",
            mobile = ""
        )

        val merged = TextParser.sanitizeAndMerge(ai, fallback, rawText)
        assertEquals("03-1234-5678", merged.phone)
        assertEquals("090-1234-5678", merged.mobile)
    }

    @Test fun `sanitizeAndMerge rejects company or department name placed in personName`() {
        val rawText = "株式会社サンプル\n営業部\n山田 太郎"
        val fallback = TextParser.parse(rawText)

        val aiWithDepartment = TextParser.ParsedContact(
            personName = "営業部",
            companyName = "株式会社サンプル"
        )
        val mergedDept = TextParser.sanitizeAndMerge(aiWithDepartment, fallback, rawText)
        assertEquals("山田 太郎", mergedDept.personName)

        val aiWithCompany = TextParser.ParsedContact(
            personName = "株式会社サンプル",
            companyName = "株式会社サンプル"
        )
        val mergedComp = TextParser.sanitizeAndMerge(aiWithCompany, fallback, rawText)
        assertEquals("山田 太郎", mergedComp.personName)
    }

    @Test fun `sanitizeAndMerge validates phoneticName and normalizes Katakana to Hiragana`() {
        val rawText = "山田 太郎\nヤマダ タロウ\n株式会社サンプル"
        val fallback = TextParser.ParsedContact(
            personName = "山田 太郎",
            phoneticName = "やまだ たろう",
            companyName = "株式会社サンプル"
        )

        // 漢字を含むふりがなは棄却されフォールバックが採用される
        val aiWithKanji = TextParser.ParsedContact(
            personName = "山田 太郎",
            phoneticName = "山田 太郎",
            companyName = "株式会社サンプル"
        )
        assertEquals("やまだ たろう", TextParser.sanitizeAndMerge(aiWithKanji, fallback, rawText).phoneticName)

        // URL を含むふりがなは棄却される
        val emptyPhoneticFallback = fallback.copy(phoneticName = "")
        val aiWithUrl = TextParser.ParsedContact(
            personName = "山田 太郎",
            phoneticName = "https://example.com",
            companyName = "株式会社サンプル"
        )
        assertEquals("", TextParser.sanitizeAndMerge(aiWithUrl, emptyPhoneticFallback, rawText).phoneticName)

        // カタカナのふりがなはひらがなに正規化される
        val aiWithKatakana = TextParser.ParsedContact(
            personName = "山田 太郎",
            phoneticName = "ヤマダ タロウ",
            companyName = "株式会社サンプル"
        )
        assertEquals("やまだ たろう", TextParser.sanitizeAndMerge(aiWithKatakana, emptyPhoneticFallback, rawText).phoneticName)
    }

    @Test fun `sanitizeAndMerge rejects bare email domain placed in website`() {
        val rawText = "山田 太郎\ntaro@example.com"
        val fallback = TextParser.parse(rawText)
        val aiBareDomain = TextParser.ParsedContact(
            personName = "山田 太郎",
            email = "taro@example.com",
            website = "example.com"
        )

        val mergedBare = TextParser.sanitizeAndMerge(aiBareDomain, fallback, rawText)
        assertEquals("", mergedBare.website)

        // 明示的な URL 形式は保持される
        val aiExplicitUrl = aiBareDomain.copy(website = "https://example.com")
        val mergedExplicit = TextParser.sanitizeAndMerge(aiExplicitUrl, fallback, rawText)
        assertEquals("https://example.com", mergedExplicit.website)
    }
}
