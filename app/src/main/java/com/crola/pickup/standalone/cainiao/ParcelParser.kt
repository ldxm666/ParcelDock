package com.crola.pickup.standalone.cainiao

import com.crola.pickup.core.ParcelFields
import com.crola.pickup.core.CainiaoFacts
import com.crola.pickup.model.Purchase
import com.crola.pickup.model.Parcel
import com.crola.pickup.store.ParcelTime
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Locale

/**
 * Walks an arbitrary Cainiao MTOP payload and lifts every parcel-like object into a [Parcel].
 * The server schema is not documented and differs per API/version, so we key on field names
 * instead of fixed paths. Both `pickupCode` and `pickUpCode` (and snake_case) are honoured.
 */
object ParcelParser {

    private val PICKUP_KEYS = listOf(
        "pickupCode", "pickUpCode", "pickup_code", "pickCode", "pickupNo", "pickupCodeStr", "pickupCodeList",
    )
    private val TRACK_KEYS = listOf(
        "mailNo", "mailno", "waybillNo", "waybillCode", "trackingNo", "trackingNumber", "tn", "mailNoList",
        "mail_no", "waybill_no", "tracking_number", "logisticsNo", "logisticsNumber", "expressNo",
    )
    private val STATION_NAME_KEYS = listOf(
        "stationName", "pickupStationName", "stationTitle", "siteName", "station", "stationInfo",
    )
    private val STATION_ADDR_KEYS = listOf(
        "stationAddress", "pickupAddress", "stationAddr", "siteAddress", "address", "addr",
    )
    private val CARRIER_KEYS = listOf(
        "cpName", "carrierName", "logisticsCompany", "companyName", "carrier", "cpCode",
    )
    private val STATUS_KEYS = listOf(
        "statusDesc", "packageStatusName", "statusName", "statusText", "packageStatus", "status",
    )
    private val SHELF_KEYS = listOf("stationShelfMap", "shelfName", "shelfCode", "shelf", "packageSlot", "slotName", "slot")
    private val BARCODE_KEYS = listOf("barcode", "barCode", "qrCode", "barcodeStr")
    private val CODE_TYPE_KEYS = listOf("codeType", "pickupCodeType", "codeTypeName")
    private val PHONE_KEYS = listOf(
        "phoneTail", "receivePhone", "receiverPhone", "receiverMobile", "encryReceiverTel", "phone", "mobile",
    )


    /**
     * List API `mtop.cainiao.lpc.packageservice.queryPdsPackageDataList` (v1.0) returns
     * `data.packages[]`. Each item: mailNo, packageId, partnerName/partnerCode, logisticsStatus,
     * receiverTel (masked), showPickupCode, packageStation{stationId, stationType, stationName,
     * stationDeliveryAddress (^^^ joined), authCode, siteId, stationShelfMap, guiGridNo, ...},
     * feature{stationOrderPickUpCode, ...}.
     *
     * Pickup code rule copied from the app's H5 bundle (`pickupCode` getter):
     *   code = packageStation.authCode; if that is a flag value -> feature.stationOrderPickUpCode.
     */
    fun parsePackageList(packages: JSONArray?, uid: String, label: String, now: Long): List<Parcel> =
        ParcelFields.combine(parseCards(packages, uid, label, now))

    /** Keep single-waybill conflicts visible until combineLookup has checked every card. */
    internal fun parseCards(packages: JSONArray?, uid: String, label: String, now: Long): List<Parcel> {
        if (packages == null) return emptyList()
        val out = ArrayList<Parcel>()
        for (i in 0 until packages.length()) {
            val o = packages.optJSONObject(i) ?: continue
            val p = packageToParcel(o, uid, label, now) ?: continue
            out.add(p)
        }
        return out
    }

    private fun parseJsonObjectOrString(v: Any?): JSONObject? = when (v) {
        is JSONObject -> v
        is String -> {
            val t = v.trim()
            if (t.startsWith("{") && t.endsWith("}")) runCatching { JSONObject(t) }.getOrNull() else null
        }
        else -> null
    }

    private fun normalizeStatus(raw: String): String {
        val s = raw.trim()
        return when (s.uppercase(Locale.ROOT)) {
            "AGENT_SIGN", "STA_INBOUND", "STATION_INBOUND", "WAIT_PICKUP", "IN_STATION", "IN_CABINET" -> "待取件"
            "SIGN", "SIGNED" -> "已签收"
            "DELIVERING" -> "派送中"
            "TRANSPORT", "ACCEPT" -> "运输中"
            else -> s
        }
    }

