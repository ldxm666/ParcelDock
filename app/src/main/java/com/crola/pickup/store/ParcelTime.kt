package com.crola.pickup.store

import com.crola.pickup.model.Parcel
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Pure JDK/Android time-extraction and retention policy helpers shared by the store layer
 * and standalone fetchers (zero UI / Compose dependencies).
 *
 * Policies:
 *  - Any parcel older than [MAX_AGE_MS] (30 days) is excluded by default unless actively waiting pickup.
 *  - Any picked-up / signed parcel older than [PICKED_RETENTION_MS] (3 days) is auto-cleaned and tombstoned.
 */
object ParcelTime {
    const val DAY_MS: Long = 24L * 3600L * 1000L
    const val PICKED_RETENTION_MS: Long = 3L * DAY_MS
    const val MAX_AGE_MS: Long = 30L * DAY_MS
    const val CAINIAO_MAX_AGE_MS: Long = 14L * DAY_MS

    // A list refresh, order creation or delivery prediction is not a new logistics event.
    private val timeField = Regex(
        """\\?"(time|operate_time|deliveryDate|signTime|signedTime|signedDate|receiveTime|consignDate|gotDate|gmtModified|gmtCreate|logisticsGmtModified|logisticsGmtCreated|orderCreateTime|ocurrTimeStr|occurTimeStr|preOccurTime|occurTime|lastOccurTime|originLastOccurTime|acceptTime|updateTime|createTime|receive_time|shipping_time|order_time|sign_time|update_time|pickUpTime|finishTime|lastLogisticsTime|logisticsTime|actionTime|eventTime)\\?"\s*:\s*\\?"?(\d{13}|\d{10}|20\d{2}-\d{2}-\d{2}(?:[ T]\d{2}:\d{2}(?::\d{2})?)?)(?!\d)""",
        RegexOption.IGNORE_CASE,
    )
    private val finalTimes = setOf("signtime", "signedtime", "signeddate", "sign_time", "pickuptime", "finishtime")
    private val metadata = setOf("gmtmodified", "updatetime", "update_time", "gmtcreate", "createtime", "ordercreatetime", "order_time", "logisticsgmtcreated")
    private val ORDER_SN_RE = Regex("""(?:pdd:|"order_sn"\s*:\s*")(\d{2})(\d{2})(\d{2})-""")

    private val sdfFull = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { isLenient = false } }
    private val sdfShort = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).apply { isLenient = false } }
    private val sdfDate = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { isLenient = false } }

    fun parseDateTime(text: String?): Long {
        val t = text?.trim().orEmpty()
        if (t.length < 10) return 0L
        if (t.all(Char::isDigit)) {
            val n = t.toLongOrNull() ?: return 0L
            return when (t.length) {
                10 -> n * 1000
                13 -> n
                else -> 0L
            }
        }
        val norm = t.replace('T', ' ')
        return try {
            when {
                norm.length >= 19 -> sdfFull.get()!!.parse(norm.substring(0, 19))?.time ?: 0L
                norm.length >= 16 -> sdfShort.get()!!.parse(norm.substring(0, 16))?.time ?: 0L
                else -> sdfDate.get()!!.parse(norm.substring(0, 10))?.time ?: 0L
            }
        } catch (_: Throwable) {
            0L
        }
    }

    /**
     * Best-effort real event timestamp (epoch ms) extracted from a parcel's raw payload or key.
     * Falls back to [fallbackTs] when no date field is present.
     */
    fun eventTimeMs(raw: String, key: String = "", fallbackTs: Long = 0L): Long {
        var best = 0L
        var backup = 0L
        var created = 0L
        for (m in timeField.findAll(raw)) {
            val ts = parseDateTime(m.groupValues[2])
            when (m.groupValues[1].lowercase()) {
                "logisticsgmtcreated", "ordercreatetime" -> created = maxOf(created, ts)
                in metadata -> backup = maxOf(backup, ts)
                else -> best = maxOf(best, ts)
            }
        }
        if (best == 0L) best = created.takeIf { it > 0 } ?: backup
        if (best <= 0L) {
            val snSrc = if (key.startsWith("pdd:")) key else raw
            val m = ORDER_SN_RE.find(snSrc)
            if (m != null) {
                val yy = m.groupValues[1].toIntOrNull()
                val mm = m.groupValues[2].toIntOrNull()
                val dd = m.groupValues[3].toIntOrNull()
                if (yy != null && mm != null && dd != null && mm in 1..12 && dd in 1..31) {
                    val cal = Calendar.getInstance()
                    cal.set(2000 + yy, mm - 1, dd, 12, 0, 0)
                    cal.set(Calendar.MILLISECOND, 0)
                    best = cal.timeInMillis
                }
            }
        }
        return if (best > 0L) best else fallbackTs
    }

    fun signedTime(raw: String): Long = timeField.findAll(raw)
        .filter { it.groupValues[1].lowercase() in finalTimes }
        .maxOfOrNull { parseDateTime(it.groupValues[2]) } ?: 0L

    fun isOlderThan(ts: Long, maxAgeMs: Long, now: Long = System.currentTimeMillis()): Boolean {
        if (ts <= 0L) return false
        return now - ts > maxAgeMs
    }

    fun retentionTime(p: Parcel): Long {
        if (p.app == "pdd" && p.status == "已取件") {
            val event = com.crola.pickup.core.PddFacts.pickupEvent(p.raw)
            if (event != null && event.time > 0L) return event.time
        }
        return eventTimeMs(p.raw, p.key, p.updatedAt)
    }

    fun shouldSkipIncoming(p: Parcel, isPicked: Boolean, isReady: Boolean, now: Long = System.currentTimeMillis()): Boolean {
        val ts = if (p.app == "cainiao") {
            if (isPicked) signedTime(p.raw).takeIf { it > 0 } ?: eventTimeMs(p.raw, p.key, p.updatedAt)
            else eventTimeMs(p.raw, p.key, p.updatedAt)
        } else retentionTime(p)
        if (p.app == "cainiao" && isOlderThan(ts, CAINIAO_MAX_AGE_MS, now)) return true
        if (isPicked && isOlderThan(ts, PICKED_RETENTION_MS, now)) return true
        if (!isReady && isOlderThan(ts, MAX_AGE_MS, now)) return true
        return false
    }
}
