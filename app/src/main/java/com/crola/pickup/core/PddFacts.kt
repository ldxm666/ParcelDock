package com.crola.pickup.core

import com.crola.pickup.model.Apps
import com.crola.pickup.model.LegacyJson
import com.crola.pickup.model.Parcel
import com.crola.pickup.store.ParcelTime
import org.json.JSONArray
import org.json.JSONObject

/** A pickup event may still mention the "代收点". Read the actual event before its prose. */
internal object PddFacts {
    private val taken = setOf("OUT_CABINET", "OUT_STATION", "PICKED_UP", "PICKED", "COLLECTED",
        "已取件", "取件成功", "已取出", "已领取", "已出柜", "已出库", "完成取件")
    private val waiting = setOf("IN_CABINET", "IN_STATION", "WAIT_PICKUP", "待取件", "待领取", "已入柜")
    private val takenText = Regex("已取件|已取出|已领取|已出柜|已出库|已领走|取件成功|完成取件|已从.{1,40}取[走出件]")

    data class Event(val row: JSONObject, val time: Long, val status: String)

    private fun read(o: JSONObject): Event {
        val state = o.optString("status").trim().uppercase()
        val tag = o.optString("statusTag").trim().uppercase()
        val info = o.optString("info")
        val status = when {
            state in taken || tag in taken -> "已取件"
            state in waiting || tag in waiting -> "待取件"
            takenText.containsMatchIn(info) && !info.contains("未取件") && !info.contains("如已取") -> "已取件"
            else -> ""
        }
        val time = ParcelTime.parseDateTime(o.optString("time")).takeIf { it > 0 }
            ?: ParcelTime.parseDateTime(o.optString("operate_time"))
        return Event(o, time, status)
    }

    fun latest(traces: JSONArray?): Event? {
        if (traces == null) return null
        var best: Event? = null
        for (i in 0 until minOf(128, traces.length())) {
            val current = read(traces.optJSONObject(i) ?: continue)
            val prev = best
            if (prev == null || current.time > prev.time ||
                current.time > 0 && current.time == prev.time && current.status == "已取件") best = current
        }
        return best
    }

    fun pickupEvent(raw: String): Event? {
        if (!raw.contains("\"traces\"")) return null
        return latest(LegacyJson.read(raw)?.optJSONArray("traces"))?.takeIf { it.status == "已取件" }
    }

    /** Repair a conflicting station hint without demoting manually collected parcels. */
    fun normalize(row: Parcel): Parcel {
        if (row.app != Apps.PDD) return row
        val event = pickupEvent(row.raw) ?: return row
        return row.copy(status = "已取件", updatedAt = event.time.takeIf { it > 0 } ?: row.updatedAt)
    }
}
