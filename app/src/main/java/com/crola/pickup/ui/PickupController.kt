package com.crola.pickup.ui

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.crola.pickup.model.Apps
import com.crola.pickup.model.ModuleConfig
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.cainiao.CainiaoOutbound
import com.crola.pickup.standalone.pdd.PddStandalone
import com.crola.pickup.store.AccountRow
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
    /** Set when the local DB cannot be opened/read; UI shows a recoverable error state. */
    var error by mutableStateOf<String?>(null)
        private set

    fun isRefreshingOutbound(channel: OutboundChannel): Boolean = when (channel) {
        OutboundChannel.CAINIAO -> refreshingCainiaoCode
        OutboundChannel.PDD -> refreshingPddCode
    }

    /** Always-available Cainiao global identity / outbound barcode (never mixed with PDD). */
    val cainiaoOutbound: OutboundCodeInfo
        get() {
            val custom = config.cainiaoCustomOutbound.trim()
            if (custom.isNotEmpty()) {
                return OutboundCodeInfo(
                    channel = OutboundChannel.CAINIAO,
                    code = custom,
                    sourceLabel = "自定义",
                    isCustomOverride = true,
                )
            }
            val official = config.cainiaoIdentityCode.trim()
            if (official.isNotEmpty()) {
                return OutboundCodeInfo(
                    channel = OutboundChannel.CAINIAO,
                    code = official,
                    sourceLabel = "菜鸟身份码",
                    expireLabel = formatExpireHint(config.cainiaoIdentityExpireAt, config.cainiaoIdentityExpire),
                    isCustomOverride = false,
                )
            }
            return OutboundCodeInfo(
                channel = OutboundChannel.CAINIAO,
                code = "",
                sourceLabel = if (credentials.any { it.app == Apps.CAINIAO && it.token.isNotEmpty() }) "同步中" else "未登录",
            )
        }

    /** Independent PDD global outbound identity barcode (auto-fetched via PDD Trackbox API). */
    val pddOutbound: OutboundCodeInfo
        get() {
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
            if (official.isNotEmpty()) {
                return OutboundCodeInfo(
                    channel = OutboundChannel.PDD,
                    code = official,
                    sourceLabel = "拼多多身份码",
                    expireLabel = formatExpireHint(config.pddIdentityExpireAt, ""),
                    isCustomOverride = false,
                )
            }
            // Fallback ONLY to a dedicated PDD scan_code (parcel.barcode), never pickupCode or Cainiao.
            val pddScan = defaultReady.firstOrNull { it.parcel.app == Apps.PDD && it.parcel.barcode.isNotEmpty() }
                ?: parcelUis.firstOrNull { it.parcel.app == Apps.PDD && it.parcel.barcode.isNotEmpty() }
            if (pddScan != null) {
                return OutboundCodeInfo(
                    channel = OutboundChannel.PDD,
                    code = pddScan.parcel.barcode,
                    sourceLabel = "单包扫码",
                    isCustomOverride = false,
                )
            }
            return OutboundCodeInfo(
                channel = OutboundChannel.PDD,
                code = "",
                sourceLabel = if (credentials.any { it.app == Apps.PDD && it.token.isNotEmpty() }) "同步中" else "未登录",
            )
        }

    fun outboundInfo(channel: OutboundChannel): OutboundCodeInfo = when (channel) {
        OutboundChannel.CAINIAO -> cainiaoOutbound
        OutboundChannel.PDD -> pddOutbound
    }

    private var token = 0

    /** Zero-latency re-filter; an account that vanished after a refresh falls back to "全部". */
    fun select(uid: String?) {
        val next = if (uid == null) null else uid.takeIf { u -> accounts.any { it.uid == u } }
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
                val accs = db.accounts()
                val rawParcels = db.parcels(null)
                val uis = ArrayList<ParcelUi>(rawParcels.size)
                // rawParcels is already ordered by updated_at DESC from SQLite.
                for (p in rawParcels) {
                    uis.add(p.toUi())
                }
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
        val parcelsChanged = allParcels != snap.parcels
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
        val nextSelected = selectedUid?.takeIf { u -> snap.accounts.any { it.uid == u } }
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

    suspend fun deleteAccount(app: String, uid: String) {
        withContext(Dispatchers.IO) { db.deleteAccount(app, uid) }
        if (selectedUid == uid) selectedUid = null
        refresh(initial = false)
    }

    /** Saves (or clears when blank) the channel-specific outbound barcode. */
    suspend fun saveOutboundCode(channel: OutboundChannel, raw: String) {
        val clean = raw.trim().filter { it.code in 0x20..0x7E }
        val key = when (channel) {
            OutboundChannel.CAINIAO -> "cainiao_custom_outbound"
            OutboundChannel.PDD -> "pdd_outbound_code"
        }
        withContext(Dispatchers.IO) { db.setConfig(key, clean) }
        config = when (channel) {
            OutboundChannel.CAINIAO -> config.copy(cainiaoCustomOutbound = clean)
            OutboundChannel.PDD -> config.copy(pddOutboundCode = clean)
        }
    }

    /** Calls the channel's live identity-code API (Cainiao MTOP broker or PDD Trackbox API). */
    suspend fun refreshOutbound(ctx: Context, channel: OutboundChannel): String = when (channel) {
        OutboundChannel.CAINIAO -> refreshCainiaoOutbound(ctx)
        OutboundChannel.PDD -> refreshPddOutbound(ctx)
    }

    /** Automatically fetches/renews the channel's outbound code when missing or near expiry. */
    suspend fun ensureOutboundFresh(ctx: Context, channel: OutboundChannel, force: Boolean = false) {
        val now = System.currentTimeMillis()
        when (channel) {
            OutboundChannel.PDD -> {
                if (config.pddOutboundCode.isNotEmpty()) return
                val hasToken = credentials.any { it.app == Apps.PDD && it.token.isNotEmpty() }
                val missing = config.pddIdentityCode.isEmpty()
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
                if (config.cainiaoCustomOutbound.isNotEmpty()) return
                val hasCred = credentials.any { it.app == Apps.CAINIAO && it.token.isNotEmpty() }
                val missing = config.cainiaoIdentityCode.isEmpty()
                val expiringSoon = if (hasCred) {
                    config.cainiaoIdentityExpireAt <= now + 90_000L
                } else {
                    config.cainiaoIdentityExpireAt in 1L..(now + 90_000L)
                }
                if (!force && !missing && !expiringSoon) return
                if (!force && now - lastAutoCainiaoFetchMs < 25_000L) return
                lastAutoCainiaoFetchMs = now
                refreshCainiaoOutbound(ctx, allowBrokerFallback = !hasCred, brokerTimeoutMs = 3_000L)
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

    /**
     * Fetches Cainiao's 20-char global station outbound barcode directly from the user's saved
     * Taobao/Cainiao login state (no Cainiao App background process needed), with local offline
     * TOTP and optional broker fallback.
     */
    suspend fun refreshCainiaoOutbound(
        ctx: Context,
        allowBrokerFallback: Boolean = true,
        brokerTimeoutMs: Long = 3_500L,
    ): String {
        if (refreshingCainiaoCode) return "正在同步菜鸟出库码…"
        refreshingCainiaoCode = true
        return try {
            val preferredUid = selectedUid?.takeIf { u ->
                accounts.any { it.uid == u && it.app == Apps.CAINIAO }
            }
            val res = withContext(Dispatchers.IO) {
                CainiaoOutbound.fetchIdentityCode(
                    ctx = ctx.applicationContext,
                    preferredUid = preferredUid,
                    allowBrokerFallback = allowBrokerFallback,
                    brokerTimeoutMs = brokerTimeoutMs,
                )
            }
            refresh(initial = false, silent = true)
            if (res.ok && res.code.isNotEmpty()) {
                if (res.source == "offline_totp") "已离线生成菜鸟出库码" else "已更新菜鸟出库码"
            } else {
                "获取失败：${res.error.ifEmpty { "请先登录菜鸟/淘宝" }.take(44)}"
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

    private fun formatExpireHint(expireAtMs: Long, rawFallback: String): String {
        val nowMs = System.currentTimeMillis()
        val targetMs = if (expireAtMs > 0L) {
            expireAtMs
        } else {
            val num = rawFallback.trim().toLongOrNull() ?: return ""
            when {
                num > 1_000_000_000_000L -> num
                num > 1_000_000_000L -> num * 1000L
                else -> return ""
            }
        }
        val diffSec = ((targetMs - nowMs) / 1000L).toInt()
        return when {
            diffSec <= 0 -> "待刷新"
            diffSec < 60 -> "即将刷新"
            diffSec < 3600 -> "${(diffSec + 59) / 60}分钟有效"
            diffSec < 24 * 3600 -> "${diffSec / 3600}小时有效"
            else -> "长期有效"
        }
    }

    /**
     * In the "全部" view, collapse identical physical parcels across apps (same trackingNo OR
     * same normalized pickupCode when at least one row has no trackingNo) into a single row,
     * keeping the richest / most advanced lifecycle state.
     */
    private fun deduplicateAcrossApps(uis: List<ParcelUi>): List<ParcelUi> {
        if (uis.size <= 1) return uis
        val byTrack = LinkedHashMap<String, Int>(uis.size)
        val byCode = LinkedHashMap<String, Int>(uis.size)
        val out = ArrayList<ParcelUi>(uis.size)
        for (ui in uis) {
            val tn = ui.parcel.trackingNo.trim().uppercase()
            val code = ui.pickupCode.filter { it.isLetterOrDigit() }.uppercase()
            val existingIdx = when {
                tn.isNotEmpty() && byTrack.containsKey(tn) -> byTrack[tn]
                code.isNotEmpty() && byCode.containsKey(code) -> {
                    val idx = byCode[code]!!
                    val prevTn = out[idx].parcel.trackingNo.trim().uppercase()
                    // Only collapse by pickupCode if at least one side lacks trackingNo (or tracking matches).
                    if (tn.isEmpty() || prevTn.isEmpty() || tn == prevTn) idx else null
                }
                else -> null
            }
            if (existingIdx == null) {
                val idx = out.size
                out.add(ui)
                if (tn.isNotEmpty()) byTrack[tn] = idx
                if (code.isNotEmpty()) byCode[code] = idx
            } else if (richnessScore(ui) > richnessScore(out[existingIdx])) {
                out[existingIdx] = ui
                if (tn.isNotEmpty()) byTrack[tn] = existingIdx
                if (code.isNotEmpty()) byCode[code] = existingIdx
            }
        }
        return out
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
