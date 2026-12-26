package com.crola.pickup.core

import com.crola.pickup.model.Parcel
import org.json.JSONArray
import org.json.JSONObject

/** Accept only scalar logistics fields. Masked values, state flags and login codes stay out. */
object ParcelFields {
    private val separators = Regex("""\s*[-‐‑‒–—－]\s*""")
    private val pickupLabel = Regex("""^(?:取件码|取货码|自提码|提货码|取件号|提取码|开柜码)[为是：:\s]*""")
    private val trailingNote = Regex("""\s*[（(][^)）]{1,10}[)）]$""")
    private val wrapperBrackets = Regex("""^[【\[「『“"']+|[】\]」』”"']+$""")
    private val spacedDigits = Regex("""^(\d{3,4})\s+(\d{3,4})$""")
    private val pickupShape = Regex("""[A-Za-z0-9][A-Za-z0-9#-]{1,17}""")
    private val pickupInText = Regex(
        """(?:取件码|提货码|取货码|自提码|开柜码|凭码|提取码)[为是：:\s【\[「『“"]*([0-9０-９]{3,4}\s+[0-9０-９]{3,4}|[0-9A-Za-z０-９Ａ-Ｚａ-ｚ][0-9A-Za-z０-９Ａ-Ｚａ-ｚ\-‐‑‒–—－#]{1,16})""",
    )
    private val pingPickupInText = Regex(
        """凭[：:\s【\[「『“"]*([A-Za-z0-9０-９Ａ-Ｚａ-ｚ]{1,3}(?:[\-‐‑‒–—－][A-Za-z0-9０-９Ａ-Ｚａ-ｚ]{1,6}){1,2}|[0-9０-９]{4,8})[】\]」』”"\s]*(?:及时|尽快|前往|到[^\s，。]{1,10})?(?:取件|提货|开柜|领取)""",
    )
    private val trackingShape = Regex("""[A-Za-z0-9][A-Za-z0-9-]{5,39}""")
    private val trackingLabel = Regex("""^(?:快递单号|物流单号|运单号|运单编号)[为是：:\s]*""")
    private val mobile = Regex("""1[3-9][0-9]{9}""")
    private val date = Regex("""20[0-9]{2}-[01]?[0-9]-[0-3]?[0-9]""")
    private val outbound = Regex("""(?i)(?:CS[A-Z0-9]{18}|dd[0-9]{20,32})""")
    private val trackingKeys = listOf(
        "tracking_number", "trackingNumber", "ertracking_number", "erTrackingNumber",
        "trackingNo", "tracking_no", "mailNo", "mail_no",
        "waybillNo", "waybillCode", "waybill_no", "waybill_number", "waybillNumber", "expressNo",
        "express_no", "logisticsNo", "logistics_no", "logisticsNumber", "billNo", "billCode",
    )
    private val pickupKeys = listOf(
        "pickupCode", "pickUpCode", "pick_code", "pickup_code", "pickCode", "takeCode", "take_code",
        "stationOrderPickUpCode", "stationOrderPickupCode", "selfPickCode", "cabinetCode", "collectCode",
        "deliveryCode",
    )

    private fun normalized(raw: String): String = buildString {
        for (c in raw.trim()) {
            when (c) {
                in '！'..'～' -> append(c - 0xFEE0)
                '\u3000' -> append(' ')
                '\u200b', '\ufeff' -> Unit
                else -> append(c)
            }
        }
    }

    fun pickup(raw: String): String {
        if (raw.isBlank() || raw.length > 80) return ""
        val trimmed = normalized(raw)
            .replaceFirst(pickupLabel, "")
            .replaceFirst(trailingNote, "")
            .replace(wrapperBrackets, "")
            .trim()
        val spaced = spacedDigits.matchEntire(trimmed)
        val s = if (spaced != null) {
            spaced.groupValues[1] + spaced.groupValues[2]
        } else {
            trimmed.replace(separators, "-")
        }
        if (!pickupShape.matches(s) || s.none(Char::isDigit) || s.endsWith('-') || "--" in s) return ""
        if (s.length > 10 && s.all(Char::isDigit) || date.matches(s) || outbound.matches(s)) return ""
        if (s.startsWith("need", true) || s.startsWith("null", true)) return ""
        return s
    }

    /** Extracts a validated pickup code from free-form logistics/trace prose (e.g. "取件码是 12-3-4567"). */
    fun extractPickupFromText(text: String): String {
        if (text.isBlank()) return ""
        for (m in pickupInText.findAll(text)) {
            val code = pickup(m.groupValues[1])
            if (code.isNotEmpty()) return code
        }
        for (m in pingPickupInText.findAll(text)) {
            val code = pickup(m.groupValues[1])
            if (code.isNotEmpty()) return code
        }
        return ""
    }