    private fun packageToParcel(o: JSONObject, uid: String, label: String, now: Long): Parcel? {
        val st = parseJsonObjectOrString(o.opt("packageStation"))
        val feat = parseJsonObjectOrString(o.opt("feature"))
        val featObj = parseJsonObjectOrString(o.opt("featureObj"))
        val jumpParams = parseJsonObjectOrString(o.opt("packageJumpParams"))
        val dto = parseJsonObjectOrString(o.opt("packageInfoDTO")) ?: parseJsonObjectOrString(o.opt("bizData"))
        val detailProse = firstNonBlank(
            o.optString("lastLogisticDetail"),
            o.optString("lastLogisticsDetail"),
            o.optString("structureLogisticDetail"),
            o.optString("latestDesc"),
            o.optString("logisticsDesc"),
            o.optString("desc"),
            o.optString("subTitle"),
        )
        val tracking = ParcelFields.trackingFrom(o, TRACK_KEYS)
            .ifEmpty { ParcelFields.trackingFrom(st) }
            .ifEmpty { ParcelFields.trackingFrom(jumpParams) }
            .ifEmpty { ParcelFields.trackingFrom(dto) }
        if (listOf(st, feat, featObj, jumpParams, dto).any {
                val nested = ParcelFields.trackingFrom(it, TRACK_KEYS)
                nested.isNotBlank() && nested != tracking
            }) return null
        val stationName = firstNonBlank(
            st?.optString("stationName"),
            st?.optString("siteName"),
            st?.optString("postBrandName"),
            jumpParams?.optString("serviceCardTitle"),
            dto?.optString("stationName"),
            text(o, STATION_NAME_KEYS),
            ParcelFields.extractStationFromText(detailProse),
        )
        val pickup = ParcelFields.pickupValue(st?.opt("authCode"))
            .ifEmpty { ParcelFields.pickupFrom(st) }
            .ifEmpty { ParcelFields.pickupFrom(feat) }
            .ifEmpty { ParcelFields.pickupFrom(feat, listOf("authCode")) }
            .ifEmpty { ParcelFields.pickupFrom(featObj) }
            .ifEmpty { ParcelFields.pickupFrom(jumpParams) }
            .ifEmpty { ParcelFields.pickupFrom(jumpParams, listOf("authCode")) }
            .ifEmpty { ParcelFields.pickupFrom(dto) }
            .ifEmpty { ParcelFields.pickupFrom(dto, listOf("authCode")) }
            .ifEmpty { ParcelFields.pickupFrom(o, PICKUP_KEYS) }
            .ifEmpty { ParcelFields.pickupFrom(o, listOf("deliveryCode", "stationOrderPickUpCode")) }
            .ifEmpty { if (st != null || o.has("stationId") || o.has("stationName"))
                ParcelFields.pickupFrom(o, listOf("authCode")) else "" }
            .ifEmpty { ParcelFields.extractPickupFromText(detailProse) }
            .takeUnless { it.equals(tracking, ignoreCase = true) }.orEmpty()
        if (tracking.isEmpty() && pickup.isEmpty()) return null
        val addr = firstNonBlank(st?.optString("stationDeliveryAddress"), st?.optString("address"))
            .replace("^^^", "")
        val carrier = firstNonBlank(o.optString("partnerName"), o.optString("partnerCode"), text(o, CARRIER_KEYS))
        val rawStatus = firstNonBlank(
            o.optString("logisticsStatusDesc"),
            o.optString("logisticsStatus"),
            o.optString("logisticStatus"),
            text(o, STATUS_KEYS),
        )
        val status = normalizeStatus(rawStatus)
        val fullJson = o.toString()
        val shelf = ParcelFields.stationShelf(st).ifEmpty { ParcelFields.stationShelf(o) }
        val receiverTel = o.optString("receiverTel").filter { it.isDigit() }
        val phoneTail = com.crola.pickup.core.PhoneTail.tail(receiverTel)
        val key = sha1Hex("cainiao|$uid|$pickup|$tracking|$stationName").take(24)
        return Parcel(
            key = key,
            app = "cainiao",
            accountUid = uid,
            accountLabel = label,
            pickupCode = pickup,
            barcode = tracking,
            codeType = if (pickup.isNotEmpty()) "pickup" else "mailno",
            stationName = stationName,
            stationAddress = addr,
            carrier = carrier,
            trackingNo = tracking,
            phoneTail = phoneTail,
            shelf = shelf,
            status = status,
            updatedAt = now,
            raw = fullJson.take(3000),
            purchase = Purchase.from(o),
        ).let { CainiaoFacts.accepted(it, now, fullJson) }
    }

