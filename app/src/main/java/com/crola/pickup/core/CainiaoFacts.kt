package com.crola.pickup.core

import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.store.ParcelTime

/** Normalise the list, card, and detail paths before a clock fallback or raw truncation. */
object CainiaoFacts {
    private val statuses = Regex(
        """\\?"(?:logistics?Status(?:Desc)?|actionCode|originalAction|statusCode|packageStatus(?:Name)?|pickupStatus|statusTag|statusText|statusDesc|lastLogistics?Detail|latestDesc|signStatus|title|text)\\?"\s*:\s*\\?"([^"\\]{1,256})""",
        RegexOption.IGNORE_CASE,
    )
    private val terminal = setOf("STA_SIGN", "SH_SIGN", "SIGN_SUCCESS", "PICKED_UP", "PICKED", "COLLECTED", "STA_OUTBOUND", "SH_OUTBOUND", "FINISHED", "RECEIVED", "PICKUP_SUCCESS")
    private val historyOnly = Regex("""\\?"(?:isHistory|isHistoryPackage|historical|isDeleted)\\?"\s*:\s*\\?"?(?:true|1)\b""", RegexOption.IGNORE_CASE)
    private val signedLabel = Regex("""(?<![\d-])(\d{2}-\d{2})\s+(\d{2}:\d{2})\s*(?:已)?(?:签收|取件完成|取出|妥投)""")
    private val historical = Regex("""\\?"(?:isPickedUp|hasPickedUp|isFinished|isSigned)\\?"\s*:\s*\\?"?(?:true|1)\b""", RegexOption.IGNORE_CASE)
    private val transit = Regex("派件|派送|配送|已发货|运输|揽收|揽件|在途|转运|发往|离开|到达.*(?:中心|网点)|待签收|未签收|清关|已发出")
    private val delivered = Regex("完成取件|已取出|已取件|已领取|已领走|本人签收|本人已签收|已出库|已完成|已妥投|已收货|已取走|已退回|已退签|已拒收|已取消|交易关闭")
    private val transitKeys = setOf("TRANSPORT", "TRANSPORTING", "ACCEPT", "ACCEPTED", "IN_TRANSIT", "TRANSIT", "SHIPPING", "GOT", "DEPARTURE", "ARRIVE", "DELIVERING_NODE")

    fun status(raw: String, hint: String, code: String): String {
        val values = listOf(hint.trim()) + statuses.findAll(raw).map { it.groupValues[1].trim() }
        if (historyOnly.containsMatchIn(raw)) return ""
        if (signedLabel.containsMatchIn(raw) || values.any { it.uppercase() in terminal || delivered.containsMatchIn(it) }) {
            return if (hint == "已取件") hint else "已签收"
        }
        val waiting = values.any(ParcelFields::awaitingPickup)
        if (waiting) return "待取件"
        if (historical.containsMatchIn(raw) || values.any(ParcelFields::collected) ||
            ParcelTime.signedTime(raw) > 0L) return "已签收"
        if (code.isNotBlank()) return "待取件"
        for (s in values) {
            when {
                s.uppercase() in transitKeys -> return "运输中"
                s.equals("DELIVERING", true) || s.equals("OUT_FOR_DELIVERY", true) -> return "派送中"
                transit.containsMatchIn(s) -> return if (s.length < 12) s else "运输中"
            }
        }
        return ""
    }

    private fun completionTime(raw: String, now: Long): Long {
        val signed = ParcelTime.signedTime(raw)
        if (signed > 0L) return signed
        val label = signedLabel.find(raw) ?: return 0L
        val year = java.util.Calendar.getInstance().apply { timeInMillis = now }.get(java.util.Calendar.YEAR)
        val time = label.groupValues[1] + " " + label.groupValues[2]
        val candidate = ParcelTime.parseDateTime("$year-$time")
        return if (candidate > now + ParcelTime.DAY_MS) ParcelTime.parseDateTime("${year - 1}-$time") else candidate
    }

    /** Unknown cards have no active logistics evidence. They must not default to transit. */
    fun accepted(p: Parcel, now: Long, body: String = p.raw): Parcel? {
        if (p.app != Apps.CAINIAO) return p
        val status = status(body, p.status, p.pickupCode)
        if (status.isEmpty()) return null
        val picked = ParcelFields.collected(status)
        val event = if (picked) completionTime(body, now) else 0L
        if (picked && ParcelTime.isOlderThan(event, ParcelTime.PICKED_RETENTION_MS, now)) return null
        val ts = event.takeIf { it > 0L } ?: ParcelTime.eventTimeMs(body, fallbackTs = p.updatedAt)
        val result = p.copy(status = status, updatedAt = ts, raw = body)
        if (ParcelTime.shouldSkipIncoming(result, picked, ParcelFields.awaitingPickup(status), now)) return null
        return result.copy(raw = p.raw)
    }
}