    /** Explicitly pasted by the user. Do not match identity, login, payment or conflicting notices. */
    fun noticeCode(text: String, tracking: String): String {
        if (text.isBlank() || text.length > 2048 ||
            Regex("验证码|动态码|登录|登入|密码|支付|银行|出库码|身份码|已取件|已出库|已领取|已取出").containsMatchIn(text)) return ""
        val value = normalized(text)
        val labelled = Regex("""(?:运单号|快递单号|物流单号|运单编号)[为是：:\s]*([A-Za-z0-9-]{6,39})""")
        if (labelled.findAll(value).any { !it.groupValues[1].equals(tracking, true) }) return ""
        val suffix = Regex("""(?:运单|快递|包裹|单号)尾号[为是：:\s]*([0-9]{4,8})""")
        if (suffix.findAll(value).any { !tracking.endsWith(it.groupValues[1], true) }) return ""
        val codes = (pickupInText.findAll(value) + pingPickupInText.findAll(value))
            .map { pickup(it.groupValues[1]) }.filter { it.isNotBlank() }.distinct().toList()
        val result = if (codes.isEmpty()) pickup(value) else codes.singleOrNull().orEmpty()
        return result.takeIf { it.length >= 3 && !it.equals(tracking, true) } ?: ""
    }

    private val stationInText = Regex(
        """(?:已由|已到达|存入|放至|放入|暂存至|在|到达)[【\[「\s]*([\u4e00-\u9fa5A-Za-z0-9()（）·\-]{2,28}(?:菜鸟驿站|多多驿站|兔喜生活|兔喜快递超市|妈妈驿站|丰巢快递柜|丰巢智能柜|丰巢柜|驿站|快递柜|代收点|自提点|快递超市))""",
    )

    /** Extracts a pickup station/cabinet name from trace prose when structured cabinet info is absent. */
    fun extractStationFromText(text: String): String {
        if (text.isBlank()) return ""
        val m = stationInText.find(text) ?: return ""
        return m.groupValues[1].trim('【', '】', '[', ']', '(', ')', '（', '）', ' ').take(40)
    }

    fun tracking(raw: String): String {
        if (raw.isBlank() || raw.length > 96) return ""
        val s = normalized(raw).replaceFirst(trackingLabel, "").replace(" ", "").uppercase()
        if (!trackingShape.matches(s) || s.none(Char::isDigit) || mobile.matches(s) ||
            date.matches(s) || outbound.matches(s) || s.all { it == '0' } || s.startsWith("NULL")
        ) return ""
        return s
    }

    private fun candidate(value: Any?, parse: (String) -> String, depth: Int = 0): String {
        if (depth > 3) return ""
        return when (value) {
            is String, is Int, is Long -> parse(value.toString())
            is JSONArray -> (0 until minOf(16, value.length())).firstNotNullOfOrNull {
                candidate(value.opt(it), parse, depth + 1).ifEmpty { null }
            }.orEmpty()
            is JSONObject -> listOf("value", "text", "pickupCode", "pickUpCode", "code", "codeStr", "codeNo")
                .firstNotNullOfOrNull { candidate(value.opt(it), parse, depth + 1).ifEmpty { null } }.orEmpty()
            else -> ""
        }
    }

    fun pickupValue(value: Any?): String = candidate(value, ::pickup)

    fun stationShelf(station: JSONObject?): String {
        if (station == null) return ""
        for (key in listOf("stationShelfMap", "shelfName", "guiGridNo", "shelf", "shelfCode")) {
            val raw = station.opt(key)
            val value = if (raw is JSONObject) raw.opt("text") ?: raw.opt("name") ?: raw.opt("value") else raw
            if (value is String || value is Number) {
                val text = value.toString().trim()
                if (text.isNotEmpty() && !text.equals("null", true)) return text.take(40)
            }
        }
        return ""
    }

    fun pickupFrom(obj: JSONObject?, keys: List<String> = pickupKeys): String =
        if (obj == null) "" else keys.firstNotNullOfOrNull { pickupValue(obj.opt(it)).ifEmpty { null } }.orEmpty()

    fun trackingFrom(obj: JSONObject?, keys: List<String> = trackingKeys): String =
        if (obj == null) "" else keys.firstNotNullOfOrNull {
            candidate(obj.opt(it), ::tracking).ifEmpty { null }
        }.orEmpty()

    fun awaitingPickup(status: String): Boolean {
        val s = status.trim()
        if (s.isEmpty()) return false
        val u = s.uppercase()
        if (u in setOf("ARRIVAL", "WAIT_PICKUP", "IN_STATION", "IN_CABINET", "AGENT_SIGN", "STA_INBOUND", "SH_INBOUND", "STATION_INBOUND")) {
            return true
        }
        if (s.contains("完成取件") || s.contains("已从") || s.contains("本人已签收") || s.contains("已取件") || s.contains("已取出")) {
            return false
        }
        return s.contains("待取") || s.contains("待领") || s.contains("请取件") ||
            s.contains("凭码") || s.contains("凭取件码") || s.contains("凭取货码") || s.contains("凭提货码") ||
            s.contains("已入柜") || s.contains("已到站") || s.contains("已暂存") || s.contains("已存放") ||
            s.contains("已放入") || s.contains("代收")
    }

