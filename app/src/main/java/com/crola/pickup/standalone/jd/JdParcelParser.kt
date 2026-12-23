package com.crola.pickup.standalone.jd

import com.crola.pickup.core.JsonScan
import com.crola.pickup.core.PhoneTail
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.store.ParcelTime
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * Extracts JD Express & JD Mall parcels from official H5 JSON responses (both direct API
 * fetches and in-WebView XHR/fetch intercepted responses).
 *
 * Enforces the module's 3-day picked-up retention and 30-day general age cutoff.
 */
object JdParcelParser {

    private val WAYBILL_KEYS = listOf(
        "waybillCode", "waybillNo", "jdWaybillCode", "mailNo", "expressNo",
        "trackingNumber", "trackingNo", "deliveryId", "billCode", "waybill_code",
    )
    private val PICKUP_KEYS = listOf(
        "receiveCode", "pickupCode", "pickCode", "takeCode", "selfPickCode", "verifyCode",
        "signVerifyCode", "cabinetCode", "pickup_code", "pick_code", "take_code", "authCode",
    )
    private val STATION_KEYS = listOf(
        "stationName", "pickupStationName", "siteName", "cabinetName",
        "selfPickSiteName", "pickSiteName", "stationTitle", "deliveryStation",
    )
    private val ADDR_KEYS = listOf(
        "stationAddress", "cabinetAddress", "pickupAddress", "siteAddress", "selfPickAddress",
    )
    private val CARRIER_KEYS = listOf(
        "carrierName", "expressCompanyName", "logisticsCompany", "deliveryCompany",
        "carrier", "companyName", "cpName",
    )
    private val STATUS_KEYS = listOf(
        "waybillStatusName", "waybillStatusDesc", "statusName", "statusDesc",
        "orderStatusName", "stateName", "opeTitle", "stateDesc", "deliveryStatus",
    )
    private val TIME_KEYS = listOf(
        "opeTime", "updateTime", "modifyTime", "signTime", "receiveTime",
        "deliveryTime", "orderCreateTime", "dataSubmit", "createTime", "time",
    )
    private val PHONE_KEYS = listOf(
        "receiverMobile", "receiverPhone", "receiveMobile", "consigneeMobile",
        "mobile", "phone", "tel",
    )
    private val PICKUP_TEXT_RE = Regex("(?:取件码|提货码|自提码)[：:\\s为]*([0-9A-Za-z][0-9A-Za-z\\-]{1,15})")
    private val TRACKING_RE = Regex("^[A-Za-z0-9\\-]{8,32}$")
    private val PICKUP_RE = Regex("^[0-9A-Za-z][0-9A-Za-z\\-*#]{1,18}$")

    fun parseJson(rawText: String, uid: String, label: String, now: Long = System.currentTimeMillis()): List<Parcel> {
        val trimmed = rawText.trim()
        if (trimmed.length < 16) return emptyList()
        val out = LinkedHashMap<String, Parcel>()

        try {
            when {
                trimmed.startsWith("{") -> walk(JSONObject(trimmed), uid, label, now, out, 0)
                trimmed.startsWith("[") -> walkArray(JSONArray(trimmed), uid, label, now, out, 0)
            }
        } catch (_: Throwable) {
        }

        // Catch-all semantic scan for any unfamiliar JD Express H5 response shape.
        if (out.isEmpty()) {
            val scanned = JsonScan.scan(Apps.JD, trimmed)
            for (p in scanned.parcels) {
                val carrier = p.carrier.ifEmpty { inferCarrier(p.trackingNo) }
                val clean = buildValidatedParcel(
                    uid = uid,
                    label = label,
                    pickupCode = p.pickupCode,
                    trackingNo = p.trackingNo,
                    stationName = p.stationName,
                    stationAddress = p.stationAddress,
                    carrier = carrier,
                    status = p.status,
                    phoneTail = p.phoneTail,
                    shelf = p.shelf,
                    barcode = p.barcode,
                    eventTs = ParcelTime.eventTimeMs(p.raw, fallbackTs = now),
                    raw = p.raw,
                    now = now,
                ) ?: continue
                out.putIfAbsent(clean.key, clean)
            }
        }

        return out.values.toList()
    }

