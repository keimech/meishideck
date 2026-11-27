package com.businesscard.scanner.ocr

import android.util.Patterns
import java.util.regex.Pattern

object TextParser {

    data class ParsedContact(
        val personName: String = "",
        val phoneticName: String = "",
        val companyName: String = "",
        val jobTitle: String = "",
        val phone: String = "",
        val mobile: String = "",
        val email: String = "",
        val website: String = "",
        val address: String = "",
        val handwrittenNote: String = "",
        val handwrittenDate: String = ""
    )

    // Matches phone numbers with optional country code, parentheses, separators
    private val PHONE_PATTERN = Pattern.compile(
        """(?:(?:\+|00)\d{1,3}[\s\-.])?(?:\(?\d{2,4}\)?[\s\-.])\d{2,4}[\s\-.]?\d{3,4}(?:[\s\-.]?\d{1,4})?"""
    )

    // FAX ラベル付きの番号を電話番号抽出より先に除外するためのパターン
    private val FAX_LABEL_PATTERN = Pattern.compile(
        """(?:^|(?<=[\s/・|]))(?:fax|facsimile|f|ファックス|ファクス)\s*[:：.\-]?\s*[\d\s\-()+.]{7,}""",
        Pattern.CASE_INSENSITIVE or Pattern.MULTILINE
    )

    // 携帯ラベル付き番号（M:, Mobile:, 携帯: など）
    private val MOBILE_LABEL_PATTERN = Pattern.compile(
        """(?:^|(?<=[\s/・|]))(?:m|mob|mobile|cell|携帯|携帯電話)\s*[:：.\-]\s*([\d\s\-()+.]{7,})""",
        Pattern.CASE_INSENSITIVE or Pattern.MULTILINE
    )

    // 固定・代表・直通電話ラベル付き番号（FAX は除外済み）
    private val PHONE_LABEL_PATTERN = Pattern.compile(
        """(?:^|(?<=[\s/・|]))(?:t|tel|ph|phone|direct|office|代表|直通|電話)\s*[:：.\-]\s*([\d\s\-()+.]{7,})""",
        Pattern.CASE_INSENSITIVE or Pattern.MULTILINE
    )

    private val EMAIL_PATTERN = Patterns.EMAIL_ADDRESS

    private val WEBSITE_PATTERN = Pattern.compile(
        """(?:https?://)?(?:www\.)?[a-zA-Z0-9][a-zA-Z0-9\-]{1,61}[a-zA-Z0-9]\.[a-zA-Z]{2,}(?:/\S*)?"""
    )

    private val JOB_TITLE_KEYWORDS = listOf(
        // English
        "ceo", "cto", "cfo", "coo", "cio", "cmo", "director", "manager", "engineer", "developer",
        "designer", "analyst", "consultant", "president", "founder", "owner",
        "sales", "marketing", "account", "executive", "officer", "head of",
        "senior", "junior", "lead", "principal", "associate", "coordinator",
        "specialist", "representative", "advisor", "partner", "vice president", "vp",
        "architect", "producer", "editor", "professor", "researcher",
        // Japanese
        "代表取締役", "取締役", "執行役員", "監査役", "社長", "副社長", "専務", "常務",
        "会長", "相談役", "顧問", "本部長", "事業部長", "部長", "次長", "課長", "係長",
        "主任", "室長", "所長", "支店長", "工場長", "店長", "院長", "理事長", "理事",
        "マネージャー", "マネジャー", "リーダー", "ディレクター", "プロデューサー",
        "エンジニア", "デザイナー", "コンサルタント", "アナリスト", "アーキテクト",
        "弁護士", "税理士", "公認会計士", "司法書士", "行政書士", "社会保険労務士",
        "医師", "歯科医師", "薬剤師", "教授", "准教授", "講師", "研究員"
    )

    private val COMPANY_INDICATORS = listOf(
        // English / Australian
        "pty", "ltd", "limited", "inc", "corp", "corporation", "llc", "co.",
        "group", "solutions", "services", "technologies", "consulting", "enterprises",
        "holdings", "international", "global", "australia", "pty ltd",
        // Chinese (Simplified & Traditional)
        "有限公司", "股份有限公司", "集团", "企业", "贸易", "科技",
        // Japanese
        "株式会社", "有限会社", "合同会社", "合資会社", "合名会社",
        "一般社団法人", "一般財団法人", "公益社団法人", "公益財団法人",
        "特定非営利活動法人", "npo法人", "医療法人", "学校法人", "社会福祉法人",
        "独立行政法人", "国立研究開発法人", "法律事務所", "会計事務所", "税理士法人",
        "監査法人", "大学", "研究所", "協会", "機構", "ホールディングス"
    )

