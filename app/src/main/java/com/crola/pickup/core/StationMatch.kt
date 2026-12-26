package com.crola.pickup.core

import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.store.ParcelTime

/** Delivery to a station can produce a merchant signature before the user actually collects it. */
object StationMatch {
    private val generic = setOf("已签收", "签收", "已送达", "送达", "SIGN", "SIGNED", "DELIVERED")
    private val personal = Regex("本人签收|本人已签收|已取件|已取出|完成取件|已领取|已出库|已领走")

    fun tentative(p: Parcel): Boolean = p.app == Apps.PDD && p.pickupCode.isBlank() &&
        p.status.trim().uppercase() in generic && !personal.containsMatchIn(p.raw)

    fun needsCode(p: Parcel, now: Long): Boolean = p.app == Apps.PDD &&
        (tentative(p) || ParcelFields.awaitingPickup(p.status) || p.status in setOf("已到站", "已到达", "到达驿站")) &&
        canQuery(p, now)

    fun canVerify(p: Parcel, now: Long): Boolean = p.app in setOf(Apps.PDD, Apps.CAINIAO) &&
        p.pickupCode.isNotBlank() && !ParcelFields.collected(p.status) &&
        canQuery(p.copy(pickupCode = ""), now)

    fun canQuery(p: Parcel, now: Long): Boolean =
        ParcelFields.tracking(p.trackingNo).isNotEmpty() && p.pickupCode.isBlank() &&
            !ParcelTime.isOlderThan(p.updatedAt, if (tentative(p)) ParcelTime.PICKED_RETENTION_MS else ParcelTime.MAX_AGE_MS, now) &&
            (!ParcelFields.collected(p.status) || tentative(p))

    fun merge(order: Parcel, result: Parcel, now: Long): Parcel? {
        if (!canQuery(order, now) || result.app != Apps.CAINIAO) return null
        val tn = ParcelFields.tracking(order.trackingNo)
        if (tn != ParcelFields.tracking(result.trackingNo)) return null
        if (order.phoneTail.isNotBlank() && result.phoneTail.isNotBlank() && order.phoneTail != result.phoneTail) return null
        val item = CainiaoFacts.accepted(result, now) ?: return null
        val code = ParcelFields.pickup(item.pickupCode).takeUnless { it.equals(tn, true) }.orEmpty()
        val signed = ParcelFields.collected(item.status)
        val ready = !signed && (ParcelFields.awaitingPickup(item.status) || code.isNotEmpty())
        if (!signed && !ready) return null
        if (order.app == Apps.PDD && signed && item.updatedAt < order.updatedAt - ParcelTime.DAY_MS) return null
        return order.copy(
            status = if (signed) "已签收" else "待取件",
            pickupCode = if (signed) "" else code,
            codeType = if (code.isNotBlank() && !signed) "pickup_code" else order.codeType,
            stationName = item.stationName.ifEmpty { order.stationName },
            stationAddress = item.stationAddress.ifEmpty { order.stationAddress },
            carrier = order.carrier.ifEmpty { item.carrier },
            shelf = item.shelf.ifEmpty { order.shelf },
            updatedAt = maxOf(order.updatedAt, item.updatedAt),
        )
    }
}
