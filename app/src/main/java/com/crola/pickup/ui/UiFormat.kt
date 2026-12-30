package com.crola.pickup.ui

import androidx.compose.runtime.Immutable
import com.crola.pickup.model.Apps
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Parcel
import com.crola.pickup.store.AccountRow
import com.crola.pickup.ui.theme.PickupColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Formatting + matching helpers shared by list, search and detail. */

private val formatters = ThreadLocal.withInitial { HashMap<String, SimpleDateFormat>() }

fun maskPhone(phone: String): String {
    val d = phone.filter { it.isDigit() }
    return if (d.length >= 7) d.take(3) + " **** " + d.takeLast(4) else phone
}

/** Groups a guard phone for reading: 138 0013 8000. */
fun groupDigits(phone: String): String {
    val d = phone.filter { it.isDigit() }
    if (d.length < 7) return phone
    if (d.length == 11) return d.take(3) + " " + d.substring(3, 7) + " " + d.substring(7)
    return d.chunked(4).joinToString(" ")
}

fun formatTime(ts: Long, pattern: String = "MM-dd HH:mm"): String {
    if (ts <= 0L) return "--"
    val map = formatters.get()!!
    val sdf = map.getOrPut(pattern) { SimpleDateFormat(pattern, Locale.getDefault()) }
    return sdf.format(Date(ts))
}

fun appLabel(app: String): String = if (app.isEmpty()) "未知来源" else Apps.label(app)

fun appColor(app: String, c: PickupColors): androidx.compose.ui.graphics.Color = when (app) {
    Apps.PDD -> c.pdd
    Apps.CAINIAO -> c.cainiao
    Apps.JD -> c.jd
    Apps.DOUYIN -> c.douyin
    Apps.XIANYU -> androidx.compose.ui.graphics.Color(0xFFDE9A14)
    Apps.SCREEN -> c.accent
    else -> c.inkFaint
}

fun accountTitle(row: AccountRow): String {
    if (row.label.isNotEmpty()) return row.label
    val tail = row.uid.takeLast(4)
    return if (tail.isEmpty()) "账号" else "账号 $tail"
}

fun accountTitle(parcel: Parcel): String {
    if (parcel.accountLabel.isNotEmpty()) return parcel.accountLabel
    val tail = parcel.accountUid.takeLast(4)
    return if (tail.isEmpty()) appLabel(parcel.app) else "账号 $tail"
}

/** Free-text match used by both the parcel list and the account rail. */
fun Parcel.matchesQuery(q: String): Boolean {
    val needle = q.trim().lowercase()
    if (needle.isEmpty()) return true
    return sequenceOf(
        pickupCode, stationName, stationAddress, carrier, trackingNo,
        phoneTail, shelf, status, accountLabel, accountUid, appLabel(app), note, purchase.label(app),
        purchase.items.joinToString(" ") { "${it.name} ${it.spec}" },
    ).any { it.lowercase().contains(needle) }
}

fun AccountRow.matchesQuery(q: String): Boolean {
    val needle = q.trim().lowercase()
    if (needle.isEmpty()) return true
    return sequenceOf(label, phone, uid, appLabel(app)).any { it.lowercase().contains(needle) }
}

private val CARRIER_ALIASES = mapOf(
    "YUNDA" to "韵达快递",
    "YD" to "韵达快递",
    "ZTO" to "中通快递",
    "YTO" to "圆通速递",
    "YT" to "圆通速递",
    "STO" to "申通快递",
    "SF" to "顺丰速运",
    "JD" to "京东快递",
    "JDL" to "京东快递",
    "JT" to "极兔速递",
    "JITU" to "极兔速递",
    "EMS" to "邮政 EMS",
    "POSTB" to "邮政快递",
    "DBL" to "德邦快递",
    "DB" to "德邦快递",
    "HTKY" to "百世快递",
    "BEST" to "百世快递",
    "CN" to "菜鸟速递",
    "EYB" to "邮政电商",
)

fun canonicalCarrier(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    return CARRIER_ALIASES[t.uppercase()] ?: t
}

private val STATION_ADDR_HINTS = listOf(
    "驿站", "快递柜", "丰巢", "菜鸟", "多多", "兔喜", "妈妈驿站", "自提", "代收", "快递超市", "快递点", "收发室", "门卫",
)

private fun isUsableStationAddress(addr: String): Boolean {
    val t = addr.trim()
    if (t.isEmpty()) return false
    if (STATION_ADDR_HINTS.any { t.contains(it) }) return true
    // Reject bare buyer home delivery addresses like "XX省XX市XX区..."
    return !(t.contains("省") && t.contains("市"))
}

