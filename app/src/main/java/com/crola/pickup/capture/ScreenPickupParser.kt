package com.crola.pickup.capture

import com.crola.pickup.core.PhoneTail
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import org.json.JSONObject
import java.security.MessageDigest

data class OcrLine(
    val text: String,
    val top: Int,
    val bottom: Int,
    val left: Int,
    val right: Int,
) {
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}

data class ScreenParseResult(
    val parcels: List<Parcel>,
    val cainiaoOutboundCode: String = "",
    val pddOutboundCode: String = "",
    val lineCount: Int = 0,
) {
    val hasAnything: Boolean
        get() = parcels.isNotEmpty() || cainiaoOutboundCode.isNotEmpty() || pddOutboundCode.isNotEmpty()
}

/**
 * Pure deterministic parser that turns on-device OCR lines from any screen (SMS, WeChat,
 * Cainiao, PDD, Fengchao, Tuxi, etc.) into structured [Parcel] items with pickup status,
 * plus optional channel-separated outbound barcodes (Cainiao vs PDD).
 */
object ScreenPickupParser {

    private val HYPHEN_3PART = Regex("""(?<![0-9A-Za-z-])([A-Za-z]{0,2}\d{1,3}-\d{1,3}-\d{1,6})(?![0-9A-Za-z-])""")
    private val HYPHEN_LETTER_2PART = Regex("""(?<![0-9A-Za-z-])([A-Za-z]\d{0,2}-\d{2,6})(?![0-9A-Za-z-])""")
    private val HYPHEN_NUM_2PART = Regex("""(?<![0-9A-Za-z-])(\d{1,3}-\d{3,6})(?![0-9A-Za-z-])""")

    private val KEYWORD_CODE = Regex(
        """(?:取件码|提货码|取货码|凭码|开柜码|快递码)[：:\s为是]*([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,6}){1,2}|\d{4}\s+\d{4}|[A-Za-z]?\d{4,8})""",
    )
    private val VERIFY_CODE = Regex(
        """验证码[：:\s为是]*([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,6}){1,2}|\d{4,8})""",
    )
    private val KEYWORD_ONLY_END = Regex("""(?:取件码|提货码|取货码|开柜码|凭码)[：:\s]*$""")
    private val STANDALONE_CODE = Regex("""^([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,6}){1,2}|[A-Za-z]?\d{4,8})$""")

    private val DATE_LIKE = Regex("""^(19|20)\d{2}-\d{1,2}-\d{1,2}$""")
    private val TIME_OR_SHORT_DATE = Regex("""^(0?[1-9]|1[0-2])-(0?[1-9]|[12]\d|3[01])$""")
    private val PHONE_HYPHEN = Regex("""^(0\d{2,3}-\d{7,8}|400-\d{3,4}-\d{3,4}|800-\d{3,4}-\d{3,4}|1[3-9]\d-\d{4}-\d{4})$""")

    private val TRACKING_PREFIXED = Regex(
        """(?<![A-Za-z0-9])((?:SF|YT|JT|JD|JDV|JDX|JDAP|ZTO|STO|YD|EMS|DB|CN|TT|KYE|ANE)[0-9A-Z]{8,20})(?![A-Za-z0-9])""",
        RegexOption.IGNORE_CASE,
    )
    private val TRACKING_DIGITS = Regex("""(?<!\d)(\d{12,18})(?!\d)""")

    private val MASKED_PHONE = Regex("""1[3-9]\d\*{3,4}\d{4}""")
    private val EXPLICIT_TAIL = Regex("""(?:尾号|手机尾号)[：:\s]*(\d{4})""")
    private val PLAIN_MOBILE = Regex("""(?<!\d)(1[3-9]\d{9})(?!\d)""")