    /**
     * Parses `mtop.cainiao.nbopen.miniapp.package.search` response for a single waybill
     * (works for cross-platform parcels delivered to a Cainiao Station, even when `inPackageList=false`).
     */
    internal fun matchedPackageId(root: JSONObject?, tracking: String): String {
        val outer = root?.optJSONObject("data") ?: root ?: return ""
        val inner = outer.optJSONObject("data") ?: outer
        val info = parseJsonObjectOrString(inner.opt("packageInfo")) ?: return ""
        if (ParcelFields.trackingFrom(info, TRACK_KEYS) != tracking || tracking.isBlank()) return ""
        if (listOf(outer, inner).any { node ->
                ParcelFields.trackingFrom(node, TRACK_KEYS).let { it.isNotEmpty() && it != tracking }
            }) return ""
        return info.optString("packageId").trim().takeIf { id ->
            id.length in 1..96 && !id.equals("null", true) && id.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        }.orEmpty()
    }

    internal fun combineLookup(rows: List<Parcel>, tracking: String): Parcel? {
        val matches = rows.filter { ParcelFields.tracking(it.trackingNo) == tracking }
        if (matches.isEmpty() || matches.map { it.accountUid }.distinct().size != 1) return null
        val codes = matches.map { it.pickupCode }.filter { it.isNotEmpty() }.distinct()
        val tails = matches.map { it.phoneTail }.filter { it.isNotEmpty() }.distinct()
        if (codes.size > 1 || tails.size > 1) return null
        val best = matches.firstOrNull { ParcelFields.collected(it.status) }
            ?: matches.firstOrNull { it.pickupCode.isNotBlank() }
            ?: matches.firstOrNull { it.raw.contains("\"stationId\"") } ?: matches.first()
        return ParcelFields.combine(listOf(best) + matches.filter { it !== best }).singleOrNull()
    }

    fun parseMiniappSearch(root: JSONObject?, mailNo: String, uid: String, label: String, now: Long): Parcel? {
        val outer = root?.optJSONObject("data") ?: root ?: return null
        val inner = outer.optJSONObject("data") ?: outer
        val info = parseJsonObjectOrString(inner.opt("packageInfo"))
            ?: parseJsonObjectOrString(inner.opt("packageInfoDTO"))
            ?: inner.takeIf { it.has("packageStation") || it.has("logisticsStatus") } ?: return null
        val tracking = ParcelFields.tracking(mailNo)
        val dto = parseJsonObjectOrString(info.opt("packageInfoDTO"))
        val actual = ParcelFields.trackingFrom(info, TRACK_KEYS)
        val envelope = ParcelFields.trackingFrom(inner, TRACK_KEYS)
            .ifEmpty { ParcelFields.trackingFrom(outer, TRACK_KEYS) }
        if (ParcelFields.trackingFrom(outer, TRACK_KEYS).let { it.isNotEmpty() && it != tracking }) return null
        if (tracking.isEmpty() || actual.ifEmpty { envelope }.ifEmpty { ParcelFields.trackingFrom(dto, TRACK_KEYS) } != tracking) return null
        if (envelope.isNotEmpty() && envelope != tracking) return null
        val detail = firstNonBlank(info.optString("lastLogisticDetail"), inner.optString("subTitle"))
        val rawStatus = firstNonBlank(info.optString("logisticsStatusDesc"), info.optString("logisticsStatus"), inner.optString("title"))
        val status = normalizeStatus(rawStatus)
        val station = ParcelFields.extractStationFromText(detail)
        val packageData = if (actual.isEmpty()) JSONObject(info.toString()).put("mailNo", tracking) else info
        val extras = listOf("packageStation", "feature", "featureObj", "stationOrderPickUpCode",
            "stationInfo", "pickupCode", "pickUpCode", "deliveryCode", "stationId", "stationType")
        val full = JSONObject(packageData.toString())
        if (inner !== info) for (k in extras) {
            if (!full.has(k) && !inner.isNull(k)) full.put(k, inner.opt(k))
        }
        val conflict = listOf("packageStation", "feature", "featureObj", "packageJumpParams", "packageInfoDTO", "bizData").any {
            val nested = ParcelFields.trackingFrom(parseJsonObjectOrString(full.opt(it)), TRACK_KEYS)
            nested.isNotEmpty() && nested != tracking
        }
        val match = if (conflict) null else packageToParcel(full, uid, label, now)
        val pickup = if (conflict) "" else match?.pickupCode.orEmpty()
            .ifEmpty { ParcelFields.extractPickupFromText(detail) }
            .takeUnless { it.equals(tracking, true) }.orEmpty()
        val carrier = firstNonBlank(info.optString("partnerName"), info.optString("partnerCode"))
        return Parcel(
            key = sha1Hex("cainiao|$uid|$pickup|$tracking|$station").take(24),
            app = "cainiao",
            accountUid = uid,
            accountLabel = label,
            pickupCode = pickup,
            barcode = tracking,
            codeType = if (pickup.isNotEmpty()) "pickup" else "mailno",
            stationName = station,
            stationAddress = "",
            carrier = carrier,
            trackingNo = tracking,
            phoneTail = "",
            shelf = "",
            status = status,
            updatedAt = now,
            raw = info.toString().take(3000),
            purchase = Purchase.from(info),
        ).let { base ->
            CainiaoFacts.accepted(base.copy(
                stationName = match?.stationName?.ifBlank { station } ?: station,
                stationAddress = match?.stationAddress.orEmpty(), phoneTail = match?.phoneTail.orEmpty(),
                shelf = match?.shelf.orEmpty(), status = status.ifBlank { match?.status.orEmpty() },
                raw = full.toString().take(3000),
            ), now, full.toString())
        }
    }

