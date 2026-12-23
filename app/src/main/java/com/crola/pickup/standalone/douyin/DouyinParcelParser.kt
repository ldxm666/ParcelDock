package com.crola.pickup.standalone.douyin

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
 * Extracts Douyin Mall parcels, logistics traces, and station pickup codes from official
 * Douyin / ByteDance E-commerce JSON responses (both direct H5 API fetches and in-WebView
 * XHR/fetch intercepted responses).
 *
 * Enforces 3-day picked-up retention and 30-day general age cutoff.
 */
object DouyinParcelParser {

    private val TRACK_KEYS = listOf(
        "tracking_no", "tracking_number", "track_no", "logistics_code", "express_no",
        "mail_no", "waybill_no", "waybill_code", "trackingNo", "trackingNumber",
        "trackNo", "logisticsCode", "expressNo", "waybillNo", "mailNo",
    )
    private val PICKUP_KEYS = listOf(
        "pick_code", "pickup_code", "take_code", "verify_code", "self_pick_code",
        "pickupCode", "pickCode", "takeCode", "verifyCode", "cabinet_code", "auth_code",
    )
    private val STATION_KEYS = listOf(
        "station_name", "pickup_station_name", "site_name", "cabinet_name",
        "stationName", "pickupStationName", "siteName", "cabinetName", "post_station_name",
    )
    private val ADDR_KEYS = listOf(
        "station_address", "pickup_address", "cabinet_address", "site_address",
        "stationAddress", "pickupAddress", "cabinetAddress",
    )
    private val CARRIER_KEYS = listOf(
        "company_name", "express_company", "express_company_name", "logistics_company",
        "logistics_company_name", "carrier_name", "companyName", "expressCompany",
        "logisticsCompany", "carrierName", "cp_name",
    )
    private val STATUS_KEYS = listOf(
        "logistics_status_desc", "status_desc", "state_desc", "order_status_desc",
        "logistics_state_desc", "delivery_status_desc", "logisticsStatusDesc",
        "statusDesc", "stateDesc", "orderStatusDesc", "status_text",
    )
    private val TIME_KEYS = listOf(
        "update_time", "logistics_time", "operate_time", "sign_time", "accept_time",
        "create_time", "pay_time", "updateTime", "operateTime", "time", "timestamp",
    )
    private val PHONE_KEYS = listOf(
        "receiver_tel", "receiver_phone", "receiver_mobile", "tel", "mobile", "phone",
    )
    private val PICKUP_TEXT_RE = Regex("(?:取件码|提货码|自提码)[：:\\s为]*([0-9A-Za-z][0-9A-Za-z\\-]{1,15})")
    private val TRACKING_RE = Regex("^[A-Za-z0-9\\-]{8,32}$")
    private val PICKUP_RE = Regex("^[0-9A-Za-z][0-9A-Za-z\\-*#]{1,18}$")

    /** Extracts shipped/active order IDs from Douyin order list JSON so logisticsDetail can be queried. */
    fun extractOrderIds(rawText: String): List<String> {
        val out = LinkedHashSet<String>()
        try {
            val trimmed = rawText.trim()
            if (trimmed.startsWith("{")) {
                collectOrderIds(JSONObject(trimmed), out, 0)
            } else if (trimmed.startsWith("[")) {
                collectOrderIdsArray(JSONArray(trimmed), out, 0)
            }
        } catch (_: Throwable) {
        }
        return out.toList().take(25)
    }

    private fun collectOrderIdsArray(arr: JSONArray, out: MutableSet<String>, depth: Int) {
        if (depth > 8 || out.size >= 25) return
        for (i in 0 until arr.length()) {
            when (val v = arr.opt(i)) {
                is JSONObject -> collectOrderIds(v, out, depth + 1)
                is JSONArray -> collectOrderIdsArray(v, out, depth + 1)
            }
        }
    }

