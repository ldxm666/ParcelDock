package com.crola.pickup.ui

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Apps
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.model.ModuleConfig
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.cainiao.CainiaoOutbound
import com.crola.pickup.standalone.pdd.PddStandalone
import com.crola.pickup.store.AccountRow
import com.crola.pickup.store.CainiaoView
import com.crola.pickup.store.CredentialRow
import com.crola.pickup.store.PickupDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Separate outbound barcode channels: Cainiao station identity code vs PDD outbound code. */
enum class OutboundChannel(val label: String, val app: String) {
    CAINIAO("菜鸟出库", Apps.CAINIAO),
    PDD("拼多多出库", Apps.PDD),
}

@Immutable
data class OutboundCodeInfo(
    val channel: OutboundChannel,
    val code: String,
    val sourceLabel: String,
    val expireLabel: String = "",
    val isCustomOverride: Boolean = false,
)

/** Result of `savePhone`, so the sheet can pick its Toast and its button state. */
sealed interface PhoneResult {
    data class Invalid(val digits: Int) : PhoneResult
    data class Saved(val phone: String) : PhoneResult
    data object Cleared : PhoneResult
}

/**
 * Single UI state holder for the module app. Reads and pre-computations run on IO and
 * swap into Compose snapshot state on the main thread with field-level diffing.
 */