    private fun walkArray(
        arr: JSONArray,
        uid: String,
        label: String,
        now: Long,
        out: MutableMap<String, Parcel>,
        depth: Int,
    ) {
        if (depth > 10) return
        for (i in 0 until arr.length()) {
            when (val v = arr.opt(i)) {
                is JSONObject -> walk(v, uid, label, now, out, depth + 1)
                is JSONArray -> walkArray(v, uid, label, now, out, depth + 1)
            }
        }
    }

    private val FOLDED_CHILD_KEYS = setOf(
        "wlInfo", "logisticsInfo", "expressInfo", "waybillInfo",
        "cusBaseInfo", "orderBaseInfo", "extendProps",
        "traceList", "traces", "waybillTraceList", "opeList", "routeList", "traceInfos",
    )

    private fun walk(
        obj: JSONObject,
        uid: String,
        label: String,
        now: Long,
        out: MutableMap<String, Parcel>,
        depth: Int,
    ) {
        if (depth > 10) return
        val extracted = extractFromObject(obj, uid, label, now)
        if (extracted != null) {
            val prev = out[extracted.key]
            if (prev == null || (prev.pickupCode.isEmpty() && extracted.pickupCode.isNotEmpty())) {
                out[extracted.key] = extracted
            }
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (extracted != null && k in FOLDED_CHILD_KEYS) continue
            when (val v = obj.opt(k)) {
                is JSONObject -> walk(v, uid, label, now, out, depth + 1)
                is JSONArray -> walkArray(v, uid, label, now, out, depth + 1)
            }
        }
    }