    private fun collectOrderIds(obj: JSONObject, out: MutableSet<String>, depth: Int) {
        if (depth > 12 || out.size >= 25) return
        val oid = obj.optString("order_id")
            .ifEmpty { obj.optString("shop_order_id") }
            .ifEmpty { obj.optString("main_order_id") }
            .ifEmpty { obj.optString("biz_order_id") }
            .ifEmpty { obj.optString("orderId") }
            .trim()
        if (oid.length in 10..32 && oid.all { it.isDigit() }) {
            val stDesc = firstStr(obj, STATUS_KEYS)
            if (!stDesc.contains("待付款") && !stDesc.contains("已取消") && !stDesc.contains("已关闭")) {
                out.add(oid)
            }
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            when (val v = obj.opt(k)) {
                is JSONObject -> collectOrderIds(v, out, depth + 1)
                is JSONArray -> collectOrderIdsArray(v, out, depth + 1)
                is String -> {
                    val s = v.trim()
                    if (s.length in 16..60_000 && (s.startsWith("{") || s.startsWith("[")) && s.contains("order_id")) {
                        runCatching {
                            if (s.startsWith("{")) collectOrderIds(JSONObject(s), out, depth + 1)
                            else collectOrderIdsArray(JSONArray(s), out, depth + 1)
                        }
                    }
                }
            }
        }
    }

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

        if (out.isEmpty()) {
            val scanned = JsonScan.scan(Apps.DOUYIN, trimmed)
            for (p in scanned.parcels) {
                val clean = buildValidatedParcel(
                    uid = uid,
                    label = label,
                    pickupCode = p.pickupCode,
                    trackingNo = p.trackingNo,
                    stationName = p.stationName,
                    stationAddress = p.stationAddress,
                    carrier = p.carrier,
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
        "logistics_info", "express_info", "logisticsInfo", "track_info", "package_info",
        "track_list", "tracks", "traces",
    )

    private fun walk(
        obj: JSONObject,
        uid: String,
        label: String,
        now: Long,
        out: MutableMap<String, Parcel>,
        depth: Int,
    ) {
        if (depth > 14) return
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
                is String -> {
                    val s = v.trim()
                    if (s.length in 24..60_000 && (s.startsWith("{") || s.startsWith("[")) &&
                        (s.contains("tracking") || s.contains("track_no") || s.contains("logistics") ||
                            s.contains("waybill") || s.contains("express") || s.contains("mail_no") ||
                            s.contains("pick_code") || s.contains("pickup") || s.contains("取件码") || s.contains("提货码"))
                    ) {
                        runCatching {
                            if (s.startsWith("{")) walk(JSONObject(s), uid, label, now, out, depth + 1)
                            else walkArray(JSONArray(s), uid, label, now, out, depth + 1)
                        }
                    }
                }
            }
        }
    }