/** Secondary line of a parcel row. Avoids repeating carrier when [placeLine] already fell back to it. */
fun Parcel.metaLine(): String {
    val cName = canonicalCarrier(carrier)
    val hasStationTitle = stationName.isNotEmpty() || isUsableStationAddress(stationAddress)
    val usedCarrierAsTitle = !hasStationTitle && cName.isNotEmpty()
    val parts = buildList(3) {
        if (cName.isNotEmpty() && !usedCarrierAsTitle) add(cName)
        if (phoneTail.isNotEmpty()) add("尾号 $phoneTail")
        if (trackingNo.isNotEmpty()) add(if (isEmpty()) "运单 $trackingNo" else trackingNo)
    }
    return parts.joinToString(" · ").ifEmpty { "快递信息待更新" }
}

fun Parcel.placeLine(): String {
    val addr = stationAddress.trim()
    // Prefer the concrete station address (e.g. "XX小区3栋架空层丰巢柜") over the generic
    // station name ("丰巢快递柜"): only when it really looks like a pickup point (or no name at all),
    // so a plain home delivery address doesn't replace the station title.
    val addrIsStation = isUsableStationAddress(addr) &&
        (stationName.isEmpty() || STATION_ADDR_HINTS.any { addr.contains(it) })
    return addr.takeIf { addrIsStation }.orEmpty()
        .ifEmpty { stationName }
        .ifEmpty { canonicalCarrier(carrier).ifEmpty { "快递包裹" } }
}

fun Parcel.appStatusLine(): String {
    val base = appLabel(app)
    return if (status.isNotEmpty()) "$base · $status" else base
}

private val LOGISTIC_SIGN = Regex(
    """\\?"logisticstatus\\?"\s*:\s*\\?"(sign|signed|picked|picked_up|collected)\\?"""",
    RegexOption.IGNORE_CASE,
)
private val STATUS_TAG_PICKED = Regex(
    """\\?"statustag\\?"\s*:\s*\\?"[^"]*(已取件|已签收|已取出|已领取)[^"]*\\?"""",
    RegexOption.IGNORE_CASE,
)

private val PDD_ORDER_COMPLETED = Regex(
    """\\?"(combined_order_status\\?"\s*:\s*4|shipping_status\\?"\s*:\s*2)(?:\D|$)""",
)

/**
 * One predicate for every state-coloured surface: row pill, detail ticket, hero counter.
 * `status` wins; when it says nothing useful the raw payload is consulted so a 菜鸟 row whose
 * parsed fields are sparse but whose payload carries logisticStatus=SIGN still reads as 已取件.
 */
fun Parcel.isPickedUp(): Boolean {
    val s = status.trim()
    if (s.isNotEmpty()) {
        if (ParcelFields.collected(s)) return true
        if (ParcelFields.awaitingPickup(s) || s.contains("未签收") || s.contains("待签收")) return false
        if (READY_STATUS_WORDS.any { s.contains(it) }) return false
        if (TRANSIT_STATUS_WORDS.any { s.contains(it) }) return false
    }
    val body = raw
    if (body.isNotEmpty()) {
        if (LOGISTIC_SIGN.containsMatchIn(body)) return true
        if (STATUS_TAG_PICKED.containsMatchIn(body)) return true
        if ((body.contains("\"order_goods\"") || body.contains("\"order_amount\"")) &&
            !body.contains("\"traces\"") &&
            PDD_ORDER_COMPLETED.containsMatchIn(body)
        ) return true
    }
    return false
}

/** Three display buckets shared by list groups, pills, detail and the hero counter. */
enum class ParcelState { READY, TRANSIT, PICKED }

private val READY_STATUS_WORDS = listOf(
    "已送达", "待取件", "待领取", "已到站", "到达驿站", "已入柜", "在柜", "待取", "已到达", "到站",
)

private val TRANSIT_STATUS_WORDS = listOf(
    "运输中", "派送中", "已发货", "已揽收", "在途", "运输", "派送", "已发出", "待发货", "待揽收",
)