@Stable
class PickupController(
    private val dbProvider: () -> PickupDb,
) {
    /** Optional hook invoked after a DB refresh updates parcels (used to sync Live Activity). */
    var onParcelsUpdated: ((List<ParcelUi>) -> Unit)? = null

    /** Opened on first IO use, never on the main thread during activity creation. */
    private val db: PickupDb by lazy(LazyThreadSafetyMode.NONE) { dbProvider() }

    private data class Snapshot(
        val accounts: List<AccountRow>,
        val views: List<CainiaoView>,
        val parcels: List<Parcel>,
        val parcelUis: List<ParcelUi>,
        val allViewUis: List<ParcelUi>,
        val readyUis: List<ParcelUi>,
        val transitUis: List<ParcelUi>,
        val pickedUis: List<ParcelUi>,
        val codeTotal: Int,
        val config: ModuleConfig,
        val counts: Pair<Int, Int>,
        val credentials: List<CredentialRow>,
    )

    var cainiaoViews by mutableStateOf(emptyList<CainiaoView>())
        private set
    var accounts by mutableStateOf(emptyList<AccountRow>())
        private set
    var allParcels by mutableStateOf(emptyList<Parcel>())
        private set
    /** Pre-computed UI models (all account rows, used when filtering a specific account). */
    var parcelUis by mutableStateOf(emptyList<ParcelUi>())
        private set
    /** Cross-app deduplicated UI models for the "全部" view (same trackingNo shown once). */
    var defaultAllUis by mutableStateOf(emptyList<ParcelUi>())
        private set
    var defaultReady by mutableStateOf(emptyList<ParcelUi>())
        private set
    var defaultTransit by mutableStateOf(emptyList<ParcelUi>())
        private set
    var defaultPicked by mutableStateOf(emptyList<ParcelUi>())
        private set
    var codeTotal by mutableStateOf(0)
        private set
    /** Saved login credentials (pdd access_token rows + taobao cookie snapshots), read-only for the UI. */
    var credentials by mutableStateOf(emptyList<CredentialRow>())
        private set
    var counts by mutableStateOf(0 to 0)
        private set
    var config by mutableStateOf(ModuleConfig())
        private set
    var selectedUid by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var refreshing by mutableStateOf(false)
        private set
    var refreshingCainiaoCode by mutableStateOf(false)
        private set
    var refreshingPddCode by mutableStateOf(false)
        private set
    private var lastAutoPddFetchMs = 0L
    private var lastAutoCainiaoFetchMs = 0L
    private var lastCainiaoUid: String? = null
    private var cainiaoError by mutableStateOf("")
    /** Set when the local DB cannot be opened/read; UI shows a recoverable error state. */
    var error by mutableStateOf<String?>(null)
        private set

    fun isRefreshingOutbound(channel: OutboundChannel): Boolean = when (channel) {
        OutboundChannel.CAINIAO -> refreshingCainiaoCode
        OutboundChannel.PDD -> refreshingPddCode
    }

    private val selectedCainiaoUid: String?
        get() = accounts.firstOrNull { it.selectionKey == selectedUid && it.app == Apps.CAINIAO }?.uid

    private fun cainiaoOutbound(now: Long): OutboundCodeInfo {
        val uid = selectedCainiaoUid
        val display = CainiaoStationCode.select(config, uid, now)
        if (display == null) {
            val issue = when {
                cainiaoError.isNotEmpty() && uid == lastCainiaoUid -> cainiaoError
                config.cainiaoIdentitySource == "h5_mini_app" -> "旧版淘宝码已停用"
                config.cainiaoIdentityExpireAt in 1..now -> "菜鸟出库码已过期"
                else -> "暂无菜鸟出库码"
            }
            return OutboundCodeInfo(OutboundChannel.CAINIAO, "", issue)
        }
        val label = when (display.source) {
            "manual" -> "手动录入"
            "screen_barcode" -> "截屏条码"
            CainiaoStationCode.SOURCE_LOCAL_TOTP -> "菜鸟离线码"
            "broker", "hook_passive" -> "菜鸟 App"
            else -> "菜鸟在线码"
        }
        val temporary = display.source == "manual" || display.source == "screen_barcode"
        return OutboundCodeInfo(
            OutboundChannel.CAINIAO, display.code, label,
            if (temporary) "临时展示" else formatExpireHint(display.until, now),
            isCustomOverride = display.source == "manual",
        )
    }

    /** Independent PDD global outbound identity barcode (auto-fetched via PDD Trackbox API). */
    private fun pddOutbound(now: Long): OutboundCodeInfo {
        val custom = config.pddOutboundCode.trim()
        if (custom.isNotEmpty()) {
            return OutboundCodeInfo(
                channel = OutboundChannel.PDD,
                code = custom,
                sourceLabel = "自定义",
                isCustomOverride = true,
            )
        }
        val official = config.pddIdentityCode.trim()
        if (official.isNotEmpty() && config.pddIdentityExpireAt > now) {
            return OutboundCodeInfo(
                channel = OutboundChannel.PDD,
                code = official,
                sourceLabel = "拼多多身份码",
                expireLabel = formatExpireHint(config.pddIdentityExpireAt, now),
                isCustomOverride = false,
            )
        }
        // Per-parcel scan codes stay in parcel details. They are not global identity codes.
        return OutboundCodeInfo(
            channel = OutboundChannel.PDD,
            code = "",
            sourceLabel = if (credentials.any { it.app == Apps.PDD && it.token.isNotEmpty() }) "同步中" else "未登录",
        )
    }

    fun outboundInfo(channel: OutboundChannel, now: Long = System.currentTimeMillis()): OutboundCodeInfo =
        when (channel) {
            OutboundChannel.CAINIAO -> cainiaoOutbound(now)
            OutboundChannel.PDD -> pddOutbound(now)
        }

    private var token = 0

    /** Zero-latency re-filter; an account that vanished after a refresh falls back to "全部". */
    fun select(uid: String?) {
        val next = if (uid == null) null else uid.takeIf { u -> accounts.any { it.selectionKey == u } }
        if (next != selectedUid) selectedUid = next
    }

    /**
     * Re-reads the local DB on IO, pre-computes [ParcelUi] models and default buckets off the
     * main thread, and swaps the snapshot into state only where values actually changed.
     */
    suspend fun refresh(initial: Boolean = false, silent: Boolean = false) {
        val mine = ++token
        val showSpinner = !initial && !silent
        if (showSpinner) refreshing = true
        val started = SystemClock.uptimeMillis()
        val attempt = withContext(Dispatchers.IO) {
            runCatching {
                runCatching { db.pruneExpiredParcels() }
                val rawParcels = db.parcels(null)
                val views = db.cainiaoViews()
                val (accs, uis) = presentAccounts(db.accounts(), rawParcels, views)
                val dedupedAll = deduplicateAcrossApps(uis)
                val ready = ArrayList<ParcelUi>()
                val transit = ArrayList<ParcelUi>()
                val picked = ArrayList<ParcelUi>()
                var withCode = 0
                for (ui in dedupedAll) {
                    if (ui.pickupCode.isNotEmpty()) withCode++
                    when (ui.state) {
                        ParcelState.READY -> ready.add(ui)
                        ParcelState.TRANSIT -> transit.add(ui)
                        ParcelState.PICKED -> picked.add(ui)
                    }
                }
                Snapshot(
                    accounts = accs,
                    views = views,
                    parcels = rawParcels,
                    parcelUis = uis,
                    allViewUis = dedupedAll,
                    readyUis = ready,
                    transitUis = transit,
                    pickedUis = picked,
                    codeTotal = withCode,
                    config = db.config(),
                    counts = accs.size to dedupedAll.size,
                    credentials = db.credentials(Apps.PDD) +
                        db.credentials(Apps.CAINIAO) +
                        db.credentials(Apps.JD) +
                        db.credentials(Apps.DOUYIN),
                )
            }
        }
        if (showSpinner) {
            val elapsed = SystemClock.uptimeMillis() - started
            if (elapsed < REFRESH_MIN_VISIBLE_MS) delay(REFRESH_MIN_VISIBLE_MS - elapsed)
        }
        if (mine != token) return
        if (attempt.isFailure) {
            error = attempt.exceptionOrNull()?.message?.take(160) ?: "读取本地数据库失败"
            if (loading) loading = false
            if (refreshing) refreshing = false
            return
        }
        val snap = attempt.getOrThrow()
        if (error != null) error = null
        if (accounts != snap.accounts) accounts = snap.accounts
        val parcelsChanged = allParcels != snap.parcels || cainiaoViews != snap.views || parcelUis != snap.parcelUis
        if (cainiaoViews != snap.views) cainiaoViews = snap.views
        if (parcelsChanged) {
            allParcels = snap.parcels
            parcelUis = snap.parcelUis
            defaultAllUis = snap.allViewUis
            defaultReady = snap.readyUis
            defaultTransit = snap.transitUis
            defaultPicked = snap.pickedUis
            codeTotal = snap.codeTotal
        }
        if (config != snap.config) config = snap.config
        if (counts != snap.counts) counts = snap.counts
        if (credentials != snap.credentials) credentials = snap.credentials
        val nextSelected = selectedUid?.takeIf { u -> snap.accounts.any { it.selectionKey == u } }
        if (nextSelected != selectedUid) selectedUid = nextSelected
        if (loading) loading = false
        if (refreshing) refreshing = false
        if (parcelsChanged || initial) {
            onParcelsUpdated?.invoke(snap.allViewUis)
        }
    }

    suspend fun setAutoFetch(on: Boolean) {
        if (config.autoFetch == on) return
        config = config.copy(autoFetch = on)
        withContext(Dispatchers.IO) { db.setConfig("auto_fetch", if (on) "1" else "0") }
    }

    suspend fun savePhone(raw: String): PhoneResult {
        val digits = raw.filter { it.isDigit() }
        if (digits.isNotEmpty() && digits.length < 7) return PhoneResult.Invalid(digits.length)
        withContext(Dispatchers.IO) { db.setConfig("guard_phone", digits) }
        config = config.copy(guardPhone = digits)
        return if (digits.isEmpty()) PhoneResult.Cleared else PhoneResult.Saved(digits)
    }

    suspend fun clearData() {
        withContext(Dispatchers.IO) { db.clearAll() }
        selectedUid = null
        refresh(initial = false)
    }

    suspend fun setJoined(pair: CainiaoView, joined: Boolean) {
        withContext(Dispatchers.IO) { db.setJoined(pair, joined) }
        if (joined && selectedUid == Apps.CAINIAO + "|" + pair.hook) selectedUid = Apps.CAINIAO + "|" + pair.web
        refresh(silent = true)
    }

    /** Map only the UI projection. Source rows, keys and both sync identities remain untouched. */
    internal fun presentAccounts(
        accounts: List<AccountRow>, parcels: List<Parcel>, views: List<CainiaoView>,
    ): Pair<List<AccountRow>, List<ParcelUi>> {
        val sources = accounts.filter { it.app == Apps.CAINIAO }.associateBy { it.uid }
        val pairs = views.filter { it.joined && it.web in sources && it.hook in sources }
        if (pairs.isEmpty()) return accounts to parcels.map { it.toUi() }
        val hookToWeb = pairs.associate { it.hook to it.web }
        val webToHook = pairs.associate { it.web to it.hook }
        val grouped = ArrayList<ParcelUi>()
        val others = ArrayList<ParcelUi>()
        for (row in parcels) {
            val web = if (row.app == Apps.CAINIAO) hookToWeb[row.accountUid] ?: row.accountUid else null
            if (web == null || web !in webToHook) {
                others.add(row.toUi())
            } else {
                grouped.add(row.copy(accountUid = web, accountLabel = sources.getValue(web).label).toUi())
            }
        }
        val unique = deduplicateAcrossApps(grouped)
        val sizes = unique.groupingBy { it.accountUid }.eachCount()
        val shown = accounts.mapNotNull { account ->
            if (account.app != Apps.CAINIAO) return@mapNotNull account
            if (account.uid in hookToWeb) return@mapNotNull null
            val hook = webToHook[account.uid]?.let { sources[it] } ?: return@mapNotNull account
            account.copy(phone = account.phone.ifBlank { hook.phone }, lastSeen = maxOf(account.lastSeen, hook.lastSeen),
                parcelCount = sizes[account.uid] ?: 0)
        }.sortedByDescending { it.lastSeen }
        return shown to (others + unique).sortedByDescending { it.parcel.updatedAt }
    }

    suspend fun deleteAccount(app: String, uid: String) {
        withContext(Dispatchers.IO) { db.deleteAccount(app, uid) }
        if (selectedUid == "$app|$uid") selectedUid = null
        refresh(initial = false)
    }

    /** Saves (or clears when blank) the channel-specific outbound barcode. */
    suspend fun saveOutboundCode(channel: OutboundChannel, raw: String) {
        if (channel == OutboundChannel.CAINIAO) {
            val clean = raw.trim()
            if (clean.isNotEmpty() && !CainiaoStationCode.acceptsManual(clean)) return
            val uid = selectedCainiaoUid.orEmpty()
            withContext(Dispatchers.IO) {
                db.saveCainiaoCode(clean, System.currentTimeMillis() + CainiaoStationCode.IMPORT_WINDOW_MS, "manual", uid)
            }
            cainiaoError = ""
            refresh(silent = true)
        } else {
            val clean = raw.trim().filter { it.code in 0x20..0x7E }
            withContext(Dispatchers.IO) { db.setConfig("pdd_outbound_code", clean) }
            config = config.copy(pddOutboundCode = clean)
        }
    }

    /** Calls the channel's live identity-code API (Cainiao MTOP broker / offline TOTP or PDD Trackbox API). */
    suspend fun refreshOutbound(ctx: Context, channel: OutboundChannel): String = when (channel) {
        OutboundChannel.CAINIAO -> refreshCainiaoOutbound(ctx, allowBrokerFallback = true, brokerTimeoutMs = 1_800L, forceRefresh = true)
        OutboundChannel.PDD -> refreshPddOutbound(ctx)
    }

    /** Automatically fetches/renews the channel's outbound code when missing or near expiry. */
    suspend fun ensureOutboundFresh(ctx: Context, channel: OutboundChannel, force: Boolean = false) {
        val now = System.currentTimeMillis()
        when (channel) {
            OutboundChannel.PDD -> {
                if (config.pddOutboundCode.isNotEmpty()) return
                val hasToken = credentials.any { it.app == Apps.PDD && it.token.isNotEmpty() }
                val missing = config.pddIdentityCode.isEmpty() || config.pddIdentityExpireAt <= now
                val expiringSoon = config.pddIdentityExpireAt in 1L..(now + 60_000L)
                if (!force && !missing && !expiringSoon) return
                if (!force && now - lastAutoPddFetchMs < 25_000L) return
                if (!hasToken && !force) {
                    // Still allow trying fallback config token once when empty.
                    if (!missing) return
                }
                lastAutoPddFetchMs = now
                refreshPddOutbound(ctx)
            }

            OutboundChannel.CAINIAO -> {
                val uid = selectedCainiaoUid
                val display = CainiaoStationCode.select(config, uid, now)
                if (display?.source == "manual" || display?.source == "screen_barcode") return
                if (!force && display != null && display.until > now + 60_000L) return
                val hasCred = credentials.any { it.app == Apps.CAINIAO && it.token.isNotEmpty() }
                val hasVerifiedSeed = config.cainiaoTotpSeed.contains("\"codeTypeVerified\":true")
                // 已过期/缺失时不走 30s 节流：本地 TOTP 换码是纯计算，多等一拍只会让界面
                // 在 TOTP 窗口翻转后继续显示一段过期码。
                val stale = display == null || display.until <= now
                if (!force && !stale && lastCainiaoUid == uid && now - lastAutoCainiaoFetchMs in 0L..29_999L) return
                refreshCainiaoOutbound(
                    ctx,
                    allowBrokerFallback = force || !hasCred || !hasVerifiedSeed,
                    brokerTimeoutMs = if (force) 1_800L else 2_000L,
                    forceRefresh = force,
                )
            }
        }
    }

    /** Calls PDD's official /api/express_trackbox/generate_identification_code with the user's token. */
    suspend fun refreshPddOutbound(ctx: Context): String {
        if (refreshingPddCode) return "正在同步拼多多出库码…"
        refreshingPddCode = true
        return try {
            val res = withContext(Dispatchers.IO) {
                PddStandalone.fetchIdentityCode(ctx.applicationContext)
            }
            refresh(initial = false, silent = true)
            if (res.ok && res.code.isNotEmpty()) {
                "已更新拼多多出库码"
            } else {
                "获取失败：${res.error.ifEmpty { "请先登录拼多多" }.take(40)}"
            }
        } finally {
            refreshingPddCode = false
        }
    }

    suspend fun refreshCainiaoOutbound(
        ctx: Context,
        allowBrokerFallback: Boolean = true,
        brokerTimeoutMs: Long = 3_500L,
        forceRefresh: Boolean = false,
    ): String {
        if (refreshingCainiaoCode) return "正在同步菜鸟出库码…"
        val uid = selectedCainiaoUid
        val previous = CainiaoStationCode.select(config, uid, System.currentTimeMillis())
        if (previous?.source == "manual") return "正在展示手动码，请先在编辑中恢复默认"
        if (previous?.source == "screen_barcode") return "正在展示截屏条码，请在菜鸟刷新后重新识码"
        refreshingCainiaoCode = true
        lastAutoCainiaoFetchMs = System.currentTimeMillis()
        lastCainiaoUid = uid
        cainiaoError = ""
        return try {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    CainiaoOutbound.fetchIdentityCode(
                        ctx.applicationContext,
                        uid,
                        allowBrokerFallback,
                        brokerTimeoutMs,
                        forceRefresh,
                    )
                }.getOrElse { CainiaoOutbound.Result(false, error = "获取失败，请稍后重试") }
            }
            refresh(silent = true)
            if (uid != selectedCainiaoUid) return "账号已切换"
            if (res.ok && res.code.isNotEmpty() && res.expireAtMs > System.currentTimeMillis()) {
                when {
                    res.source == CainiaoStationCode.SOURCE_LOCAL_TOTP && previous?.code == res.code ->
                        "离线 CS80 码有效中（每10分钟自动换码）"
                    res.source == CainiaoStationCode.SOURCE_LOCAL_TOTP ->
                        "已切为菜鸟离线 CS80 码"
                    else -> "已更新菜鸟出库码"
                }
            } else {
                cainiaoError = res.error.ifBlank { "本次未返回有效出库码" }
                cainiaoError
            }
        } finally {
            refreshingCainiaoCode = false
        }
    }

    /** One-tap status toggle (已取件 ⇄ 待取件) so captured or synced items can be checked off immediately. */
    suspend fun toggleParcelPickedUp(item: ParcelUi) {
        val nextStatus = if (item.isPickedUp) "待取件" else "已取件"
        withContext(Dispatchers.IO) { db.updateParcelStatus(item.key, nextStatus) }
        refresh(initial = false, silent = true)
    }

    suspend fun deleteParcel(key: String) {
        withContext(Dispatchers.IO) { db.dismissParcel(key) }
        refresh(initial = false, silent = true)
    }

    /** Manually clears all picked-up/signed parcels and tombstones them so they won't auto-reimport. */
    suspend fun clearPickedParcels(): Int {
        val removed = withContext(Dispatchers.IO) { db.clearPickedParcels() }
        refresh(initial = false, silent = true)
        return removed
    }

    private fun formatExpireHint(expireAtMs: Long, nowMs: Long): String {
        val diffSec = (expireAtMs - nowMs + 999) / 1000L
        return when {
            diffSec <= 0 -> "待刷新"
            diffSec < 60 -> "即将刷新"
            diffSec < 3600 -> "${(diffSec + 59) / 60}分钟有效"
            diffSec < 24 * 3600 -> "${diffSec / 3600}小时有效"
            else -> "长期有效"
        }
    }

    /** Preserve source keys for user actions. Never infer a shipment from a short code alone. */
    internal fun deduplicateAcrossApps(uis: List<ParcelUi>): List<ParcelUi> {
        if (uis.size <= 1) return uis
        val out = uis.toMutableList()
        val merged = BooleanArray(uis.size)
        val byTrack = HashMap<String, MutableList<Int>>()

        fun merge(index: Int, other: Int) {
            val first = out[index]
            val second = out[other]
            val (base, extra) = if (richnessScore(first) >= richnessScore(second)) {
                first.parcel to second.parcel
            } else second.parcel to first.parcel
            val market = listOf(base, extra).firstOrNull { it.app in setOf(Apps.PDD, Apps.JD, Apps.DOUYIN) }
            val purchase = market?.let {
                val info = it.purchase.fill(if (it === base) extra.purchase else base.purchase)
                info.copy(platform = it.purchase.label(it.app))
            } ?: base.purchase.fill(extra.purchase)
            val combined = base.copy(
                purchase = purchase,
                note = base.note.ifBlank { extra.note },
                coverId = base.coverId.ifBlank { extra.coverId },
                trackingNo = base.trackingNo.ifBlank { extra.trackingNo },
                pickupCode = base.pickupCode.ifBlank { extra.pickupCode },
                stationName = base.stationName.ifBlank { extra.stationName },
                stationAddress = base.stationAddress.ifBlank { extra.stationAddress },
                carrier = base.carrier.ifBlank { extra.carrier },
                shelf = base.shelf.ifBlank { extra.shelf },
                updatedAt = maxOf(base.updatedAt, extra.updatedAt),
            )
            out[index] = combined.toUi()
            merged[other] = true
        }

        // First group all known waybills so a code-only row cannot hide a split shipment.
        for ((i, ui) in uis.withIndex()) {
            val tn = ui.parcel.trackingNo.trim().uppercase()
            if (tn.isEmpty()) continue
            val choices = byTrack.getOrPut(tn) { ArrayList() }
            val index = choices.singleOrNull { idx ->
                val prev = out[idx].parcel
                (prev.app != ui.parcel.app || prev.accountUid == ui.accountUid) &&
                    (prev.phoneTail.isBlank() || ui.parcel.phoneTail.isBlank() || prev.phoneTail == ui.parcel.phoneTail)
            }
            if (index == null) choices.add(i) else merge(index, i)
        }
        val byCode = out.indices.filter { !merged[it] && out[it].pickupCode.isNotEmpty() }
            .groupBy { out[it].pickupCode.filter(Char::isLetterOrDigit).uppercase() }
        for (group in byCode.values) {
            for (i in group) {
                val row = out[i].parcel
                if (merged[i] || row.trackingNo.isNotBlank()) continue
                val idx = group.singleOrNull { j ->
                    val candidate = out[j].parcel
                    j != i && !merged[j] && ParcelFields.compatible(row, candidate) &&
                        (if (row.app == candidate.app) row.accountUid == candidate.accountUid
                         else row.stationName.isNotBlank() && row.stationName == candidate.stationName)
                } ?: continue
                merge(idx, i)
            }
        }
        return out.filterIndexed { i, _ -> !merged[i] }
    }

    private fun richnessScore(ui: ParcelUi): Int {
        var score = when (ui.state) {
            ParcelState.PICKED -> 300
            ParcelState.READY -> 200
            ParcelState.TRANSIT -> 100
        }
        if (ui.parcel.trackingNo.isNotEmpty()) score += 80
        if (ui.pickupCode.isNotEmpty()) score += 60
        if (ui.parcel.stationName.isNotEmpty()) score += 30
        if (ui.parcel.status.isNotEmpty()) score += 15
        if (ui.parcel.carrier.isNotEmpty()) score += 5
        if (ui.parcel.phoneTail.isNotEmpty()) score += 5
        return score
    }

    companion object {
        const val REFRESH_MIN_VISIBLE_MS = 220L
    }
}