    private fun extractFromObject(obj: JSONObject, uid: String, label: String, now: Long): Parcel? {
        var tracking = firstStr(obj, TRACK_KEYS).let { if (TRACKING_RE.matches(it)) it else "" }
        var pickup = cleanPickup(firstStr(obj, PICKUP_KEYS))
        var station = firstStr(obj, STATION_KEYS).take(80)
        val addr = firstStr(obj, ADDR_KEYS).take(120)
        var carrier = firstStr(obj, CARRIER_KEYS).take(40)
        var status = firstStr(obj, STATUS_KEYS).take(40)
        var traceTime = firstTimeMs(obj)
        var latestText = obj.optString("logistics_text")
            .ifEmpty { obj.optString("track_desc") }
            .ifEmpty { obj.optString("context") }
            .ifEmpty { obj.optString("desc") }
            .trim()

        // Inspect nested logistics object (e.g. logistics_info / express_info / track_info)
        val logObj = obj.optJSONObject("logistics_info")
            ?: obj.optJSONObject("express_info")
            ?: obj.optJSONObject("logisticsInfo")
            ?: obj.optJSONObject("track_info")
            ?: obj.optJSONObject("package_info")
        if (logObj != null) {
            if (tracking.isEmpty()) tracking = firstStr(logObj, TRACK_KEYS).let { if (TRACKING_RE.matches(it)) it else "" }
            if (pickup.isEmpty()) pickup = cleanPickup(firstStr(logObj, PICKUP_KEYS))
            if (station.isEmpty()) station = firstStr(logObj, STATION_KEYS).take(80)
            if (carrier.isEmpty()) carrier = firstStr(logObj, CARRIER_KEYS).take(40)
            if (status.isEmpty()) status = firstStr(logObj, STATUS_KEYS).take(40)
            if (traceTime <= 0L) traceTime = firstTimeMs(logObj)
        }

        // Inspect logistics trace array (tracks / track_list / traces / logistics_list)
        val traceArr = obj.optJSONArray("track_list")
            ?: obj.optJSONArray("tracks")
            ?: obj.optJSONArray("traces")
            ?: logObj?.optJSONArray("track_list")
            ?: logObj?.optJSONArray("tracks")
        val latest = traceArr?.optJSONObject(0)
        if (latest != null) {
            val tDesc = latest.optString("context")
                .ifEmpty { latest.optString("desc") }
                .ifEmpty { latest.optString("info") }
                .ifEmpty { latest.optString("text") }
                .trim()
            val tTitle = latest.optString("status_desc")
                .ifEmpty { latest.optString("state_desc") }
                .ifEmpty { latest.optString("title") }
                .trim()
            if (tDesc.isNotEmpty()) latestText = tDesc
            if (status.isEmpty() || status.all { it.isDigit() }) {
                status = deriveStatusFromText(tTitle, tDesc)
            }
            if (traceTime <= 0L) traceTime = firstTimeMs(latest)
        }

        if (pickup.isEmpty() && latestText.isNotEmpty()) {
            val m = PICKUP_TEXT_RE.find(latestText)
            if (m != null) pickup = cleanPickup(m.groupValues[1])
        }
        if (status.isEmpty() && latestText.isNotEmpty()) {
            status = deriveStatusFromText("", latestText)
        }
        if (status.all { it.isDigit() }) status = ""

        if (status.contains("待付款") || status.contains("已取消") || status.contains("已关闭")) return null
        if (pickup.isEmpty() && tracking.isEmpty()) return null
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
            shelf = obj.optString("shelf").ifEmpty { obj.optString("shelf_code") }.trim().take(32),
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
            status.contains("签收") || status.equals("SIGN", true) || status.equals("SIGNED", true)
        val isReady = !isPicked && pickupCode.isNotEmpty()
        if (isPicked && ParcelTime.isOlderThan(eventTs, ParcelTime.PICKED_RETENTION_MS, now)) return null
        if (!isReady && ParcelTime.isOlderThan(eventTs, ParcelTime.MAX_AGE_MS, now)) return null

        val key = if (trackingNo.isNotEmpty()) {
            "dy:$trackingNo"
        } else {
            "dy:" + sha1Hex("dy|$uid|$pickupCode|$stationName").take(20)
        }
        return Parcel(
            key = key,
            app = Apps.DOUYIN,
            accountUid = uid,
            accountLabel = label,
            pickupCode = pickupCode,
            barcode = barcode.ifEmpty { trackingNo },
            codeType = if (pickupCode.isNotEmpty()) "pickup_code" else "tracking",
            stationName = stationName,
            stationAddress = stationAddress,
            carrier = carrier,
            trackingNo = trackingNo,
            phoneTail = phoneTail,
            shelf = shelf,
            status = status.ifEmpty { if (pickupCode.isNotEmpty()) "待取件" else "运输中" },
            updatedAt = if (eventTs > 0L) eventTs else now,
            raw = raw,
        )
    }

    private fun deriveStatusFromText(title: String, desc: String): String {
        val combined = "$title $desc"
        return when {
            combined.contains("已签收") || combined.contains("已取件") || combined.contains("签收") -> "已签收"
            combined.contains("待取件") || combined.contains("已存入") || combined.contains("代收") || combined.contains("取件码") -> "待取件"
            combined.contains("派送") || combined.contains("派件") -> "派送中"
            combined.contains("揽收") -> "已揽收"
            title.isNotEmpty() && !title.all { it.isDigit() } -> title.take(20)
            desc.isNotEmpty() -> "运输中"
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