    private fun extractFromObject(obj: JSONObject, uid: String, label: String, now: Long): Parcel? {
        val tracking = firstStr(obj, WAYBILL_KEYS).let { if (TRACKING_RE.matches(it)) it else "" }
        var pickup = cleanPickup(firstStr(obj, PICKUP_KEYS))
        var station = firstStr(obj, STATION_KEYS).take(80)
        val addr = firstStr(obj, ADDR_KEYS).take(120)
        var status = firstStr(obj, STATUS_KEYS).take(40)
        var carrier = firstStr(obj, CARRIER_KEYS).take(40)
        var traceTime = firstTimeMs(obj)
        var remarkText = obj.optString("opeRemark").ifEmpty { obj.optString("remark") }.trim()

        // Inspect nested logistics / trace blocks common in JD orderList & LOP searchOrder APIs.
        val nestedBlocks = listOfNotNull(
            obj.optJSONObject("wlInfo"),
            obj.optJSONObject("logisticsInfo"),
            obj.optJSONObject("expressInfo"),
            obj.optJSONObject("waybillInfo"),
            obj.optJSONObject("cusBaseInfo"),
            obj.optJSONObject("orderBaseInfo"),
            obj.optJSONObject("extendProps"),
        )
        for (wlObj in nestedBlocks) {
            if (pickup.isEmpty()) pickup = cleanPickup(firstStr(wlObj, PICKUP_KEYS))
            if (station.isEmpty()) station = firstStr(wlObj, STATION_KEYS).take(80)
            if (status.isEmpty()) status = firstStr(wlObj, STATUS_KEYS).take(40)
            if (carrier.isEmpty()) carrier = firstStr(wlObj, CARRIER_KEYS).take(40)
            if (remarkText.isEmpty()) {
                remarkText = wlObj.optString("opeRemark")
                    .ifEmpty { wlObj.optString("waitSelfMessage") }
                    .ifEmpty { wlObj.optString("content") }
                    .trim()
            }
            if (traceTime <= 0L) traceTime = firstTimeMs(wlObj)
            val subExt = wlObj.optJSONObject("extendProps")
            if (subExt != null) {
                if (pickup.isEmpty()) pickup = cleanPickup(firstStr(subExt, PICKUP_KEYS))
                if (remarkText.isEmpty()) remarkText = subExt.optString("waitSelfMessage").trim()
            }
        }

        val traceArr = obj.optJSONArray("traceList")
            ?: obj.optJSONArray("traces")
            ?: obj.optJSONArray("waybillTraceList")
            ?: obj.optJSONArray("opeList")
            ?: obj.optJSONArray("routeList")
            ?: obj.optJSONArray("traceInfos")
        val latestTrace = traceArr?.optJSONObject(0)
        if (latestTrace != null) {
            val trRemark = latestTrace.optString("opeRemark")
                .ifEmpty { latestTrace.optString("content") }
                .ifEmpty { latestTrace.optString("desc") }
                .trim()
            val trTitle = latestTrace.optString("opeTitle")
                .ifEmpty { latestTrace.optString("statusName") }
                .trim()
            if (remarkText.isEmpty()) remarkText = trRemark
            if (status.isEmpty() || status.all { it.isDigit() }) {
                status = deriveStatusFromText(trTitle, trRemark)
            }
            if (traceTime <= 0L) traceTime = firstTimeMs(latestTrace)
        }

        if (pickup.isEmpty() && remarkText.isNotEmpty()) {
            val m = PICKUP_TEXT_RE.find(remarkText)
            if (m != null) pickup = cleanPickup(m.groupValues[1])
        }
        if (status.isEmpty() && remarkText.isNotEmpty()) {
            status = deriveStatusFromText("", remarkText)
        }
        if (status.all { it.isDigit() }) status = ""

        // Exclude unpaid / cancelled JD e-commerce orders that carry no waybill or pickup code.
        if (status.contains("取消") || status.contains("待付款") || status.contains("等待付款")) {
            return null
        }

        // Must have either a valid pickupCode OR a real trackingNo with logistics context.
        if (pickup.isEmpty() && tracking.isEmpty()) return null
        if (carrier.isEmpty()) carrier = inferCarrier(tracking)
        if (pickup.isEmpty() && station.isEmpty() && status.isEmpty() && carrier.isEmpty()) return null

        val phoneTail = PhoneTail.tail(firstStr(obj, PHONE_KEYS))
        val raw = obj.toString().take(3000)
        val eventTs = if (traceTime > 0L) traceTime else ParcelTime.eventTimeMs(raw, fallbackTs = now)

        return buildValidatedParcel(
            uid = uid,
            label = label,
            pickupCode = pickup,
            trackingNo = tracking,
            stationName = station,
            stationAddress = addr,
            carrier = carrier,
            status = status,
            phoneTail = phoneTail,
            shelf = obj.optString("shelf").ifEmpty { obj.optString("shelfCode") }.trim().take(32),
            barcode = obj.optString("barcode").ifEmpty { tracking }.trim().take(120),
            eventTs = eventTs,
            raw = raw,
            now = now,
        )
    }