    private val STATION_REGEX = Regex(
        """([\u4e00-\u9fa5A-Za-z0-9()（）·]{2,26}(?:菜鸟驿站|多多驿站|兔喜生活|兔喜快递超市|妈妈驿站|丰巢快递柜|丰巢智能柜|丰巢柜|智能快递柜|驿站|快递柜|快递超市|代收点|自提点|自提柜|蜜蜂箱|速递易|近邻宝))""",
    )
    private val BRACKET_STATION = Regex("""【([\u4e00-\u9fa5A-Za-z0-9·]{2,20})】""")
    private val SHELF_REGEX = Regex("""(\d{1,2}号?货架|\d{1,2}排\d{1,2}层|[A-Za-z]?\d{1,2}号?柜|\d{1,2}号?区)""")

    private val CAINIAO_IDENTITY_RE = Regex("""(?<![A-Za-z0-9])(CS[A-Za-z0-9]{14,24})(?![A-Za-z0-9])""")
    private val PDD_IDENTITY_RE = Regex("""(?<![A-Za-z0-9])(dd\d{20,32})(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
    private val OUTBOUND_CODE_RE = Regex("""(?:出库码|身份码|扫码取件|取件条码)[：:\s]*([A-Za-z0-9]{8,34})""")

    private val CARRIERS = listOf(
        "顺丰速运" to listOf("顺丰速运", "顺丰快递", "顺丰"),
        "中通快递" to listOf("中通快递", "中通"),
        "圆通速递" to listOf("圆通速递", "圆通快递", "圆通"),
        "韵达快递" to listOf("韵达快递", "韵达速递", "韵达"),
        "申通快递" to listOf("申通快递", "申通"),
        "极兔速递" to listOf("极兔速递", "极兔快递", "极兔"),
        "京东快递" to listOf("京东快递", "京东物流", "京东"),
        "邮政快递" to listOf("中国邮政", "邮政快递", "邮政包裹", "EMS"),
        "德邦快递" to listOf("德邦快递", "德邦物流", "德邦"),
        "菜鸟速递" to listOf("菜鸟速递", "丹鸟"),
        "跨越速运" to listOf("跨越速运"),
        "百世快递" to listOf("百世快递"),
    )

    private val PARCEL_CONTEXT_WORDS = listOf(
        "快递", "包裹", "驿站", "菜鸟", "丰巢", "兔喜", "妈妈驿站", "快递柜", "取件", "提货",
        "运单", "签收", "到站", "入柜", "拼多多", "多多驿站", "顺丰", "中通", "圆通", "韵达", "申通", "极兔", "京东", "邮政",
    )
    private val NON_PARCEL_OTP_WORDS = listOf(
        "登录", "注册", "银行", "转账", "支付", "交易", "改密", "找回密码", "切勿泄露", "本人操作",
    )

    private val PICKED_WORDS = listOf("已取件", "已签收", "已取出", "已取走", "已领取", "已核销", "签收成功")
    private val TRANSIT_WORDS = listOf("运输中", "派送中", "正在派送", "已揽收", "已发货", "在途")
    private val READY_WORDS = listOf(
        "待取件", "未取件", "待领取", "已到站", "已入柜", "在柜", "到达驿站", "可取件",
        "凭取件码", "请尽快取件", "暂存", "已存放", "请及时取件",
    )

    fun parse(rawLines: List<OcrLine>, now: Long = System.currentTimeMillis()): ScreenParseResult {
        if (rawLines.isEmpty()) return ScreenParseResult(emptyList(), lineCount = 0)
        val lines = rawLines
            .mapNotNull { l ->
                val cleaned = normalizeText(l.text)
                if (cleaned.isEmpty()) null else l.copy(text = cleaned)
            }
            .sortedWith(compareBy<OcrLine> { it.top }.thenBy { it.left })
        if (lines.isEmpty()) return ScreenParseResult(emptyList(), lineCount = 0)

        val fullText = lines.joinToString("\n") { it.text }
        val hasParcelContext = PARCEL_CONTEXT_WORDS.any { fullText.contains(it) }
        val hasOtpContext = NON_PARCEL_OTP_WORDS.any { fullText.contains(it) }

        // 1. Outbound / identity barcode detection (strictly separated: Cainiao vs PDD)
        val (cnOutbound, pddOutbound) = detectOutboundCodes(lines, fullText)

        // 2. Find candidate pickup code occurrences with their line index
        data class CodeHit(val lineIndex: Int, val code: String, val confidence: Int)
        val hits = ArrayList<CodeHit>()
        val seenNorm = HashSet<String>()

        fun addHit(idx: Int, rawCode: String, confidence: Int) {
            val code = cleanCode(rawCode)
            if (!isValidPickupCode(code, hasParcelContext)) return
            // Never mistake an outbound code for a pickup code.
            if (code.equals(cnOutbound, ignoreCase = true) || code.equals(pddOutbound, ignoreCase = true)) return
            val norm = code.filter { it.isLetterOrDigit() }.uppercase()
            if (seenNorm.add(norm)) {
                hits.add(CodeHit(idx, code, confidence))
            }
        }

        for (i in lines.indices) {
            val text = lines[i].text
            // Priority A: Explicit keyword ("取件码 12-3-4567" / "取件码：847291")
            for (m in KEYWORD_CODE.findAll(text)) {
                addHit(i, m.groupValues[1], 3)
            }
            // Priority A2: Keyword at end of line i, standalone code on line i+1
            if (KEYWORD_ONLY_END.containsMatchIn(text) && i + 1 < lines.size) {
                val gap = lines[i + 1].top - lines[i].bottom
                if (gap <= maxOf(lines[i].height, lines[i + 1].height) * 3) {
                    val nextClean = lines[i + 1].text.replace(" ", "")
                    val sm = STANDALONE_CODE.find(nextClean)
                    if (sm != null) addHit(i + 1, sm.groupValues[1], 3)
                }
            }
            // Priority B: 3-part hyphenated shelf code (12-3-4567, A1-2-304)
            for (m in HYPHEN_3PART.findAll(text)) {
                addHit(i, m.groupValues[1], 3)
            }
            // Priority C: Letter-prefixed 2-part code (A2-108, B-3045)
            for (m in HYPHEN_LETTER_2PART.findAll(text)) {
                addHit(i, m.groupValues[1], 2)
            }
            // Priority D: Numeric 2-part code (12-3456) when screen has parcel context
            if (hasParcelContext) {
                for (m in HYPHEN_NUM_2PART.findAll(text)) {
                    addHit(i, m.groupValues[1], 2)
                }
            }
            // Priority E: "验证码" only when parcel context is present AND no bank/login OTP markers
            if (hasParcelContext && !hasOtpContext) {
                for (m in VERIFY_CODE.findAll(text)) {
                    addHit(i, m.groupValues[1], 1)
                }
            }
        }

        if (hits.isEmpty()) {
            return ScreenParseResult(
                parcels = emptyList(),
                cainiaoOutboundCode = cnOutbound,
                pddOutboundCode = pddOutbound,
                lineCount = lines.size,
            )
        }

        // 3. Partition lines around each hit so multi-parcel screens assign each parcel its own
        //    station, carrier, trackingNo, and status without bleeding across cards.
        val parcels = ArrayList<Parcel>(hits.size)
        for ((hitPos, hit) in hits.withIndex()) {
            val prevIdx = if (hitPos > 0) hits[hitPos - 1].lineIndex else -1
            val nextIdx = if (hitPos + 1 < hits.size) hits[hitPos + 1].lineIndex else lines.size
            val windowStart = if (prevIdx >= 0) {
                ((prevIdx + hit.lineIndex) / 2) + 1
            } else {
                (hit.lineIndex - 5).coerceAtLeast(0)
            }
            val windowEnd = if (nextIdx < lines.size) {
                (hit.lineIndex + nextIdx) / 2
            } else {
                (hit.lineIndex + 6).coerceAtMost(lines.lastIndex)
            }
            val cardLines = lines.subList(
                windowStart.coerceIn(0, lines.lastIndex),
                (windowEnd + 1).coerceIn(1, lines.size),
            )
            val cardText = cardLines.joinToString("\n") { it.text }

            val (status, statusExplicit) = detectStatus(cardText, if (hits.size == 1) fullText else "")
            val station = extractStation(cardText).ifEmpty {
                if (hits.size == 1) extractStation(fullText) else ""
            }
            val carrier = extractCarrier(cardText).ifEmpty {
                if (hits.size == 1) extractCarrier(fullText) else ""
            }
            val tracking = extractTracking(cardText, hit.code)
            val phoneTail = extractPhoneTail(cardText).ifEmpty {
                if (hits.size == 1) extractPhoneTail(fullText) else ""
            }
            val shelf = SHELF_REGEX.find(cardText)?.groupValues?.get(1).orEmpty()

            val normCode = hit.code.filter { it.isLetterOrDigit() }.uppercase()
            val key = "screen:" + sha1("$normCode|$tracking").take(20)
            val rawJson = JSONObject().apply {
                put("source", "screen_ocr")
                put("statusExplicit", statusExplicit)
                put("snippet", cardText.take(600))
            }.toString()

            parcels.add(
                Parcel(
                    key = key,
                    app = Apps.SCREEN,
                    accountUid = "screen:local",
                    accountLabel = "截屏识码",
                    pickupCode = hit.code,
                    barcode = "",
                    codeType = "screen_ocr",
                    stationName = station,
                    stationAddress = "",
                    carrier = carrier,
                    trackingNo = tracking,
                    phoneTail = phoneTail,
                    shelf = shelf,
                    status = status,
                    updatedAt = now,
                    raw = rawJson,
                )
            )
        }

        return ScreenParseResult(
            parcels = parcels,
            cainiaoOutboundCode = cnOutbound,
            pddOutboundCode = pddOutbound,
            lineCount = lines.size,
        )
    }

    private fun detectOutboundCodes(lines: List<OcrLine>, fullText: String): Pair<String, String> {
        var cn = ""
        var pdd = ""
        val mentionsPdd = fullText.contains("拼多多") || fullText.contains("多多驿站") || fullText.contains("多多买菜")
        val mentionsCainiao = fullText.contains("菜鸟") || fullText.contains("裹裹") || fullText.contains("身份码")

        // Cainiao identity code always looks like CS + 14..24 alnum chars.
        if (mentionsCainiao || fullText.contains("出库码")) {
            CAINIAO_IDENTITY_RE.find(fullText)?.let { cn = it.groupValues[1] }
        }
        // PDD global station identity code starts with "dd" + 20..32 digits.
        PDD_IDENTITY_RE.find(fullText)?.let { pdd = it.groupValues[1].lowercase() }

        for (i in lines.indices) {
            val t = lines[i].text
            val m = OUTBOUND_CODE_RE.find(t)
            val candidate = when {
                m != null -> m.groupValues[1]
                (t.contains("出库码") || t.contains("身份码")) && i + 1 < lines.size -> {
                    val next = lines[i + 1].text.replace(" ", "")
                    if (Regex("^[A-Za-z0-9]{10,26}$").matches(next) && next.any { it.isDigit() }) next else ""
                }
                else -> ""
            }
            if (candidate.length >= 10 && !PHONE_HYPHEN.matches(candidate) && !PLAIN_MOBILE.matches(candidate)) {
                when {
                    candidate.startsWith("CS", ignoreCase = true) -> if (cn.isEmpty()) cn = candidate.uppercase()
                    mentionsPdd && !mentionsCainiao -> if (pdd.isEmpty()) pdd = candidate
                    mentionsCainiao && !mentionsPdd -> if (cn.isEmpty()) cn = candidate
                }
            }
        }
        return cn to pdd
    }

    private fun detectStatus(cardText: String, fallbackText: String): Pair<String, Boolean> {
        fun scan(s: String): Pair<String, Boolean>? {
            if (s.isEmpty()) return null
            if (PICKED_WORDS.any { s.contains(it) }) return "已取件" to true
            if (READY_WORDS.any { s.contains(it) }) return "待取件" to true
            if (TRANSIT_WORDS.any { s.contains(it) }) return "运输中" to true
            return null
        }
        return scan(cardText) ?: scan(fallbackText) ?: ("待取件" to false)
    }

    private fun extractStation(text: String): String {
        STATION_REGEX.find(text)?.let {
            val s = it.groupValues[1].trim('【', '】', '，', '。', ' ', '：', ':')
            if (s.length >= 3) return s.take(36)
        }
        BRACKET_STATION.find(text)?.let {
            val b = it.groupValues[1]
            if (listOf("驿站", "丰巢", "兔喜", "菜鸟", "快递", "代收", "自提", "蜜蜂", "妈妈").any { k -> b.contains(k) }) {
                return b.take(30)
            }
        }
        return ""
    }

    private fun extractCarrier(text: String): String {
        for ((canonical, aliases) in CARRIERS) {
            if (aliases.any { text.contains(it, ignoreCase = true) }) return canonical
        }
        return ""
    }

    private fun extractTracking(text: String, excludeCode: String): String {
        for (m in TRACKING_PREFIXED.findAll(text)) {
            val v = m.groupValues[1].uppercase()
            if (!v.equals(excludeCode, ignoreCase = true) && !v.startsWith("CS")) return v
        }
        for (m in TRACKING_DIGITS.findAll(text)) {
            val v = m.groupValues[1]
            if (v == excludeCode) continue
            // Skip Unix timestamps (13-digit 17... / 16...) and phone numbers
            if (v.length == 13 && (v.startsWith("16") || v.startsWith("17"))) continue
            return v
        }
        return ""
    }

    private fun extractPhoneTail(text: String): String {
        EXPLICIT_TAIL.find(text)?.let { return it.groupValues[1] }
        MASKED_PHONE.find(text)?.let {
            val t = PhoneTail.tail(it.value)
            if (t.isNotEmpty()) return t
        }
        PLAIN_MOBILE.find(text)?.let {
            val t = PhoneTail.tail(it.groupValues[1])
            if (t.isNotEmpty()) return t
        }
        return ""
    }

    private fun normalizeText(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw.trim()) {
            when (ch) {
                '—', '–', '－', '−', '﹣' -> sb.append('-')
                '：' -> sb.append(':')
                in '０'..'９' -> sb.append(('0'.code + (ch.code - '０'.code)).toChar())
                in 'Ａ'..'Ｚ' -> sb.append(('A'.code + (ch.code - 'Ａ'.code)).toChar())
                in 'ａ'..'ｚ' -> sb.append(('a'.code + (ch.code - 'ａ'.code)).toChar())
                else -> sb.append(ch)
            }
        }
        // Collapse spaces immediately around hyphens so "12 - 3 - 4567" becomes "12-3-4567"
        return sb.toString().replace(Regex("""\s*-\s*"""), "-")
    }

    private fun cleanCode(raw: String): String =
        raw.replace(Regex("""\s+"""), "").trim('-').uppercase()

    private fun isValidPickupCode(code: String, hasParcelContext: Boolean): Boolean {
        if (code.length !in 4..14) return false
        if (DATE_LIKE.matches(code)) return false
        if (TIME_OR_SHORT_DATE.matches(code)) return false
        if (PHONE_HYPHEN.matches(code)) return false
        if (code.startsWith("202") && code.contains('-')) return false
        if (code.startsWith("19") && code.length >= 8 && code.contains('-')) return false
        val digits = code.count { it.isDigit() }
        if (digits < 3) return false
        // Pure 11-digit mobile or hotline
        if (code.all { it.isDigit() } && (code.length >= 9 || code.startsWith("95") || code.startsWith("400"))) {
            return false
        }
        // Reject version numbers like 8-11-1207 or 1-0-0 unless parcel context exists
        if (!hasParcelContext && code.all { it.isDigit() } && code.length < 6) return false
        return true
    }

    private fun sha1(text: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format("%02x", b))
        return sb.toString()
    }
}