    /** Returns a human-readable breakdown of how each piece of the raw OCR text was classified. */
    fun debugParse(frontText: String, backText: String = ""): String {
        val allText = "$frontText\n$backText"
        val lines = allText.lines().map { it.trim() }.filter { it.isNotBlank() }
        val sb = StringBuilder()

        sb.appendLine("Lines (${lines.size}):")
        lines.forEachIndexed { i, line -> sb.appendLine("  [$i] $line") }
        sb.appendLine()

        val email = extractEmail(allText)
        sb.appendLine("Email: ${email.ifBlank { "(none)" }}")

        val (phone, mobile) = extractPhones(allText)
        sb.appendLine("Phone: ${phone.ifBlank { "(none)" }}")
        sb.appendLine("Mobile: ${mobile.ifBlank { "(none)" }}")

        val website = extractWebsite(allText, email)
        sb.appendLine("Website: ${website.ifBlank { "(none)" }}")

        val address = extractAddress(lines)
        sb.appendLine("Address: ${address.ifBlank { "(none)" }}")

        val jobTitle = extractJobTitle(lines, address)
        sb.appendLine("Job title: ${jobTitle.ifBlank { "(none)" }}")

        val allPhones = (phone.lines() + mobile.lines()).filter { it.isNotBlank() }
        val (personName, companyName) = extractNameAndCompany(lines, email, allPhones, website, jobTitle, address)
        sb.appendLine("Name: ${personName.ifBlank { "(none)" }}")
        sb.appendLine("Company: ${companyName.ifBlank { "(none)" }}")
        sb.appendLine()

        val skipLines = (setOf(email, website, jobTitle, address) + allPhones).filter { it.isNotBlank() }
        val candidates = lines.filter { line ->
            skipLines.none { line.contains(it, ignoreCase = true) } &&
                !line.matches(DIGIT_RUN_PATTERN) &&
                line.length in 2..60
        }
        sb.appendLine("Name/company candidates (${candidates.size}):")
        if (candidates.isEmpty()) sb.appendLine("  (all lines were skipped)")
        candidates.forEach { sb.appendLine("  • $it") }
        sb.appendLine()
        sb.append("Skipped because matched phone/email/etc (${skipLines.size}): ${skipLines.joinToString(", ").ifBlank { "(none)" }}")

        return sb.toString()
    }

    /**
     * Gemini Nano による構造化抽出を優先しつつ、ハルシネーションや誤分類を
     * [sanitizeAndMerge] で検証し、ルールベース抽出と相互補完して返す。
     */
    suspend fun parseSmart(
        frontText: String,
        backText: String = "",
        geminiParser: GeminiContactParser? = null,
        annotatedFrontText: String = "",
        annotatedBackText: String = ""
    ): ParsedContact {
        val fallback = parse(frontText, backText)
        if (geminiParser != null) {
            val aiResult = geminiParser.parseWithGemini(
                frontText = frontText,
                backText = backText,
                annotatedFrontText = annotatedFrontText,
                annotatedBackText = annotatedBackText
            )
            if (aiResult != null) {
                return sanitizeAndMerge(aiResult, fallback, "$frontText\n$backText")
            }
        }
        return fallback
    }

