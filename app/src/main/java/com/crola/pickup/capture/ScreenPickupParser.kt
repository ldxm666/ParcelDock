package com.crola.pickup.capture

import com.crola.pickup.core.PhoneTail
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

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
 * Cainiao, PDD, JD, Taobao, Fengchao, Tuxi, logistics detail pages, etc.) into structured
 * [Parcel] items — supporting BOTH pickup codes AND standalone tracking numbers without
 * misidentifying dates, phone numbers, prices, room numbers, or order IDs containing '-'.
 */
object ScreenPickupParser {

    // ── Pickup code patterns (tightened boundaries exclude '.', ':', '/') ─────────
    private val KEYWORD_CODE = Regex(
        """(?:取件码|提货码|取货码|凭码|开柜码|取件密码|取件凭证|提货凭证|驿站取件码|快递码)[：:\s为是【\[]*([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,6}){1,2}|\d{4}\s+\d{4}|[A-Za-z]?\d{4,8})(?![0-9A-Za-z-.:/])""",
    )
    private val PING_CODE_SUFFIX = Regex(
        """凭[：:\s]*([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,6}){1,2}|[A-Za-z]?\d{4,8})\s*(?:取件|提货|开柜|领取|到)""",
    )
    private val VERIFY_CODE = Regex(
        """验证码[：:\s为是]*([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,6}){1,2}|\d{4,8})(?![0-9A-Za-z-.:/])""",
    )
    private val KEYWORD_ONLY_END = Regex(
        """(?:取件码|提货码|取货码|开柜码|凭码|取件密码|提货凭证)[：:\s]*$""",
    )
    private val STANDALONE_CODE = Regex(
        """^([A-Za-z0-9]{1,3}(?:-[A-Za-z0-9]{1,6}){1,2}|[A-Za-z]?\d{4,8})$""",
    )

    private val HYPHEN_3PART = Regex(
        """(?<![0-9A-Za-z-.:/])([A-Za-z]{0,2}\d{1,3}-\d{1,3}-\d{2,6})(?![0-9A-Za-z-.:/])""",
    )
    private val HYPHEN_LETTER_2PART = Regex(
        """(?<![0-9A-Za-z-.:/])([A-Za-z]\d{0,2}-\d{3,6})(?![0-9A-Za-z-.:/])""",
    )
    private val HYPHEN_NUM_2PART = Regex(
        """(?<![0-9A-Za-z-.:/])(\d{1,3}-\d{3,6})(?![0-9A-Za-z-.:/])""",
    )

    // ── False-positive rejection patterns ─────────────────────────────────────────
    private val DATE_YYYY_M_D = Regex("""^(19|20)\d{2}-\d{1,2}-\d{1,2}$""")
    private val DATE_YYYY_MM_OR_MMDD = Regex("""^(19|20)\d{2}-(\d{1,2}|\d{4})$""")
    private val DATE_M_D = Regex("""^(0?[1-9]|1[0-2])-(0?[1-9]|[12]\d|3[01])$""")
    private val PHONE_HYPHEN = Regex(
        """^(0\d{2,3}-\d{5,8}|400-\d{3,4}-\d{3,4}|400-\d{6,8}|800-\d{3,4}-\d{3,4}|1[3-9]\d-\d{3,4}-\d{3,4}|1[3-9]\d-\d{4})$""",
    )
    private val ORDER_HYPHEN = Regex("""^\d{6}-\d{6,}$""")
    private val TECH_MODEL_PREFIX = Regex("""^(?:V|K|M|S|P|G|X|Q|R|T|I|E|U|H|N|W|Z)\d{0,2}-""", RegexOption.IGNORE_CASE)

    // ── Tracking number patterns (explicit keyword, prefixed alnum, numeric) ──────
    private val TRACKING_KEYWORD_RE = Regex(
        """(?<![订交支流退售商子凭回账对款充提核约工表清税保榜买])(?:快递单号|运单号|物流单号|运单编号|快递编号|快递号|物流编号|运单|单号|Waybill|Tracking(?:\s*No\.?)?)[：:\s#为是]*([A-Za-z]{0,4}\s*\d[\dA-Za-z\s]{8,22})""",
        RegexOption.IGNORE_CASE,
    )
    private val TRACKING_KEYWORD_END_RE = Regex(
        """(?<![订交支流退售商子凭回账对款充提核约工表清税保榜买])(?:快递单号|运单号|物流单号|运单编号|快递编号|快递号|物流编号|运单|单号)[：:\s]*$""",
    )
    private val TRACKING_PREFIXED = Regex(
        """(?<![A-Za-z0-9-.:/])((?:SF|YT|JT|ZX|JD[A-Z]{0,2}|ZTO|STO|YD|EMS|DPK|DB|DP|CN|TT|KYE|KY|ANE|YMDD|SXJD|HT|BS|ST)\d{10,16}|E[A-Z]\d{9}CN)(?![A-Za-z0-9-.:/])""",
        RegexOption.IGNORE_CASE,
    )
    private val TRACKING_DIGITS = Regex("""(?<![0-9A-Za-z-.:/])(\d{12,16})(?![0-9A-Za-z-.:/])""")
    private val TRACKING_GROUPED_DIGITS = Regex("""(?<![0-9A-Za-z-.:/])(\d{3,5}(?:\s+\d{3,5}){2,4})(?![0-9A-Za-z-.:/])""")

