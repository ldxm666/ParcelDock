package com.crola.pickup.standalone.cainiao

import com.crola.pickup.core.ParcelFields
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
    fun parsePackageList(packages: JSONArray?, uid: String, label: String, now: Long): List<Parcel> {
        if (packages == null) return emptyList()
        val out = ArrayList<Parcel>()
        for (i in 0 until packages.length()) {
            val o = packages.optJSONObject(i) ?: continue
            val p = packageToParcel(o, uid, label, now) ?: continue
            out.add(p)
        }
        return ParcelFields.combine(out)
    }

    private fun packageToParcel(o: JSONObject, uid: String, label: String, now: Long): Parcel? {
        val st = o.optJSONObject("packageStation")
        val feat = o.optJSONObject("feature")
        val tracking = ParcelFields.trackingFrom(o, TRACK_KEYS).ifEmpty { ParcelFields.trackingFrom(st) }
        val stationName = firstNonBlank(st?.optString("stationName"), st?.optString("siteName"),
            st?.optString("postBrandName"), text(o, STATION_NAME_KEYS))
        val pickup = ParcelFields.pickupValue(st?.opt("authCode"))
            .ifEmpty { ParcelFields.pickupFrom(st) }
            .ifEmpty { ParcelFields.pickupFrom(feat) }
            .ifEmpty { ParcelFields.pickupFrom(o, PICKUP_KEYS) }
            .ifEmpty {
                listOf("latestDesc", "lastLogisticsDetail", "logisticsDesc", "desc")
                    .firstNotNullOfOrNull { k ->
                        ParcelFields.extractPickupFromText(o.optString(k)).ifEmpty { null }
                    }.orEmpty()
            }
            .takeUnless { it.equals(tracking, ignoreCase = true) }.orEmpty()
        if (tracking.isEmpty() && pickup.isEmpty()) return null
        val addr = firstNonBlank(st?.optString("stationDeliveryAddress"), st?.optString("address"))
            .replace("^^^", "")
        val carrier = firstNonBlank(o.optString("partnerName"), o.optString("partnerCode"), text(o, CARRIER_KEYS))
        val status = firstNonBlank(o.optString("logisticsStatusDesc"), o.optString("logisticsStatus"),
            o.optString("logisticStatus"), text(o, STATUS_KEYS))
        val rawStr = o.toString().take(1500)
        val eventTs = ParcelTime.eventTimeMs(rawStr, fallbackTs = now)
        val isPicked = ParcelFields.collected(status)
        val isReady = !isPicked && pickup.isNotEmpty()
        if (isPicked && ParcelTime.isOlderThan(eventTs, ParcelTime.PICKED_RETENTION_MS, now)) return null
        if (!isReady && ParcelTime.isOlderThan(eventTs, ParcelTime.MAX_AGE_MS, now)) return null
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
            updatedAt = eventTs,
            raw = rawStr,
        )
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
                if (node.has("packageStation") || node.optJSONObject("feature")?.has("stationOrderPickUpCode") == true) {
                    packageToParcel(node, uid, label, now)?.let { out.add(it) }
                } else if (looksLikeParcel(node)) {
                    val parcel = toParcel(node, uid, label, now)
                    if (parcel != null) out.add(parcel)
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (key == "packageStation" || key == "feature") continue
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
        )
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