    /**
     * AI 出力の妥当性を OCR 原文・ルール抽出結果と突き合わせて検証・正規化し、
     * 欠落項目をフォールバック結果で補完する。
     */
    internal fun sanitizeAndMerge(
        ai: ParsedContact,
        fallback: ParsedContact,
        rawText: String
    ): ParsedContact {
        val rawDigits = rawText.filter { it.isDigit() }
        val faxDigitsSet = extractFaxDigits(rawText)

        // 1. メールアドレス（OCR 原文に実在するか検証）
        val validEmail = ai.email.trim().takeIf { candidate ->
            candidate.isNotBlank() &&
                EMAIL_PATTERN.matcher(candidate).matches() &&
                rawText.contains(candidate, ignoreCase = true)
        } ?: fallback.email

        // 2. 電話番号・携帯番号（ハルシネーション除外・FAX 除外・日本携帯の再分類）
        val aiPhoneClean = sanitizePhoneCandidate(ai.phone, rawDigits, faxDigitsSet)
        val aiMobileClean = sanitizePhoneCandidate(ai.mobile, rawDigits, faxDigitsSet)

        var resolvedPhone = aiPhoneClean
        var resolvedMobile = aiMobileClean

        // AI が携帯番号を phone に入れた場合は mobile へ移動
        if (resolvedPhone.isNotBlank() && isMobile(resolvedPhone)) {
            if (resolvedMobile.isBlank()) resolvedMobile = resolvedPhone
            resolvedPhone = ""
        }
        if (resolvedPhone.isBlank()) resolvedPhone = fallback.phone
        if (resolvedMobile.isBlank()) resolvedMobile = fallback.mobile

        // 3. Web サイト（メールドメインの誤抽出を除外）
        val emailDomain = validEmail.substringAfter("@", "").lowercase()
        val validWebsite = ai.website.trim().takeIf { candidate ->
            if (candidate.isBlank()) return@takeIf false
            val lower = candidate.lowercase()
            if (lower.contains("@")) return@takeIf false
            if (emailDomain.isNotBlank() && lower == emailDomain && !lower.startsWith("www.") && !lower.contains("://")) {
                return@takeIf false
            }
            true
        } ?: fallback.website

        // 4. 会社名・氏名（誤分類の検出）
        val validCompany = ai.companyName.trim().takeIf { it.isNotBlank() && !it.contains("@") }
            ?: fallback.companyName

        val validPersonName = ai.personName.trim().takeIf { candidate ->
            if (candidate.isBlank()) return@takeIf false
            if (candidate.contains("@") || candidate.matches(DIGIT_RUN_PATTERN)) return@takeIf false
            val lower = candidate.lowercase()
            if (COMPANY_INDICATORS.any { lower.contains(it) }) return@takeIf false
            if (validCompany.isNotBlank() && candidate.equals(validCompany, ignoreCase = true)) return@takeIf false
            if (isPureDepartmentName(candidate)) return@takeIf false
            true
        } ?: fallback.personName

        // 5. ふりがな（URL/メール/会社名/漢字を含む誤出力を除外しひらがな化）
        val validPhonetic = ai.phoneticName.trim().let { candidate ->
            val converted = CjkUtils.katakanaToHiragana(candidate)
            val lower = converted.lowercase()
            val hasKanji = converted.any { it.code in 0x4E00..0x9FFF }
            val invalid = converted.isBlank() ||
                hasKanji ||
                lower.contains("@") ||
                lower.contains("http") ||
                lower.contains("www.") ||
                COMPANY_INDICATORS.any { lower.contains(it) } ||
                (validCompany.isNotBlank() && converted.equals(validCompany, ignoreCase = true))
            if (invalid) fallback.phoneticName else converted
        }

        // 6. 役職・住所・手書きメモ・日付
        val validJobTitle = ai.jobTitle.trim().takeIf {
            it.isNotBlank() && !it.contains("@") && it != validPersonName && it != validCompany
        } ?: fallback.jobTitle

        val validAddress = ai.address.trim().ifBlank { fallback.address }
        val validHandwrittenNote = ai.handwrittenNote.trim().ifBlank { fallback.handwrittenNote }
        val validHandwrittenDate = ai.handwrittenDate.trim().ifBlank { fallback.handwrittenDate }

        return ParsedContact(
            personName = validPersonName,
            phoneticName = validPhonetic,
            companyName = validCompany,
            jobTitle = validJobTitle,
            phone = resolvedPhone,
            mobile = resolvedMobile,
            email = validEmail,
            website = validWebsite,
            address = validAddress,
            handwrittenNote = validHandwrittenNote,
            handwrittenDate = validHandwrittenDate
        )
    }

    private fun extractFaxDigits(text: String): Set<String> {
        val result = mutableSetOf<String>()
        val matcher = FAX_LABEL_PATTERN.matcher(text)
        while (matcher.find()) {
            val digits = matcher.group().filter { it.isDigit() }
            if (digits.length >= 7) result.add(digits)
        }
        return result
    }