    private val KNOWN_NUMERIC_TRACKING_PREFIXES = setOf(
        "11", "12", "31", "38", "39", "41", "43", "46", "55",
        "73", "75", "77", "78", "79", "97", "98", "99",
    )
    private val STRONG_STANDALONE_TRACKING_PREFIXES = setOf(
        "43", "46", "73", "75", "77", "78", "79", "97", "98", "99",
    )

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
        "安能物流" to listOf("安能物流", "安能"),
        "百世快递" to listOf("百世快递", "百世"),
    )

    /** Strict station / pickup signals required before accepting keyword-less '-' codes. */
    private val PICKUP_CONTEXT_WORDS = listOf(
        "取件码", "提货码", "取货码", "开柜码", "凭码", "取件", "待取", "未取", "已取",
        "代收", "自提", "驿站", "菜鸟驿站", "多多驿站", "妈妈驿站", "丰巢", "兔喜",
        "快递柜", "智能柜", "自提柜", "蜜蜂箱", "速递易", "近邻宝", "货架", "入柜",
        "到站", "暂存", "已存放", "放至", "凭此码",
    )

    /** Broader courier / logistics context (used for tracking number detection, never bare '-' codes). */
    private val LOGISTICS_CONTEXT_WORDS = PICKUP_CONTEXT_WORDS + listOf(
        "快递", "包裹", "运单", "物流", "单号", "发货", "揽收", "派送", "签收",
        "菜鸟", "拼多多", "顺丰", "中通", "圆通", "韵达", "申通", "极兔", "京东", "邮政", "EMS", "德邦", "百世",
    )

    private val NON_PARCEL_OTP_WORDS = listOf(
        "登录", "注册", "银行", "转账", "支付", "交易", "改密", "找回密码", "切勿泄露", "本人操作",
    )

    /** Lines containing these terms are excluded from implicit (keyword-less) '-' pickup guessing. */
    private val IMPLICIT_LINE_EXCLUDE_WORDS = listOf(
        "订单号", "订单编号", "交易单号", "交易号", "支付单号", "商户单号", "流水号", "退款单号", "售后单号",
        "运单号", "快递单号", "物流单号", "运单编号",
        "客服", "热线", "电话", "致电", "拨打", "固话", "座机", "联系电话", "详询", "咨询",
        "营业时间", "工作时间", "服务时间", "下单时间", "发货时间", "签收时间", "创建时间", "预计",
        "版本", "型号", "规格", "满减", "优惠券", "立减", "到手价", "券后",
        "http://", "https://", "www.",
    )

    /** Lines containing these terms are never treated as implicit numeric tracking numbers. */
    private val NON_TRACKING_LINE_WORDS = listOf(
        "订单号", "订单编号", "交易号", "交易单号", "支付单号", "流水号", "商户单号", "退款单号", "售后单号",
        "身份证", "银行卡", "卡号", "账号", "用户ID", "UID", "电话", "手机", "客服", "热线", "余额", "金额",
    )

    private val ADDRESS_PREFIX_END = Regex(
        """(?:省|市|区|县|镇|乡|村|路|街|道|巷|弄|小区|花园|公寓|大厦|广场|栋|幢|座|单元|号楼|地址[：:]?|收货[：:]?|寄件[：:]?)\s*$""",
    )
    private val ADDRESS_OR_UNIT_SUFFIX_START = Regex(
        """^\s*(?:室|户|房|栋|幢|座|单元|楼|层|号|路|街|巷|弄|元|块|折|天|小时|分钟|秒|个工作日|件|kg|g|cm|mm|ml|L|V|W|Hz|GB|MB|KB|%|℃|年|月|日|点|时|分|:)""",
        RegexOption.IGNORE_CASE,
    )
    private val PRICE_PREFIX_END = Regex("""(?:¥|￥|满|减|立减|约|共|约合|优惠)\s*$""")
    private val STANDALONE_STRIP_NOISE = Regex(
        """(?:取件码|提货码|取货码|开柜码|待取件|未取件|已取件|已到站|复制|查看|详情|[：:【】\[\]()（）·•\s])""",
    )

    private val PICKED_WORDS = listOf("已取件", "已签收", "已取出", "已取走", "已领取", "已核销", "签收成功")
    private val TRANSIT_WORDS = listOf("运输中", "派送中", "正在派送", "已揽收", "已发货", "在途", "已发出", "待揽收")
    private val READY_WORDS = listOf(
        "待取件", "未取件", "待领取", "已到站", "已入柜", "在柜", "到达驿站", "可取件",
        "凭取件码", "请尽快取件", "暂存", "已存放", "请及时取件",
    )

    private data class CodeHit(val lineIndex: Int, val code: String, val confidence: Int)
    private data class TrackingHit(val lineIndex: Int, val trackingNo: String, val confidence: Int)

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
        val hasPickupContext = PICKUP_CONTEXT_WORDS.any { fullText.contains(it) }
        val hasLogisticsContext = LOGISTICS_CONTEXT_WORDS.any { fullText.contains(it, ignoreCase = true) }
        val hasOtpContext = NON_PARCEL_OTP_WORDS.any { fullText.contains(it) }

        // 1. Outbound / identity barcode detection (strictly separated: Cainiao vs PDD)
        val (cnOutbound, pddOutbound) = detectOutboundCodes(lines, fullText)

        // 2. Detect all validated tracking numbers across the screen FIRST so we:
        //    (a) never confuse tracking numbers with pickup codes,
        //    (b) attach them cleanly to pickup-code cards, and
        //    (c) record standalone tracking numbers even when no pickup code is present!
        val trackingHits = findTrackingHits(lines, hasLogisticsContext, cnOutbound, pddOutbound)
        val trackingSet = trackingHits.map { it.trackingNo.uppercase(Locale.ROOT) }.toHashSet()

        // 3. Detect pickup code occurrences with strict context & false-positive guards
        val codeHits = ArrayList<CodeHit>()
        val seenNormCodes = HashSet<String>()

        fun addCodeHit(idx: Int, rawCode: String, confidence: Int, explicit: Boolean) {
            val code = cleanCode(rawCode)
            if (!isValidPickupCode(code, explicit = explicit, hasPickupContext = hasPickupContext)) return
            if (code.equals(cnOutbound, ignoreCase = true) || code.equals(pddOutbound, ignoreCase = true)) return
            val norm = code.filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)
            if (norm in trackingSet) return
            if (seenNormCodes.add(norm)) {
                codeHits.add(CodeHit(idx, code, confidence))
            }
        }

        for (i in lines.indices) {
            val text = lines[i].text

            // Priority A: Explicit pickup-code keyword on same line ("取件码 12-3-4567", "凭 12-3456 取件")
            var lineHasExplicitKeyword = false
            for (m in KEYWORD_CODE.findAll(text)) {
                lineHasExplicitKeyword = true
                addCodeHit(i, m.groupValues[1], confidence = 4, explicit = true)
            }
            for (m in PING_CODE_SUFFIX.findAll(text)) {
                lineHasExplicitKeyword = true
                addCodeHit(i, m.groupValues[1], confidence = 4, explicit = true)
            }

            // Priority A2: Explicit keyword at end of line i, code alone on line i+1
            if (KEYWORD_ONLY_END.containsMatchIn(text) && i + 1 < lines.size) {
                val gap = lines[i + 1].top - lines[i].bottom
                if (gap <= maxOf(lines[i].height, lines[i + 1].height) * 3) {
                    val nextClean = lines[i + 1].text.replace(" ", "")
                    val sm = STANDALONE_CODE.find(nextClean)
                    if (sm != null) {
                        addCodeHit(i + 1, sm.groupValues[1], confidence = 4, explicit = true)
                    }
                }
            }

            // Priority B/C/D: Implicit (keyword-less) hyphenated codes — STRICTLY gated by
            // local station/pickup context + line/neighbor anti-false-positive exclusions.
            val localPickup = hasLocalPickupContext(lines, i)
            if (localPickup && !lineHasExplicitKeyword) {
                // Priority B: 3-part shelf code (12-3-4567, A1-2-304)
                for (m in HYPHEN_3PART.findAll(text)) {
                    val cand = cleanCode(m.groupValues[1])
                    val standalone = isStandaloneCodeLine(text, cand)
                    if (!isExcludedImplicitMatch(text, m.range, standalone) &&
                        isPlausibleImplicit3Part(cand, standalone, text)
                    ) {
                        addCodeHit(i, cand, confidence = 3, explicit = false)
                    }
                }
                // Priority C: Letter-prefixed 2-part shelf code (A2-108, B-3045)
                for (m in HYPHEN_LETTER_2PART.findAll(text)) {
                    val cand = cleanCode(m.groupValues[1])
                    val standalone = isStandaloneCodeLine(text, cand)
                    if (!isExcludedImplicitMatch(text, m.range, standalone) &&
                        isPlausibleImplicitLetter2Part(cand, standalone, text)
                    ) {
                        addCodeHit(i, cand, confidence = 2, explicit = false)
                    }
                }
                // Priority D: Numeric 2-part shelf code (12-3456) — only when clearly a shelf code
                for (m in HYPHEN_NUM_2PART.findAll(text)) {
                    val cand = cleanCode(m.groupValues[1])
                    val standalone = isStandaloneCodeLine(text, cand)
                    if (!isExcludedImplicitMatch(text, m.range, standalone) &&
                        isPlausibleImplicitNum2Part(cand, standalone, text)
                    ) {
                        addCodeHit(i, cand, confidence = 2, explicit = false)
                    }
                }
            }

            // Priority E: "验证码" only with strict local pickup context AND zero bank/login OTP words
            if (localPickup && !hasOtpContext && !lineHasExplicitKeyword) {
                for (m in VERIFY_CODE.findAll(text)) {
                    addCodeHit(i, m.groupValues[1], confidence = 1, explicit = true)
                }
            }
        }

        val parcels = ArrayList<Parcel>()
        val claimedTrackingNos = HashSet<String>()

        // 4. Build parcels for each pickup code hit, pairing with nearby tracking numbers
        for ((hitPos, hit) in codeHits.withIndex()) {
            val prevIdx = if (hitPos > 0) codeHits[hitPos - 1].lineIndex else -1
            val nextIdx = if (hitPos + 1 < codeHits.size) codeHits[hitPos + 1].lineIndex else lines.size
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
            val wStart = windowStart.coerceIn(0, lines.lastIndex)
            val wEnd = windowEnd.coerceIn(wStart, lines.lastIndex)
            val cardLines = lines.subList(wStart, wEnd + 1)
            val cardText = cardLines.joinToString("\n") { it.text }

            val matchedTrack = trackingHits
                .filter { it.lineIndex in wStart..wEnd && it.trackingNo !in claimedTrackingNos }
                .minByOrNull { kotlin.math.abs(it.lineIndex - hit.lineIndex) }
                ?: if (codeHits.size == 1) {
                    trackingHits.firstOrNull { it.trackingNo !in claimedTrackingNos }
                } else {
                    null
                }
            val tracking = matchedTrack?.trackingNo.orEmpty()
            if (tracking.isNotEmpty()) claimedTrackingNos.add(tracking)

            val (status, statusExplicit) = detectStatus(
                ownLineText = lines[hit.lineIndex].text,
                cardText = cardText,
                fallbackText = if (codeHits.size == 1) fullText else "",
                defaultStatus = "待取件",
            )
            val station = extractStation(cardText).ifEmpty {
                if (codeHits.size == 1) extractStation(fullText) else ""
            }
            val carrier = extractCarrier(cardText).ifEmpty {
                if (codeHits.size == 1) extractCarrier(fullText) else ""
            }.ifEmpty { inferCarrierFromTracking(tracking) }
            val phoneTail = extractPhoneTail(cardText).ifEmpty {
                if (codeHits.size == 1) extractPhoneTail(fullText) else ""
            }
            val shelf = SHELF_REGEX.find(cardText)?.groupValues?.get(1).orEmpty()

            val normCode = hit.code.filter { it.isLetterOrDigit() }.uppercase(Locale.ROOT)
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

        // 5. Phase 2: Standalone tracking numbers NOT already paired with a pickup code!
        val remainingTrackings = trackingHits.filter { it.trackingNo !in claimedTrackingNos }
        val allAnchors = (codeHits.map { it.lineIndex } + remainingTrackings.map { it.lineIndex }).distinct().sorted()
        for (th in remainingTrackings) {
            val anchorPos = allAnchors.indexOf(th.lineIndex)
            val prevAnchor = if (anchorPos > 0) allAnchors[anchorPos - 1] else -1
            val nextAnchor = if (anchorPos in 0 until allAnchors.lastIndex) allAnchors[anchorPos + 1] else lines.size
            val windowStart = if (prevAnchor >= 0) {
                ((prevAnchor + th.lineIndex) / 2) + 1
            } else {
                (th.lineIndex - 3).coerceAtLeast(0)
            }
            val windowEnd = if (nextAnchor < lines.size) {
                (th.lineIndex + nextAnchor) / 2
            } else {
                (th.lineIndex + 3).coerceAtMost(lines.lastIndex)
            }
            val wStart = windowStart.coerceIn(0, th.lineIndex)
            val wEnd = windowEnd.coerceIn(th.lineIndex, lines.lastIndex)
            val cardText = lines.subList(wStart, wEnd + 1).joinToString("\n") { it.text }
            val singleTrackOnly = parcels.isEmpty() && remainingTrackings.size == 1

            val (status, statusExplicit) = detectStatus(
                ownLineText = lines[th.lineIndex].text,
                cardText = cardText,
                fallbackText = if (singleTrackOnly) fullText else "",
                defaultStatus = "运输中",
            )
            val station = extractStation(cardText).ifEmpty {
                if (singleTrackOnly) extractStation(fullText) else ""
            }
            val carrier = extractCarrier(cardText).ifEmpty {
                if (singleTrackOnly) extractCarrier(fullText) else ""
            }.ifEmpty { inferCarrierFromTracking(th.trackingNo) }
            val phoneTail = extractPhoneTail(cardText).ifEmpty {
                if (singleTrackOnly) extractPhoneTail(fullText) else ""
            }

            val key = "screen:tr:" + sha1(th.trackingNo).take(20)
            val rawJson = JSONObject().apply {
                put("source", "screen_ocr_tracking")
                put("statusExplicit", statusExplicit)
                put("snippet", cardText.take(600))
            }.toString()

            parcels.add(
                Parcel(
                    key = key,
                    app = Apps.SCREEN,
                    accountUid = "screen:local",
                    accountLabel = "截屏识码",
                    pickupCode = "",
                    barcode = "",
                    codeType = "screen_tracking",
                    stationName = station,
                    stationAddress = "",
                    carrier = carrier,
                    trackingNo = th.trackingNo,
                    phoneTail = phoneTail,
                    shelf = "",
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

    // ── Local context & exclusion checks ──────────────────────────────────────────

    private fun hasLocalPickupContext(lines: List<OcrLine>, lineIndex: Int): Boolean {
        val from = (lineIndex - 3).coerceAtLeast(0)
        val to = (lineIndex + 3).coerceAtMost(lines.lastIndex)
        for (k in from..to) {
            val t = lines[k].text
            if (PICKUP_CONTEXT_WORDS.any { t.contains(it) }) return true
        }
        return false
    }

    private fun hasNearbyCarrierOrLogistics(lines: List<OcrLine>, lineIndex: Int): Boolean {
        val from = (lineIndex - 2).coerceAtLeast(0)
        val to = (lineIndex + 2).coerceAtMost(lines.lastIndex)
        for (k in from..to) {
            val t = lines[k].text
            if (extractCarrier(t).isNotEmpty()) return true
            if (t.contains("快递") || t.contains("运单") || t.contains("物流") || t.contains("单号") || t.contains("包裹")) {
                return true
            }
        }
        return false
    }

    private fun isStandaloneCodeLine(lineText: String, code: String): Boolean {
        val remainder = lineText
            .replace(code, "", ignoreCase = true)
            .replace(STANDALONE_STRIP_NOISE, "")
            .trim()
        return remainder.isEmpty()
    }

    private fun isStandaloneNumericLine(lineText: String, digits: String): Boolean {
        val remainder = lineText
            .replace(digits, "")
            .replace(Regex("""(?:复制|单号|运单|[：:·•\s])"""), "")
            .trim()
        return remainder.isEmpty()
    }

    private fun isExcludedImplicitMatch(text: String, range: IntRange, standalone: Boolean): Boolean {
        if (!standalone && IMPLICIT_LINE_EXCLUDE_WORDS.any { text.contains(it, ignoreCase = true) }) {
            return true
        }
        val prefix = text.substring(0, range.first)
        val suffix = text.substring((range.last + 1).coerceAtMost(text.length))
        if (PRICE_PREFIX_END.containsMatchIn(prefix)) return true
        if (ADDRESS_PREFIX_END.containsMatchIn(prefix)) return true
        if (ADDRESS_OR_UNIT_SUFFIX_START.containsMatchIn(suffix)) return true
        // Reject when immediately adjacent to time like "12-23 14:30" or "14:30 12-23"
        if (Regex("""^\s*\d{1,2}:\d{2}""").containsMatchIn(suffix)) return true
        if (Regex("""\d{1,2}:\d{2}\s*$""").containsMatchIn(prefix)) return true
        return false
    }

    private fun isPlausibleImplicit3Part(code: String, standalone: Boolean, lineText: String): Boolean {
        val parts = code.split('-')
        if (parts.size != 3) return false
        val p0 = parts[0]
        val p1 = parts[1]
        val p2 = parts[2]
        val totalDigits = code.count { it.isDigit() }
        if (totalDigits < 4) return false

        // Reject phone / hotline / year prefixes
        if (p0 == "400" || p0 == "800") return false
        if (p0.length == 4 && (p0.startsWith("19") || p0.startsWith("20"))) return false
        if (p0.startsWith("0") && p0.length >= 3) return false
        if (p0.length == 3 && p0[0] == '1' && p0[1] in '3'..'9' && totalDigits >= 10) return false

        // Reject YY-MM-DD (e.g. 26-12-23, 25-01-09) and HH-MM-SS (e.g. 14-30-05)
        val n0 = p0.toIntOrNull()
        val n1 = p1.toIntOrNull()
        val n2 = p2.toIntOrNull()
        if (n0 != null && n1 != null && n2 != null) {
            val looksLikeShortDate = n0 in 20..35 && n1 in 1..12 && n2 in 1..31 && p2.length <= 2
            if (looksLikeShortDate) return false
            val looksLikeClock = p0.length == 2 && p1.length == 2 && p2.length == 2 &&
                n0 in 0..23 && n1 in 0..59 && n2 in 0..59
            if (looksLikeClock && !standalone) return false
            // If line has residential address hint ("小区", "路", "街", "巷") and it's not standalone, reject
            if (!standalone && listOf("小区", "街道", "大道", "号楼", "单元", "花园", "公寓").any { lineText.contains(it) }) {
                return false
            }
        }
        return true
    }

    private fun isPlausibleImplicitLetter2Part(code: String, standalone: Boolean, lineText: String): Boolean {
        val parts = code.split('-')
        if (parts.size != 2) return false
        val p1 = parts[1]
        if (!p1.all { it.isDigit() } || p1.length !in 3..6) return false
        if (standalone) return true
        // In non-standalone prose, reject common device/product/model prefixes (K50-256, V1-2026, M2-1000)
        if (TECH_MODEL_PREFIX.containsMatchIn(code)) return false
        // Require either 4+ digit suffix or explicit shelf/cabinet/pickup word on the same line
        return p1.length >= 4 || listOf("货架", "快递柜", "取件", "驿站", "丰巢", "兔喜").any { lineText.contains(it) }
    }

    private fun isPlausibleImplicitNum2Part(code: String, standalone: Boolean, lineText: String): Boolean {
        val parts = code.split('-')
        if (parts.size != 2) return false
        val p0 = parts[0]
        val p1 = parts[1]
        if (!p0.all { it.isDigit() } || !p1.all { it.isDigit() }) return false
        // Reject area-code landlines (028-8723, 010-8888), hotlines (400-..., 800-...), mobile prefixes (138-0000)
        if (p0.startsWith("0") && p0.length >= 3) return false
        if (p0 == "400" || p0 == "800") return false
        if (p0.length == 3 && p0[0] == '1' && p0[1] in '3'..'9') return false
        // Reject short 3-digit tail unless it's a clean standalone badge line (prevents "100-200", "20-300", "3-102")
        if (p1.length < 4 && !standalone) return false
        if (p0.length + p1.length < 5) return false
        // Reject year-like tails (e.g. 12-2026, 20-2025)
        if (p1.length == 4 && (p1.startsWith("19") || p1.startsWith("20"))) return false
        // In non-standalone lines, require explicit station/pickup word on the SAME line
        if (!standalone && !PICKUP_CONTEXT_WORDS.any { lineText.contains(it) }) return false
        return true
    }

    // ── Tracking number detection ─────────────────────────────────────────────────

    private fun findTrackingHits(
        lines: List<OcrLine>,
        hasLogisticsContext: Boolean,
        cnOutbound: String,
        pddOutbound: String,
    ): List<TrackingHit> {
        val hits = ArrayList<TrackingHit>()
        val seen = HashSet<String>()

        fun addTrack(idx: Int, raw: String, confidence: Int, explicit: Boolean) {
            val clean = sanitizeTrackingCandidate(raw) ?: return
            if (!isValidTrackingNo(clean, explicit, cnOutbound, pddOutbound)) return
            if (seen.add(clean)) {
                hits.add(TrackingHit(idx, clean, confidence))
            }
        }

        for (i in lines.indices) {
            val text = lines[i].text

            // Priority 1: Explicit keyword ("运单号：460000000123456", "快递单号 YT0000000012345")
            for (m in TRACKING_KEYWORD_RE.findAll(text)) {
                addTrack(i, m.groupValues[1], confidence = 4, explicit = true)
            }
            if (TRACKING_KEYWORD_END_RE.containsMatchIn(text) && i + 1 < lines.size) {
                val gap = lines[i + 1].top - lines[i].bottom
                if (gap <= maxOf(lines[i].height, lines[i + 1].height) * 3) {
                    val nextClean = lines[i + 1].text.replace(Regex("""\s+"""), "")
                    if (Regex("""^[A-Za-z0-9]{10,22}$""").matches(nextClean)) {
                        addTrack(i + 1, nextClean, confidence = 4, explicit = true)
                    }
                }
            }

            // Skip lines explicitly labeled as order/payment/bank/phone numbers for implicit tracking
            val isNonTrackingLine = NON_TRACKING_LINE_WORDS.any { text.contains(it, ignoreCase = true) }

            // Priority 2: Known prefixed alphanumeric tracking numbers (SF/YT/JT/ZX/JD/DPK/ZTO/STO/YD/EMS...)
            if (!isNonTrackingLine) {
                for (m in TRACKING_PREFIXED.findAll(text)) {
                    addTrack(i, m.groupValues[1], confidence = 3, explicit = false)
                }
            }

            // Priority 3: Pure numeric tracking numbers (12..15 digits, e.g. 韵达15位/中通14位/申通15位/邮政13位/顺丰12位)
            val nearbyCarrier = hasNearbyCarrierOrLogistics(lines, i)
            if (!isNonTrackingLine) {
                for (m in TRACKING_DIGITS.findAll(text)) {
                    val v = m.groupValues[1]
                    val standaloneStrong = isStandaloneNumericLine(text, v) &&
                        v.length in 13..15 &&
                        v.substring(0, 2) in STRONG_STANDALONE_TRACKING_PREFIXES
                    if (((hasLogisticsContext || nearbyCarrier) && isPlausibleImplicitNumericTracking(v, nearbyCarrier)) ||
                        standaloneStrong
                    ) {
                        addTrack(i, v, confidence = if (nearbyCarrier) 3 else 2, explicit = false)
                    }
                }
                // Handle OCR space-grouped tracking numbers like "4600 0000 0123 456" when courier is nearby
                if (nearbyCarrier) {
                    for (m in TRACKING_GROUPED_DIGITS.findAll(text)) {
                        val compact = m.groupValues[1].replace(Regex("""\s+"""), "")
                        if (compact.length in 12..15 && isPlausibleImplicitNumericTracking(compact, nearbyCarrier = true)) {
                            addTrack(i, compact, confidence = 2, explicit = false)
                        }
                    }
                }
            }
        }
        return hits
    }

    private fun sanitizeTrackingCandidate(raw: String): String? {
        // Keep only the first contiguous alphanumeric run (allowing single spaces between digit groups)
        val trimmed = raw.trim()
        val sb = StringBuilder()
        var i = 0
        while (i < trimmed.length) {
            val ch = trimmed[i]
            when {
                ch.isLetterOrDigit() -> sb.append(ch.uppercaseChar())
                ch == ' ' && sb.isNotEmpty() && i + 1 < trimmed.length && trimmed[i + 1].isDigit() -> {
                    // Collapse OCR space inside a tracking number
                }
                else -> break
            }
            i++
        }
        val out = sb.toString()
        return out.takeIf { it.length in 10..22 }
    }

    private fun isValidTrackingNo(
        cand: String,
        explicit: Boolean,
        cnOutbound: String,
        pddOutbound: String,
    ): Boolean {
        if (cand.length !in 10..22) return false
        if (cand.equals(cnOutbound, ignoreCase = true) || cand.equals(pddOutbound, ignoreCase = true)) return false
        // Never mistake Cainiao CS... or PDD dd... outbound identity barcodes for tracking numbers
        if (cand.startsWith("CS") && cand.length >= 14) return false
        if (cand.startsWith("DD") && cand.length >= 20 && cand.drop(2).all { it.isDigit() }) return false
        val digits = cand.count { it.isDigit() }
        if (digits < 9) return false
        // Reject 11-digit Chinese mobile numbers & hotlines
        if (cand.all { it.isDigit() }) {
            if (cand.length == 11 && cand[0] == '1' && cand[1] in '3'..'9') return false
            if (cand.startsWith("400") || cand.startsWith("800") || cand.startsWith("95")) return false
            if (cand.all { it == cand[0] }) return false
            // Reject 13-digit Unix timestamps (16.../17.../18...)
            if (cand.length == 13 && (cand.startsWith("16") || cand.startsWith("17") || cand.startsWith("18"))) {
                return false
            }
            // Reject YYYYMMDDHHMM... timestamps
            if (cand.startsWith("202") && cand.length in 12..14) return false
            if (!explicit && cand.length !in 12..15) return false
        }
        return true
    }

    private fun isPlausibleImplicitNumericTracking(v: String, nearbyCarrier: Boolean): Boolean {
        if (v.length !in 12..15) return false
        if (v.all { it == v[0] }) return false
        if (v.startsWith("202") || v.startsWith("19") || v.startsWith("400") || v.startsWith("800")) return false
        if (v.length == 13 && (v.startsWith("16") || v.startsWith("17") || v.startsWith("18"))) return false
        if (v.length == 12) return nearbyCarrier
        val p2 = v.substring(0, 2)
        return p2 in KNOWN_NUMERIC_TRACKING_PREFIXES || nearbyCarrier
    }

    private fun inferCarrierFromTracking(tracking: String): String {
        val u = tracking.uppercase(Locale.ROOT)
        return when {
            u.isEmpty() -> ""
            u.startsWith("SF") -> "顺丰速运"
            u.startsWith("YT") -> "圆通速递"
            u.startsWith("JT") -> "极兔速递"
            u.startsWith("JD") -> "京东快递"
            u.startsWith("ZTO") -> "中通快递"
            u.startsWith("STO") -> "申通快递"
            u.startsWith("YD") -> "韵达快递"
            u.startsWith("DPK") || u.startsWith("DB") -> "德邦快递"
            u.startsWith("EMS") || Regex("^E[A-Z]\\d{9}CN$").matches(u) -> "邮政快递"
            u.startsWith("KYE") -> "跨越速运"
            u.startsWith("ANE") -> "安能物流"
            u.startsWith("CN") -> "菜鸟速递"
            else -> ""
        }
    }

    // ── Outbound / station / carrier / phone / status helpers ─────────────────────

    private fun detectOutboundCodes(lines: List<OcrLine>, fullText: String): Pair<String, String> {
        var cn = ""
        var pdd = ""
        val mentionsPdd = fullText.contains("拼多多") || fullText.contains("多多驿站") || fullText.contains("多多买菜")
        val mentionsCainiao = fullText.contains("菜鸟") || fullText.contains("裹裹") || fullText.contains("身份码")

        if (mentionsCainiao || fullText.contains("出库码")) {
            CAINIAO_IDENTITY_RE.find(fullText)?.let { cn = it.groupValues[1] }
        }
        PDD_IDENTITY_RE.find(fullText)?.let { pdd = it.groupValues[1].lowercase(Locale.ROOT) }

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
                    candidate.startsWith("CS", ignoreCase = true) -> if (cn.isEmpty()) cn = candidate.uppercase(Locale.ROOT)
                    mentionsPdd && !mentionsCainiao -> if (pdd.isEmpty()) pdd = candidate
                    mentionsCainiao && !mentionsPdd -> if (cn.isEmpty()) cn = candidate
                }
            }
        }
        return cn to pdd
    }

    private fun detectStatus(
        ownLineText: String,
        cardText: String,
        fallbackText: String,
        defaultStatus: String,
    ): Pair<String, Boolean> {
        fun scan(s: String): Pair<String, Boolean>? {
            if (s.isEmpty()) return null
            if (PICKED_WORDS.any { s.contains(it) }) return "已取件" to true
            if (READY_WORDS.any { s.contains(it) }) return "待取件" to true
            if (TRANSIT_WORDS.any { s.contains(it) }) return "运输中" to true
            return null
        }
        return scan(ownLineText) ?: scan(cardText) ?: scan(fallbackText) ?: (defaultStatus to false)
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
        // Only collapse 1-2 spaces around '-' between alphanumeric characters (e.g. "12 - 3 - 4567"),
        // never gluing prose separated by a dash (like "韵达快递 - 460000...").
        return sb.toString().replace(Regex("""(?<=[A-Za-z0-9])\s{1,2}-\s{1,2}(?=[A-Za-z0-9])"""), "-")
    }

    private fun cleanCode(raw: String): String =
        raw.replace(Regex("""\s+"""), "").trim('-').uppercase(Locale.ROOT)

    private fun isValidPickupCode(code: String, explicit: Boolean, hasPickupContext: Boolean): Boolean {
        if (code.length !in 4..14) return false
        if (DATE_YYYY_M_D.matches(code)) return false
        if (DATE_YYYY_MM_OR_MMDD.matches(code)) return false
        if (DATE_M_D.matches(code)) return false
        if (PHONE_HYPHEN.matches(code)) return false
        if (ORDER_HYPHEN.matches(code)) return false
        if (code.startsWith("202") && code.contains('-')) return false
        if (code.startsWith("19") && code.length >= 8 && code.contains('-')) return false
        if (code.startsWith("CS") && code.length >= 10) return false
        if (code.startsWith("DD") && code.length >= 12) return false
        if (TRACKING_PREFIXED.matches(code)) return false
        val digits = code.count { it.isDigit() }
        if (digits < 3) return false
        // Pure 9+ digit number, mobile, or hotline
        if (code.all { it.isDigit() } && (code.length >= 9 || code.startsWith("95") || code.startsWith("400") || code.startsWith("800"))) {
            return false
        }
        if (!explicit && !hasPickupContext) return false
        if (!explicit && digits < 4) return false
        return true
    }

    private fun sha1(text: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        val bytes = md.digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) sb.append(String.format(Locale.ROOT, "%02x", b))
        return sb.toString()
    }
}