    private fun buildValidatedParcel(
        uid: String,
        label: String,
        pickupCode: String,
        trackingNo: String,
        stationName: String,
        stationAddress: String,
        carrier: String,
        status: String,
        phoneTail: String,
        shelf: String,
        barcode: String,
        eventTs: Long,
        raw: String,
        now: Long,
    ): Parcel? {
        if (pickupCode.isEmpty() && trackingNo.isEmpty()) return null
        val isPicked = status.contains("已签收") || status.contains("已取") ||
            status.contains("妥投") || status.contains("已完成") ||
            status.equals("SIGN", true) || status.equals("SIGNED", true)
        val normalizedStatus = if (status.contains("妥投") || status.contains("已完成")) "已签收" else status
        val isReady = !isPicked && pickupCode.isNotEmpty()
        if (isPicked && ParcelTime.isOlderThan(eventTs, ParcelTime.PICKED_RETENTION_MS, now)) return null
        if (!isReady && ParcelTime.isOlderThan(eventTs, ParcelTime.MAX_AGE_MS, now)) return null

        val key = if (trackingNo.isNotEmpty()) {
            "jd:$trackingNo"
        } else {
            "jd:" + sha1Hex("jd|$uid|$pickupCode|$stationName").take(20)
        }
        return Parcel(
            key = key,
            app = Apps.JD,
            accountUid = uid,
            accountLabel = label,
            pickupCode = pickupCode,
            barcode = barcode.ifEmpty { trackingNo },
            codeType = if (pickupCode.isNotEmpty()) "pickup_code" else "waybill",
            stationName = stationName,
            stationAddress = stationAddress,
            carrier = carrier,
            trackingNo = trackingNo,
            phoneTail = phoneTail,
            shelf = shelf,
            status = normalizedStatus.ifEmpty { if (pickupCode.isNotEmpty()) "待取件" else "运输中" },
            updatedAt = if (eventTs > 0L) eventTs else now,
            raw = raw,
        )
    }

    private fun deriveStatusFromText(title: String, remark: String): String {
        val combined = "$title $remark"
        return when {
            combined.contains("已签收") || combined.contains("已取件") || combined.contains("妥投") -> "已签收"
            combined.contains("待取件") || combined.contains("已存入") || combined.contains("代收") || combined.contains("取件码") -> "待取件"
            combined.contains("派送") || combined.contains("派件") -> "派送中"
            combined.contains("揽收") -> "已揽收"
            title.isNotEmpty() && !title.all { it.isDigit() } -> title.take(20)
            remark.isNotEmpty() -> "运输中"
            else -> ""
        }
    }

    private fun inferCarrier(tracking: String): String {
        val u = tracking.uppercase(Locale.ROOT)
        return when {
            u.startsWith("JD") -> "京东快递"
            u.startsWith("SF") -> "顺丰速运"
            u.startsWith("YT") -> "圆通速递"
            u.startsWith("JT") -> "极兔速递"
            else -> ""
        }
    }

    private fun cleanPickup(raw: String): String {
        var t = raw.trim()
        if (t.isEmpty() || t.equals("null", true)) return ""
        t = t.removePrefix("取件码").removePrefix("提货码").removePrefix("自提码").trim(' ', ':', '：')
        if (t.length !in 2..18) return ""
        if (t.length > 10 && t.all { it.isDigit() }) return ""
        return if (PICKUP_RE.matches(t) && t.any { it.isDigit() }) t else ""
    }

    private fun firstStr(o: JSONObject, keys: List<String>): String {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.opt(k)
            val s = when (v) {
                is String -> v.trim()
                is Number -> v.toString()
                else -> ""
            }
            if (s.isNotEmpty() && !s.equals("null", true)) return s
        }
        return ""
    }

    private fun firstTimeMs(o: JSONObject): Long {
        for (k in TIME_KEYS) {
            if (!o.has(k) || o.isNull(k)) continue
            val v = o.opt(k)
            when (v) {
                is Number -> {
                    val n = v.toLong()
                    if (n > 1_000_000_000_000L) return n
                    if (n > 1_000_000_000L) return n * 1000L
                }
                is String -> {
                    val n = v.trim().toLongOrNull()
                    if (n != null && n > 1_000_000_000_000L) return n
                    if (n != null && n > 1_000_000_000L) return n * 1000L
                    val parsed = ParcelTime.parseDateTime(v)
                    if (parsed > 0L) return parsed
                }
            }
        }
        return 0L
    }

    private fun sha1Hex(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        d.forEach { b -> sb.append(String.format(Locale.ROOT, "%02x", b)) }
        return sb.toString()
    }
}