    /**
     * Parses `mtop.cainiao.logisticsdetail.packages.pid.orderCode.mailNo.get` response for a single waybill:
     * extracts latest trace status (`AGENT_SIGN` -> 待取件, `SIGN` -> 已签收), station name, carrier,
     * and any pickup/delivery code from `extPackageAttr.SERVICE_PROVIDER_SERVICE` or latest trace prose.
     */
    fun parseDetailMailNo(root: JSONObject?, mailNo: String, uid: String, label: String, now: Long): Parcel? {
        val data = root?.optJSONObject("data") ?: root ?: return null
        val tracking = ParcelFields.tracking(mailNo).ifEmpty { return null }
        val results = data.optJSONArray("result")
            ?: data.optJSONObject("result")?.let { JSONArray().put(it) } ?: return null
        val item = (0 until results.length()).asSequence().mapNotNull(results::optJSONObject)
            .singleOrNull { ParcelFields.trackingFrom(it, TRACK_KEYS) == tracking } ?: return null
        val envelope = ParcelFields.trackingFrom(data, TRACK_KEYS)
        if (envelope.isNotEmpty() && envelope != tracking) return null
        val statusObj = item.optJSONObject("status")
        val rawStatus = firstNonBlank(statusObj?.optString("statusDesc"), statusObj?.optString("statusCode"))
        val details = item.optJSONArray("detailList")
        var latestDesc = ""
        var latestStatus = rawStatus
        var latestTs = 0L
        var carrier = ""
        var pickup = ""
        var station = ""

        val ext = parseJsonObjectOrString(item.opt("extPackageAttr"))
        val svc = parseJsonObjectOrString(ext?.opt("SERVICE_PROVIDER_SERVICE"))
        val st = parseJsonObjectOrString(item.opt("packageStation"))
        if (listOf(st, svc).any { node ->
                ParcelFields.trackingFrom(node, TRACK_KEYS).let { it.isNotEmpty() && it != tracking }
            }) return null
        if (svc != null) {
            pickup = ParcelFields.pickupFrom(svc, listOf("deliveryCode", "authCode", "pickupCode", "pickUpCode"))
            station = firstNonBlank(svc.optString("stationName"), svc.optString("name"))
        }

        val card = packageToParcel(item, uid, label, now)
        pickup = pickup.ifBlank { card?.pickupCode.orEmpty() }
        station = station.ifBlank { card?.stationName.orEmpty() }
        if (details != null && details.length() > 0) {
            // Both newest-first and oldest-first appear in responses.
            val sorted = (details.length() - 1 downTo 0).mapNotNull(details::optJSONObject)
                .sortedByDescending { ParcelTime.eventTimeMs(it.toString()) }
            for (d in sorted.take(5)) {
                val desc = firstNonBlank(d.optString("desc"), d.optString("standerdDesc"))
                if (d === sorted.first()) {
                    latestDesc = desc
                    latestTs = ParcelTime.eventTimeMs(d.toString())
                    val trace = firstNonBlank(d.optString("actionCode"), d.optString("statusDesc"), d.optString("status"))
                    latestStatus = CainiaoFacts.status(d.toString(), trace, "").ifEmpty { rawStatus }
                    if (ParcelFields.collected(desc)) latestStatus = "已签收"
                }
                if (carrier.isEmpty()) {
                    carrier = firstNonBlank(d.optString("tpName"), d.optString("orgCode"))
                }
                if (pickup.isEmpty() && d === sorted.first()) {
                    pickup = ParcelFields.pickupFrom(d).ifBlank { ParcelFields.extractPickupFromText(desc) }
                }
                if (station.isEmpty() && desc.isNotEmpty()) {
                    station = ParcelFields.extractStationFromText(desc)
                }
            }
        }
        val status = normalizeStatus(latestStatus)
        val eventTs = if (latestTs > 0L) latestTs else ParcelTime.eventTimeMs(item.toString(), fallbackTs = now)
        val isPicked = ParcelFields.collected(status)
        if (isPicked && ParcelTime.isOlderThan(eventTs, ParcelTime.PICKED_RETENTION_MS, now)) return null
        val compactRaw = JSONObject().apply {
            put("mailNo", tracking)
            put("logisticsStatus", statusObj?.optString("statusCode").orEmpty())
            put("lastOccurTime", eventTs)
            put("logisticsStatusDesc", status)
            if (latestDesc.isNotEmpty()) put("lastLogisticDetail", latestDesc)
            if (station.isNotEmpty()) put("stationName", station)
            if (pickup.isNotEmpty()) put("pickupCode", pickup)
            for (k in listOf("stationId", "stationType")) {
                val value = firstNonBlank(st?.optString(k), svc?.optString(k), item.optString(k))
                if (value.isNotEmpty()) put(k, value)
            }
        }.toString()
        return Parcel(
            key = sha1Hex("cainiao|$uid|$pickup|$tracking|$station").take(24),
            app = "cainiao",
            accountUid = uid,
            accountLabel = label,
            pickupCode = pickup.takeUnless { it.equals(tracking, true) }.orEmpty(),
            barcode = tracking,
            codeType = if (pickup.isNotEmpty()) "pickup" else "mailno",
            stationName = station,
            stationAddress = "",
            carrier = carrier,
            trackingNo = tracking,
            phoneTail = card?.phoneTail.orEmpty(),
            shelf = card?.shelf.orEmpty(),
            status = status.ifBlank { card?.status.orEmpty() },
            updatedAt = eventTs,
            raw = compactRaw.take(3000),
            purchase = Purchase.from(item),
        ).let { CainiaoFacts.accepted(it, now) }
    }