    fun collected(status: String): Boolean {
        val s = status.trim()
        if (s.uppercase() in setOf("SIGN", "SIGNED", "STA_SIGN", "SH_SIGN", "SIGN_SUCCESS", "PICKED", "PICKED_UP", "COLLECTED", "DELIVERED")) return true
        if (s.contains("未签收") || s.contains("待签收") || s.contains("未取件") || s.contains("未领取")) return false
        return s.contains("已取") || s.contains("完成取件") || s.contains("已领取") || s.contains("已领走") ||
            (!awaitingPickup(s) && (s.contains("已签收") || s == "签收" || s == "取出"))
    }

    fun compatible(a: Parcel, b: Parcel): Boolean {
        if (a.trackingNo.isNotBlank() && b.trackingNo.isNotBlank()) {
            return a.trackingNo.equals(b.trackingNo, ignoreCase = true)
        }
        if (a.stationName.isNotBlank() && b.stationName.isNotBlank() && a.stationName != b.stationName) return false
        if (a.phoneTail.isNotBlank() && b.phoneTail.isNotBlank() && a.phoneTail != b.phoneTail) return false
        val code = a.pickupCode.filter { it.isLetterOrDigit() }
        return code.isNotEmpty() && code.equals(b.pickupCode.filter { it.isLetterOrDigit() }, true)
    }

    fun matchingParcel(rows: List<Parcel>, incoming: Parcel): Parcel? {
        if (incoming.trackingNo.isNotBlank()) {
            val byTrack = rows.filter { it.trackingNo.equals(incoming.trackingNo, true) }
            if (byTrack.isNotEmpty()) {
                return byTrack.maxWithOrNull(
                    compareBy<Parcel> { collected(it.status) }
                        .thenBy { it.app != "screen" }
                        .thenBy { it.pickupCode.isNotEmpty() }
                        .thenBy { it.updatedAt }
                )
            }
        }
        val compat = rows.filter { compatible(it, incoming) }
        if (compat.size == 1) return compat[0]
        if (compat.size > 1) {
            // Multiple rows represent the SAME physical parcel when they do not carry conflicting waybills
            // (e.g., cross-app PDD + Cainiao rows for one waybill, or repeated tracking-less echoes).
            // Distinct split shipments with different trackingNos still return null.
            val distinctTracks = compat.mapNotNull { it.trackingNo.trim().uppercase().ifEmpty { null } }.distinct()
            if (distinctTracks.size <= 1) {
                return compat.maxWithOrNull(
                    compareBy<Parcel> { collected(it.status) }
                        .thenBy { it.trackingNo.isNotBlank() }
                        .thenBy { it.app != "screen" }
                        .thenBy { it.updatedAt }
                )
            }
        }
        return null
    }

    /** Merge the station and order views of one account without losing later pickup data. */
    fun combine(rows: List<Parcel>): List<Parcel> {
        val byTrack = LinkedHashMap<Triple<String, String, String>, Parcel>()
        for (row in rows) {
            val id = if (row.trackingNo.isNotEmpty()) "tn:" + row.trackingNo.uppercase()
                else "code:${row.key}|${row.pickupCode}|${row.stationName}"
            val key = Triple(row.app, row.accountUid, id)
            val prev = byTrack[key]
            if (prev == null) {
                byTrack[key] = row
                continue
            }
            val completed = collected(prev.status) || collected(row.status)
            val fresh = row.updatedAt >= prev.updatedAt
            val replaceCode = row.pickupCode.isNotEmpty() && (prev.pickupCode.isEmpty() || fresh && !completed)
            val status = when {
                collected(prev.status) -> prev.status
                collected(row.status) -> row.status
                awaitingPickup(row.status) -> row.status
                awaitingPickup(prev.status) -> prev.status
                fresh && row.status.isNotEmpty() -> row.status
                else -> prev.status.ifEmpty { row.status }
            }
            byTrack[key] = prev.copy(
                pickupCode = if (replaceCode) row.pickupCode else prev.pickupCode,
                codeType = if (replaceCode) row.codeType.ifEmpty { prev.codeType } else prev.codeType,
                barcode = if (prev.barcode.isEmpty() || prev.barcode == prev.trackingNo)
                    row.barcode.ifEmpty { prev.barcode } else prev.barcode,
                stationName = prev.stationName.ifEmpty { row.stationName },
                stationAddress = prev.stationAddress.ifEmpty { row.stationAddress },
                carrier = prev.carrier.ifEmpty { row.carrier },
                phoneTail = prev.phoneTail.ifEmpty { row.phoneTail },
                shelf = prev.shelf.ifEmpty { row.shelf },
                status = status,
                updatedAt = maxOf(row.updatedAt, prev.updatedAt),
                raw = if (collected(row.status) && !collected(prev.status)) row.raw.ifEmpty { prev.raw }
                    else prev.raw.ifEmpty { row.raw },
                purchase = if (fresh) row.purchase.fill(prev.purchase) else prev.purchase.fill(row.purchase),
            )
        }
        return byTrack.values.toList()
    }
}
