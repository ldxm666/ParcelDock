package com.crola.pickup.core

import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.store.ParcelTime

/** A search is read-only. Adding to a user's Cainiao list requires stronger evidence. */
internal object ImportPolicy {
    private val waiting = setOf("待取件", "待领取", "已入柜", "待取", "已到站", "到达驿站", "待取货",
        "IN_CABINET", "IN_STATION", "WAIT_PICKUP", "STA_INBOUND")
    val addLabels = setOf("添加包裹", "加入包裹列表", "添加到包裹列表", "加入我的包裹", "添加至包裹列表")
    val doneLabels = setOf("已加入包裹列表", "已添加包裹", "已添加", "已加入", "已在包裹列表")
    val stopLabels = setOf("去登录", "登录", "下一步", "安全验证", "获取验证码", "本人验证", "切换账号",
        "已取件", "已取出", "已签收", "已出库", "确认取件", "确认收货")

    fun eligible(p: Parcel, now: Long): Boolean = p.app == Apps.PDD && p.accountUid.isNotBlank() &&
        p.pickupCode.isBlank() && p.status.trim().uppercase() in waiting &&
        ParcelFields.tracking(p.trackingNo).length >= 10 &&
        p.updatedAt in (now - ParcelTime.MAX_AGE_MS)..(now + 60_000L) && StationMatch.canQuery(p, now) &&
        PddFacts.pickupEvent(p.raw) == null

    fun unique(rows: List<Parcel>, tn: String, now: Long): Parcel? {
        if (tn.isBlank() || ParcelFields.tracking(tn) != tn) return null
        val group = rows.filter { ParcelFields.tracking(it.trackingNo) == tn }
        val source = group.singleOrNull { it.app == Apps.PDD } ?: return null
        if (!eligible(source, now) || group.any { it.pickupCode.isNotBlank() || ParcelFields.collected(it.status) ||
                it.phoneTail.isNotEmpty() && source.phoneTail.isNotEmpty() && it.phoneTail != source.phoneTail }) return null
        // Search results can be cached even before the parcel has been added to the list.
        // Only the explicit action on the matching detail page establishes that it can be added.
        return source
    }

    enum class Step { WAIT, OPEN_RESULT, REQUEST_ADD, ALREADY_PRESENT, HAS_CODE, STOP }

    private val labelled = Regex("""(?:运单号|物流单号|快递单号|单号)[为是：:\s]*([A-Za-z0-9-]{6,39})(?![A-Za-z0-9-])""")

    private val number = Regex("""(?<![a-zA-Z0-9-])[a-zA-Z0-9-]{10,40}(?![a-zA-Z0-9-])""")
    private val blocked = Regex("验证码|身份验证|安全验证|请登录|请先登录|滑动验证|本人已签收|已取件|已取走|已出柜|已出库|已退回|已拒收|已取消|已领取|已取出|已领走")

    /** Accept only a single explicitly labelled pickup code on a page with verified waybill. */
    fun labelledCode(tn: String, labels: List<String>): String {
        val label = labels.singleOrNull { it.startsWith("取件码") } ?: return ""
        val code = ParcelFields.pickup(label)
        return code.takeIf { it.length in 3..15 && it != tn && it.count(Char::isDigit) >= 3 &&
            ParcelFields.noticeCode(it, tn) == it }.orEmpty()
    }

    /** Only visible, non-editable text counts as proof. The search field itself proves nothing. */
    fun decide(tn: String, visible: List<String>, opened: Boolean): Step {
        if (tn.length < 10 || ParcelFields.tracking(tn) != tn ||
            visible.any { it in stopLabels || blocked.containsMatchIn(it) }) return Step.STOP
        if (visible.any { s -> number.findAll(s).any { m ->
                m.value.count(Char::isDigit) >= 8 && !m.value.equals(tn, true) &&
                    ParcelFields.tracking(m.value).isNotEmpty()
            } }) return Step.STOP
        val waybills = visible.flatMap { s -> labelled.findAll(s).map { it.groupValues[1].uppercase() } }
        if (waybills.any { it != tn }) return Step.STOP
        val exact = visible.count { it.equals(tn, true) }
        if (exact == 0 && tn !in waybills) return Step.WAIT
        val buttons = visible.count { it in addLabels }
        if (buttons > 1 || exact + waybills.size > 1) return Step.STOP
        if (visible.count { it.startsWith("取件码") } > 1) return Step.STOP
        if (labelledCode(tn, visible).isNotEmpty()) return Step.HAS_CODE
        if (visible.any { it in doneLabels }) return Step.ALREADY_PRESENT
        if (buttons == 1) return Step.REQUEST_ADD
        if (!opened && exact == 1) return Step.OPEN_RESULT
        return Step.WAIT
    }
}

/** Only the module signature can issue commands. No generic view actions cross the boundary. */
internal object ImportProtocol {
    const val ACTION = "io.github.ldxm666.parceldock.action.CAINIAO_ADD_WAITING"
    const val PROBE = 1
    const val BEGIN = 2
    const val APPROVE = 3
    const val CANCEL = 4
    const val CONNECTED = 10
    const val CHECK = 11
    const val SUBMITTED = 12
    const val PRESENT = 13
    const val STOPPED = 14
    const val ACTIVE = 15
    const val CODE = 16
}