    private fun firstNonBlank(vararg values: String?): String {
        for (v in values) if (!v.isNullOrBlank() && !v.trim().equals("null", true)) return v.trim()
        return ""
    }

    fun parse(root: JSONObject?, uid: String, label: String, now: Long): List<Parcel> {
        if (root == null) return emptyList()
        val out = ArrayList<Parcel>()
        walk(root, uid, label, now, out, 0)
        return ParcelFields.combine(out)
    }

    private fun walk(
        node: Any?,
        uid: String,
        label: String,
        now: Long,
        out: MutableList<Parcel>,
        depth: Int,
    ) {
        if (depth > 12) return
        when (node) {
            is JSONObject -> {
                if (node.has("packageStation") || node.has("feature") || node.has("logisticsStatus") ||
                    node.has("logisticStatus") || node.has("packageJumpParams")) {
                    packageToParcel(node, uid, label, now)?.let { out.add(it) }
                } else if (looksLikeParcel(node)) {
                    val parcel = toParcel(node, uid, label, now)
                    if (parcel != null) out.add(parcel)
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key == "packageStation" || key == "feature") continue
                    if (key.lowercase().replace("_", "") in setOf("history", "historylist", "historypackages",
                        "historypackagelist", "signedhistory", "deletedpackages", "searchhistory")) continue
                    if (key in setOf("packageUtArgs", "packageJumpParams", "featureObj", "detailList") &&
                        ParcelFields.trackingFrom(node, TRACK_KEYS).isNotEmpty()) continue
                    val value = node.opt(key)
                    if (value is JSONObject || value is JSONArray) {
                        walk(value, uid, label, now, out, depth + 1)
                    }
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) {
                    val value = node.opt(i)
                    if (value is JSONObject || value is JSONArray) {
                        walk(value, uid, label, now, out, depth + 1)
                    }
                }
            }
        }
    }

    private fun looksLikeParcel(o: JSONObject): Boolean {
        if (!hasAny(o, PICKUP_KEYS) && !hasAny(o, TRACK_KEYS)) return false
        // A bare {"mailNo": "..."} nested in an unrelated object is not a parcel; require at
        // least one more parcel signal (a pickup code, station, carrier or status).
        return hasAny(o, PICKUP_KEYS) || hasAny(o, STATION_NAME_KEYS) ||
            hasAny(o, CARRIER_KEYS) || hasAny(o, STATUS_KEYS)
    }

    private fun hasAny(o: JSONObject, keys: List<String>): Boolean =
        keys.any { k -> o.has(k) && !o.isNull(k) && scalarText(o.opt(k)).isNotEmpty() }

    private fun toParcel(o: JSONObject, uid: String, label: String, now: Long): Parcel? {
        val tracking = ParcelFields.trackingFrom(o, TRACK_KEYS)
        val pickup = ParcelFields.pickupFrom(o, PICKUP_KEYS).takeUnless { it.equals(tracking, true) }.orEmpty()
        if (pickup.isEmpty() && tracking.isEmpty()) return null
        val stationName = text(o, STATION_NAME_KEYS)
        val carrier = text(o, CARRIER_KEYS)
        val status = text(o, STATUS_KEYS)
        if (pickup.isEmpty() && stationName.isEmpty() && carrier.isEmpty() && status.isEmpty()) return null

        val stationAddress = if (stationName.isNotEmpty()) text(o, STATION_ADDR_KEYS) else ""
        val shelf = text(o, SHELF_KEYS)
        val phoneTail = com.crola.pickup.core.PhoneTail.tail(digits(o, PHONE_KEYS))
        val key = sha1Hex("cainiao|$uid|$pickup|$tracking|$stationName").take(24)

        return Parcel(
            key = key,
            app = "cainiao",
            accountUid = uid,
            accountLabel = label,
            pickupCode = pickup,
            barcode = text(o, BARCODE_KEYS),
            codeType = text(o, CODE_TYPE_KEYS),
            stationName = stationName,
            stationAddress = stationAddress,
            carrier = carrier,
            trackingNo = tracking,
            phoneTail = phoneTail,
            shelf = shelf,
            status = status,
            updatedAt = now,
            raw = o.toString().take(1500),
            purchase = Purchase.from(o),
        ).let { CainiaoFacts.accepted(it, now, o.toString()) }
    }

    private fun text(o: JSONObject, keys: List<String>): String {
        for (k in keys) {
            if (!o.has(k) || o.isNull(k)) continue
            val s = scalarText(o.opt(k))
            if (s.isNotEmpty() && s != "null") return s
        }
        return ""
    }

    private fun digits(o: JSONObject, keys: List<String>): String =
        text(o, keys).filter { it.isDigit() }

    private fun scalarText(value: Any?): String {
        return when (value) {
            is String -> value.trim()
            is Number, is Boolean -> value.toString()
            is JSONObject -> {
                for (k in listOf(
                    "text", "name", "code", "value", "title", "desc", "description",
                    "pickupCode", "pickUpCode", "mailNo", "address", "statusName", "displayName",
                )) {
                    val v = value.opt(k)
                    if (v is String && v.isNotBlank()) return v.trim()
                    if (v is Number) return v.toString()
                }
                ""
            }
            is JSONArray -> {
                val parts = ArrayList<String>()
                for (i in 0 until value.length()) {
                    val p = scalarText(value.opt(i))
                    if (p.isNotEmpty()) parts.add(p)
                }
                parts.joinToString(",")
            }
            else -> ""
        }
    }

    private fun sha1Hex(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        d.forEach { b -> sb.append(String.format(Locale.ROOT, "%02x", b)) }
        return sb.toString()
    }
}