    private fun sanitizePhoneCandidate(
        candidate: String,
        rawDigits: String,
        faxDigitsSet: Set<String>
    ): String {
        val trimmed = trimToLastDigit(candidate.trim())
        val digits = trimmed.filter { it.isDigit() }
        if (!isValidPhoneDigitCount(digits.length)) return ""
        if (faxDigitsSet.any { it == digits || it.endsWith(digits) || digits.endsWith(it) }) return ""
        // OCR 原文に存在しない番号（ハルシネーション）を除外
        if (rawDigits.isNotEmpty() && !rawDigits.contains(digits.takeLast(7))) return ""
        return trimmed
    }

    private fun isPureDepartmentName(text: String): Boolean {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()
        return DEPARTMENT_INDICATORS.any { indicator ->
            lower.endsWith(indicator) || lower == indicator
        }
    }

    fun parse(frontText: String, backText: String = ""): ParsedContact {
        val allText = "$frontText\n$backText"
        val lines = allText.lines().map { it.trim() }.filter { it.isNotBlank() }

        val email = extractEmail(allText)
        val (phone, mobile) = extractPhones(allText)
        val website = extractWebsite(allText, email)
        val address = extractAddress(lines)
        val jobTitle = extractJobTitle(lines, address)
        val allPhones = (phone.lines() + mobile.lines()).filter { it.isNotBlank() }
        val (personName, companyName) = extractNameAndCompany(lines, email, allPhones, website, jobTitle, address)
        val phoneticName = extractPhoneticName(lines, personName, companyName)
        val handwrittenDate = extractHandwrittenDate(lines)
        val handwrittenNote = extractHandwrittenNote(
            lines,
            setOf(email, website, address, jobTitle, personName, companyName, phone, mobile)
        )

        return ParsedContact(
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
    }

    private fun extractEmail(text: String): String {
        val matcher = EMAIL_PATTERN.matcher(text)
        return if (matcher.find()) matcher.group() else ""
    }

    // Returns Pair(landlines, mobiles) — both as newline-joined strings (FAX excluded)
    private fun extractPhones(text: String): Pair<String, String> {
        val withoutIds = stripBusinessIdentifiers(text)
        val cleaned = FAX_LABEL_PATTERN.matcher(withoutIds).replaceAll(" ")

        val mobiles = mutableListOf<String>()
        val landlines = mutableListOf<String>()

        fun alreadyAdded(candidate: String): Boolean {
            val digits = candidate.filter { it.isDigit() }
            return (mobiles + landlines).any { existing ->
                val ed = existing.filter { it.isDigit() }
                ed == digits || ed.contains(digits) || digits.contains(ed)
            }
        }

        // 1. 携帯ラベル付き番号を最優先で mobile へ
        val mobileMatcher = MOBILE_LABEL_PATTERN.matcher(cleaned)
        while (mobileMatcher.find()) {
            val raw = mobileMatcher.group(1)?.trim() ?: continue
            val candidate = trimToLastDigit(raw)
            val digits = candidate.filter { it.isDigit() }
            if (isValidPhoneDigitCount(digits.length) && !alreadyAdded(candidate)) {
                mobiles.add(candidate)
            }
        }

        // 2. 電話ラベル付き番号（番号プレフィックスが携帯なら mobile へ分類）
        val labelMatcher = PHONE_LABEL_PATTERN.matcher(cleaned)
        while (labelMatcher.find()) {
            val raw = labelMatcher.group(1)?.trim() ?: continue
            val candidate = trimToLastDigit(raw)
            val digits = candidate.filter { it.isDigit() }
            if (isValidPhoneDigitCount(digits.length) && !alreadyAdded(candidate)) {
                if (isMobile(candidate)) mobiles.add(candidate) else landlines.add(candidate)
            }
        }

        // 3. ラベルなし電話番号
        val matcher = PHONE_PATTERN.matcher(cleaned)
        while (matcher.find()) {
            val candidate = trimToLastDigit(matcher.group().trim())
            val digits = candidate.filter { it.isDigit() }
            if (isValidPhoneDigitCount(digits.length) && !alreadyAdded(candidate)) {
                if (isMobile(candidate)) mobiles.add(candidate) else landlines.add(candidate)
            }
        }

        return Pair(landlines.joinToString("\n"), mobiles.joinToString("\n"))
    }

    private val DIGIT_RUN_PATTERN = Regex(""".*\d{3,}.*""")
    private val WHITESPACE = Regex("\\s+")
    private val ABN_PATTERN = Regex("""(?i)ABN\s*:?\s*\d[\d\s]{8,13}""")
    private val ACN_PATTERN = Regex("""(?i)ACN\s*:?\s*\d[\d\s]{6,10}""")
    private val BSB_PATTERN = Regex("""(?i)BSB\s*:?\s*\d[\d\s-]{5,9}""")
    private val TFN_PATTERN = Regex("""(?i)TFN\s*:?\s*\d[\d\s]{6,10}""")

    private fun stripBusinessIdentifiers(text: String): String = text
        .replace(ABN_PATTERN, "")
        .replace(ACN_PATTERN, "")
        .replace(BSB_PATTERN, "")
        .replace(TFN_PATTERN, "")

    private fun trimToLastDigit(s: String): String {
        val last = s.indexOfLast { it.isDigit() }
        return if (last >= 0) s.substring(0, last + 1).trim() else s
    }

    private fun isValidPhoneDigitCount(count: Int) = count in 7..15

    /**
     * クラウド Gemini API の解析結果を優先しつつ、欠落フィールドをローカル解析結果で補完する。
     * 注意: phoneticName はローカル簡易変換による英単語誤変換を防ぐため、クラウド側の結果をそのまま信頼する。
     */
    fun mergeWithCloudResult(
        cloud: ParsedContact,
        localFallback: ParsedContact
    ): ParsedContact {
        return ParsedContact(
            personName = cloud.personName.ifBlank { localFallback.personName },
            phoneticName = cloud.phoneticName,
            companyName = cloud.companyName.ifBlank { localFallback.companyName },
            jobTitle = cloud.jobTitle.ifBlank { localFallback.jobTitle },
            phone = cloud.phone.ifBlank { localFallback.phone },
            mobile = cloud.mobile.ifBlank { localFallback.mobile },
            email = cloud.email.ifBlank { localFallback.email },
            website = cloud.website.ifBlank { localFallback.website },
            address = cloud.address.ifBlank { localFallback.address },
            handwrittenNote = cloud.handwrittenNote.ifBlank { localFallback.handwrittenNote },
            handwrittenDate = cloud.handwrittenDate.ifBlank { localFallback.handwrittenDate }
        )
    }

    // 日本（090/080/070/+81 90/80/70）および豪州（04/+614）の携帯番号判定
    internal fun isMobile(number: String): Boolean {
        val digits = number.filter { it.isDigit() }
        return digits.startsWith("090") ||
            digits.startsWith("080") ||
            digits.startsWith("070") ||
            digits.startsWith("8190") ||
            digits.startsWith("8180") ||
            digits.startsWith("8170") ||
            digits.startsWith("04") ||
            digits.startsWith("614")
    }

    private fun extractWebsite(text: String, email: String): String {
        val emailLower = email.lowercase()
        val emailLocalPart = if (email.contains("@")) email.substringBefore("@").lowercase() else ""
        val emailDomain = if (email.contains("@")) email.substringAfter("@").lowercase() else ""

        val matcher = WEBSITE_PATTERN.matcher(text)
        while (matcher.find()) {
            val match = matcher.group()
            val matchLower = match.lowercase()
            if (matchLower.contains("@")) continue
            if (matchLower == emailLower) continue
            if (emailLocalPart.isNotBlank() && emailLocalPart.contains(matchLower)) continue
            if (matchLower == emailDomain && !matchLower.startsWith("www.") && !match.contains("://")) continue
            return match
        }
        return ""
    }

    private val JAPANESE_POSTAL_PATTERN = Pattern.compile("""〒?\s*\d{3}-\d{4}""")
    private val PREFECTURES = listOf(
        "東京都", "北海道", "京都府", "大阪府", "青森県", "岩手県", "宮城県", "秋田県", "山形県", "福島県",
        "茨城県", "栃木県", "群馬県", "埼玉県", "千葉県", "神奈川県", "新潟県", "富山県", "石川県", "福井県",
        "山梨県", "長野県", "岐阜県", "静岡県", "愛知県", "三重県", "滋賀県", "兵庫県", "奈良県", "和歌山県",
        "鳥取県", "島根県", "岡山県", "広島県", "山口県", "徳島県", "香川県", "愛媛県", "高知県", "福岡県",
        "佐賀県", "長崎県", "熊本県", "大分県", "宮崎県", "鹿児島県", "沖縄県"
    )

    private fun isBuildingOrFloorLine(line: String): Boolean {
        if (PHONE_LABEL_PATTERN.matcher(line).find() ||
            MOBILE_LABEL_PATTERN.matcher(line).find() ||
            FAX_LABEL_PATTERN.matcher(line).find() ||
            PHONE_PATTERN.matcher(line).find() ||
            EMAIL_PATTERN.matcher(line).find()
        ) return false
        return line.contains("ビル") || line.contains("タワー") || line.contains("階") ||
            line.contains("F") || line.contains("号室") || line.contains("館") ||
            line.contains("スクエア") || line.contains("センター") || line.contains("プラザ")
    }

    private fun extractAddress(lines: List<String>): String {
        val addressLines = mutableListOf<String>()

        val addressPatterns = listOf(
            Regex("""\d+\s+\w+.*(street|st|avenue|ave|road|rd|drive|dr|lane|ln|way|blvd|boulevard|court|ct|place|pl|suite|floor|fl)""", RegexOption.IGNORE_CASE),
            Regex("""(po box|p\.o\. box)\s*\d+""", RegexOption.IGNORE_CASE),
            Regex("""(nsw|vic|qld|wa|sa|tas|act|nt)\s*\d{4}""", RegexOption.IGNORE_CASE),
            Regex("""[a-zA-Z]{3,}.*\b\d{4}\b|\b\d{4}\b.*[a-zA-Z]{3,}""")
        )

        for (i in lines.indices) {
            val line = lines[i]
            val hasPostalCode = JAPANESE_POSTAL_PATTERN.matcher(line).find()
            val digitRatio = line.count { it.isDigit() }.toFloat() / line.length.coerceAtLeast(1)
            if (!hasPostalCode && digitRatio > 0.5f) continue
            if (PHONE_LABEL_PATTERN.matcher(line).find() ||
                MOBILE_LABEL_PATTERN.matcher(line).find() ||
                FAX_LABEL_PATTERN.matcher(line).find()
            ) continue
            if (!hasPostalCode && PHONE_PATTERN.matcher(line).find()) continue

            val hasPrefecture = PREFECTURES.any { line.contains(it) }
            val hasJpAddressKeywords = (line.contains("市") || line.contains("区") || line.contains("町") || line.contains("村")) &&
                (line.contains("丁目") || line.contains("番地") || line.contains("号") || line.contains("ビル") ||
                    line.contains("階") || line.contains("F") || line.contains("タワー") ||
                    Regex("""[0-9０-９]+-[0-9０-９]+""").containsMatchIn(line))

            if (hasPostalCode || hasPrefecture || hasJpAddressKeywords) {
                addressLines.add(line)
                // 郵便番号のみの行の次に都道府県行・さらにビル名行が続く場合を連結
                var nextIdx = i + 1
                while (nextIdx < lines.size && addressLines.size < 3) {
                    val nextLine = lines[nextIdx]
                    val nextIsPref = PREFECTURES.any { nextLine.contains(it) }
                    val nextIsBuilding = isBuildingOrFloorLine(nextLine)
                    if (nextIsPref || nextIsBuilding) {
                        addressLines.add(nextLine)
                        nextIdx++
                    } else {
                        break
                    }
                }
                return addressLines.joinToString(" ")
            }

            for (pattern in addressPatterns) {
                if (pattern.containsMatchIn(line)) return line
            }
        }
        return ""
    }

    private val DATE_PATTERN = Pattern.compile(
        """(\d{4}[-/年]\d{1,2}[-/月]\d{1,2}日?|\d{1,2}/\d{1,2}(?:/\d{2,4})?)"""
    )

    private fun extractHandwrittenDate(lines: List<String>): String {
        for (line in lines) {
            val matcher = DATE_PATTERN.matcher(line)
            if (matcher.find()) {
                return matcher.group(1) ?: line
            }
        }
        return ""
    }

    private fun extractHandwrittenNote(lines: List<String>, claimedLines: Set<String>): String {
        val notes = mutableListOf<String>()
        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isBlank()) continue
            val isClaimed = claimedLines.any { it.isNotBlank() && (trimmed.contains(it, ignoreCase = true) || it.contains(trimmed, ignoreCase = true)) }
            val isPhone = PHONE_PATTERN.matcher(trimmed).find() ||
                PHONE_LABEL_PATTERN.matcher(trimmed).find() ||
                MOBILE_LABEL_PATTERN.matcher(trimmed).find() ||
                FAX_LABEL_PATTERN.matcher(trimmed).find()
            val isEmail = EMAIL_PATTERN.matcher(trimmed).find()
            val isWebsite = WEBSITE_PATTERN.matcher(trimmed).find()

            if (!isClaimed && !isPhone && !isEmail && !isWebsite && trimmed.length > 5) {
                notes.add(trimmed)
            }
        }
        return notes.joinToString("\n")
    }

    private fun extractPhoneticName(lines: List<String>, personName: String, companyName: String = ""): String {
        if (personName.isBlank()) return ""

        val hasKanaOnly = personName.all { c ->
            c == ' ' || (c.code in 0x3040..0x309F) || (c.code in 0x30A0..0x30FF) || (c.code in 0xFF65..0xFF9F)
        }
        if (hasKanaOnly) {
            return CjkUtils.katakanaToHiragana(personName)
        }

        val excludeLower = COMPANY_INDICATORS + JOB_TITLE_KEYWORDS
        val companyLower = companyName.lowercase()

        for (line in lines) {
            if (line == personName || (companyName.isNotBlank() && line == companyName)) continue
            val trimmed = line.trim()
            val lower = trimmed.lowercase()
            if (excludeLower.any { lower.contains(it) }) continue

            val isKanaReading = trimmed.length in 2..20 && trimmed.all { c ->
                c == ' ' || (c.code in 0x3040..0x309F) || (c.code in 0x30A0..0x30FF)
            }
            if (isKanaReading && (trimmed.contains(" ") || trimmed.length in 2..8)) {
                val converted = CjkUtils.katakanaToHiragana(trimmed)
                if (converted != companyName && !COMPANY_INDICATORS.any { converted.contains(it) }) {
                    return converted
                }
            }
        }

        for (line in lines) {
            if (line == personName || (companyName.isNotBlank() && line == companyName)) continue
            val trimmed = line.trim()
            val lower = trimmed.lowercase()
            if (excludeLower.any { lower.contains(it) }) continue
            if (companyLower.isNotBlank() && companyLower.contains(lower)) continue

            val isRomajiName = trimmed.length in 3..25 &&
                trimmed.split(WHITESPACE).size in 1..3 &&
                trimmed.all { it.isLetter() || it == ' ' || it == '-' }

            val commonBusinessWords = setOf(
                "inc", "corp", "co", "ltd", "group", "solutions", "services",
                "tech", "global", "japan", "studio", "lab", "system", "systems", "company", "limited"
            )
            val words = lower.split(WHITESPACE)
            if (isRomajiName && words.size >= 2 && words.none { commonBusinessWords.contains(it) }) {
                val converted = CjkUtils.romajiToHiragana(trimmed)
                // 変換後にアルファベットが残る場合は日本語のローマ字読みではない（一般英単語）ため除外
                val isPureHiragana = converted.isNotBlank() && converted.all { c ->
                    c == ' ' || c == '-' || (c.code in 0x3040..0x309F)
                }
                if (isPureHiragana && converted != companyName && !COMPANY_INDICATORS.any { converted.contains(it) }) {
                    return converted
                }
            }
        }

        return ""
    }

    private fun extractJobTitle(lines: List<String>, addressLine: String = ""): String {
        for (line in lines) {
            if (addressLine.isNotBlank() && (line == addressLine || addressLine.contains(line))) continue
            val lower = line.lowercase()
            if (COMPANY_INDICATORS.any { lower.contains(it) }) continue
            if (JOB_TITLE_KEYWORDS.any { lower.contains(it) } && line.length < 60) {
                return line
            }
        }
        return ""
    }

    private fun extractNameAndCompany(
        lines: List<String>,
        email: String,
        phones: List<String>,
        website: String,
        jobTitle: String,
        address: String
    ): Pair<String, String> {
        val skipLines = (setOf(email, website, jobTitle, address) + phones)
            .filter { it.isNotBlank() }

        val rawCandidates = lines.filter { line ->
            skipLines.none { line.contains(it, ignoreCase = true) || it.contains(line, ignoreCase = true) } &&
                !FAX_LABEL_PATTERN.matcher(line).find() &&
                !line.matches(DIGIT_RUN_PATTERN) &&
                line.length in 2..60
        }

        val candidates = preprocessCjkCandidates(rawCandidates)

        var personName = ""
        var companyName = ""

        val nonCompanyCandidates = mutableListOf<String>()
        for (line in candidates) {
            val lower = line.lowercase()
            if (companyName.isEmpty() && COMPANY_INDICATORS.any { lower.contains(it) }) {
                companyName = line
            } else {
                nonCompanyCandidates.add(line)
            }
        }

        val nameCandidates = nonCompanyCandidates.filter { looksLikeName(it) }

        val cjkName = nameCandidates.firstOrNull { CjkUtils.containsCjk(it) }
        if (cjkName != null) {
            personName = cjkName
        } else if (nameCandidates.isNotEmpty()) {
            personName = nameCandidates.first()
        }

        if (companyName.isEmpty()) {
            val remainingForCompany = nonCompanyCandidates.filter { line ->
                line != personName &&
                    !looksLikeName(line) &&
                    line.length > 3
            }
            companyName = remainingForCompany.firstOrNull() ?: ""
        }

        return Pair(personName, companyName)
    }

    private fun preprocessCjkCandidates(lines: List<String>): List<String> {
        val result = mutableListOf<String>()
        var i = 0
        while (i < lines.size) {
            val current = lines[i].trim()
            val currentCjkCount = current.count { CjkUtils.isCjk(it) }
            val isCurrentPureCjk = currentCjkCount > 0 && current.all { it == ' ' || CjkUtils.isCjk(it) }

            if (i + 1 < lines.size && isCurrentPureCjk && currentCjkCount in 1..3) {
                val next = lines[i + 1].trim()
                val nextCjkCount = next.count { CjkUtils.isCjk(it) }
                val isNextPureCjk = nextCjkCount > 0 && next.all { it == ' ' || CjkUtils.isCjk(it) }
                val combinedCjkCount = currentCjkCount + nextCjkCount

                val isCompanyIndicator = COMPANY_INDICATORS.any {
                    current.lowercase().contains(it) || next.lowercase().contains(it)
                }

                if (isNextPureCjk && nextCjkCount in 1..3 && combinedCjkCount in 2..6 && !isCompanyIndicator) {
                    val normalizedMerged = "${current.replace(WHITESPACE, " ")} ${next.replace(WHITESPACE, " ")}".trim()
                    result.add(normalizedMerged)
                    i += 2
                    continue
                }
            }

            if (isCurrentPureCjk) {
                result.add(current.replace(WHITESPACE, " "))
            } else {
                result.add(current)
            }
            i++
        }
        return result
    }

    private val DEPARTMENT_INDICATORS = listOf(
        "部", "課", "係", "チーム", "室", "局", "本部", "支店", "営業所", "センター", "グループ", "事業部",
        "department", "division", "team", "section", "branch", "group", "office", "unit"
    )

    private fun looksLikeName(text: String): Boolean {
        val trimmed = text.trim()
        val lower = trimmed.lowercase()
        if (DEPARTMENT_INDICATORS.any { lower.contains(it) } ||
            COMPANY_INDICATORS.any { lower.contains(it) } ||
            JOB_TITLE_KEYWORDS.any { lower.contains(it) }
        ) {
            return false
        }
        val cjkCount = trimmed.count { CjkUtils.isCjk(it) }
        if (cjkCount in 1..6 && trimmed.all { it == ' ' || CjkUtils.isCjk(it) }) return true
        val words = trimmed.split(WHITESPACE)
        if (words.size !in 1..4) return false
        return words.all { word ->
            val clean = word.trimEnd(',', '.', ';', ':')
            clean.isNotEmpty() &&
                clean[0].isUpperCase() &&
                clean.all { it.isLetter() || it == '-' || it == '\'' }
        }
    }
}