private val RAW_IN_CABINET = Regex("""\\?"status\\?"\s*:\s*\\?"IN_CABINET\\?"""")
private val RAW_PICK_CODE = Regex("""\\?"pick_code\\?"\s*:\s*\\?"[^"]+\\?"""")
private val RAW_CABINET_INFO = Regex("""\\?"cabinet_info\\?"\s*:\s*\{""")
private val RAW_LOGISTICS_READY =
    Regex("""\\?"logisticsStatus\\?"\s*:\s*\\?"(ARRIVAL|WAIT_PICKUP|IN_STATION|TO_STATION)\\?"""")

/**
 * READY = actually sitting in the station/cabinet (has a pickup code, or a status/raw arrival
 * signal); TRANSIT = everything not yet arrived (运输中 / 派送中 / 已发货 / 已揽收 / empty);
 * PICKED = collected (isPickedUp). Order matters: picked beats everything.
 */
fun Parcel.state(): ParcelState {
    if (isPickedUp()) return ParcelState.PICKED
    val s = status.trim()
    if (pickupCode.isNotEmpty()) return ParcelState.READY
    if (ParcelFields.awaitingPickup(s) || READY_STATUS_WORDS.any { s.contains(it) }) return ParcelState.READY
    val body = raw
    if (body.isNotEmpty()) {
        if (RAW_IN_CABINET.containsMatchIn(body)) return ParcelState.READY
        if (RAW_PICK_CODE.containsMatchIn(body)) return ParcelState.READY
        if (RAW_CABINET_INFO.containsMatchIn(body)) return ParcelState.READY
        if (RAW_LOGISTICS_READY.containsMatchIn(body)) return ParcelState.READY
    }
    return ParcelState.TRANSIT
}

/**
 * Label shown next to the colour. PICKED keeps the source wording (已取件 / 已签收);
 * READY keeps an arrival wording (待取件 / 已到站...) or falls back to 未取件;
 * TRANSIT keeps a transit wording (运输中 / 派送中...) or falls back to 运输中.
 */
fun Parcel.displayStatus(computedState: ParcelState = state()): String {
    val s = status.trim()
    return when (computedState) {
        ParcelState.PICKED -> if (s.isEmpty()) "已取件" else when (s.uppercase()) {
            "SIGN", "SIGNED", "STA_SIGN", "SH_SIGN", "SIGN_SUCCESS", "DELIVERED" -> "已签收"
            "PICKED", "PICKED_UP", "COLLECTED" -> "已取件"
            else -> s
        }

        ParcelState.READY -> if (s.isNotEmpty() && READY_STATUS_WORDS.any { s.contains(it) }) s else "未取件"

        ParcelState.TRANSIT -> if (s.isNotEmpty() && TRANSIT_STATUS_WORDS.any { s.contains(it) }) s else "运输中"
    }
}

/**
 * Outbound barcode payload — what the locker scans when you take the parcel.
 * Never the numeric shelf pickup code: that one is only used to find the parcel.
 */
fun Parcel.outboundBarcode(): String = barcode.ifEmpty { trackingNo }

/**
 * Pre-computed immutable UI model for a [Parcel]. Built once on Dispatchers.IO so the
 * Compose UI thread never runs regex scans over raw JSON or instantiates DateFormat during
 * scrolling or recomposition.
 */
@Immutable
data class ParcelUi(
    val parcel: Parcel,
    val state: ParcelState,
    val isPickedUp: Boolean,
    val displayStatus: String,
    val placeLine: String,
    val metaLine: String,
    val appLabel: String,
    val formattedTime: String,
    val outboundBarcode: String,
    val searchBlob: String,
) {
    val key: String get() = parcel.key
    val accountUid: String get() = parcel.accountUid
    val pickupCode: String get() = parcel.pickupCode

    fun matchesLowerNeedle(needleLower: String): Boolean =
        needleLower.isEmpty() || searchBlob.contains(needleLower)
}

fun Parcel.toUi(): ParcelUi {
    val st = state()
    val appLbl = appLabel(app)
    val searchBlob = buildString(128) {
        append(pickupCode).append('\n')
        append(stationName).append('\n')
        append(stationAddress).append('\n')
        append(carrier).append('\n')
        append(trackingNo).append('\n')
        append(phoneTail).append('\n')
        append(shelf).append('\n')
        append(status).append('\n')
        append(accountLabel).append('\n')
        append(accountUid).append('\n')
        append(note).append('\n').append(purchase.label(app)).append('\n')
        purchase.items.forEach { append(it.name).append('\n').append(it.spec).append('\n') }
        append(appLbl)
    }.lowercase()
    return ParcelUi(
        parcel = this,
        state = st,
        isPickedUp = st == ParcelState.PICKED,
        displayStatus = displayStatus(st),
        placeLine = placeLine(),
        metaLine = metaLine(),
        appLabel = appLbl,
        formattedTime = formatTime(updatedAt),
        outboundBarcode = outboundBarcode(),
        searchBlob = searchBlob,
    )
}
