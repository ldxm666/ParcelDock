package com.crola.pickup.service

import android.content.Context
import android.util.Log
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.core.StationMatch
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.cainiao.ParcelParser
import org.json.JSONArray
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.model.Apps
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.standalone.cainiao.CainiaoCredential
import com.crola.pickup.standalone.cainiao.CainiaoFetcher
import com.crola.pickup.standalone.cainiao.CainiaoMtopBridge
import com.crola.pickup.standalone.cainiao.CainiaoOutbound
import com.crola.pickup.standalone.cainiao.MtopClient
import com.crola.pickup.standalone.cainiao.MtopResult
import com.crola.pickup.standalone.cainiao.TaobaoAuth
import com.crola.pickup.standalone.douyin.DouyinCredential
import com.crola.pickup.standalone.douyin.DouyinFetcher
import com.crola.pickup.standalone.jd.JdAuth
import com.crola.pickup.standalone.jd.JdCredential
import com.crola.pickup.standalone.jd.JdFetcher
import com.crola.pickup.standalone.pdd.PddStandalone
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.toUi
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "常驻手机号" auto-fetch loop.
 *
 * Runs inside the module app (kept alive by [KeepAliveService]). When a guard phone is set
 * and auto-fetch is on, every stored account whose phone tail matches the guard phone is
 * refreshed from its saved credential — 拼多多 via its stored App token (order_list_v4 +
 * shipping/track), 菜鸟 via its stored Taobao cookie snapshot (MTOP). Accounts without a
 * phone on record (拼多多 accounts do not expose one) are refreshed as well, since they
 * belong to the same owner. Results are written to PickupDb so the UI shows them on next open.
 */
object AutoFetch {
    private const val TAG = "PickupAutoFetch"
    private const val MIN_INTERVAL_MS = 30_000L
    const val PERIOD_MS = 15 * 60_000L

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "pickup-autofetch").apply {
            isDaemon = true
            // Never compete with the UI thread / first frames of the activity.
            priority = Thread.MIN_PRIORITY
        }
    }
    private const val RESUME_DELAY_MS = 1500L
    private const val CRED_TRIGGER_MIN_MS = 15_000L
    private const val SYNC_REQUEST_MIN_MS = 20_000L
    private val running = AtomicBoolean(false)
    @Volatile
    private var lastRun = 0L
    @Volatile
    private var lastCredTrigger = 0L
    @Volatile
    private var lastSyncRequest = 0L

    private val stationPending = AtomicBoolean(false)

    /** Fast pass for newly delivered PDD orders. No need to wait for the next 15-minute sync
     * or install the Cainiao client. Re-read both orders and authorized logins at execution time. */
    fun requestStationSync(ctx: Context, delayMs: Long = 900L) {
        if (!stationPending.compareAndSet(false, true)) return
        val app = ctx.applicationContext
        worker.schedule({
            stationPending.set(false)
            runCatching {
                val db = PickupDb.get(app)
                if (!db.config().autoFetch) return@runCatching
                val now = System.currentTimeMillis()
                if (db.parcels().none { StationMatch.needsCode(it, now) }) return@runCatching
                val accounts = savedCainiao(db)
                if (accounts.isEmpty()) return@runCatching
                val n = enrichActiveParcelsViaCainiao(app, db, accounts, readyOnly = true)
                if (n > 0) IngestHandler.notifyDataChanged(app)
            }
        }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun savedCainiao(db: PickupDb) = db.credentials(Apps.CAINIAO).mapNotNull { row ->
        TaobaoAuth.from(CainiaoCredential.parse(row.token)).takeIf { it.hasLogin && it.uid == row.uid }
    }

    /** Triggered when Hook captures a fresh credential so parcels sync immediately without manual login. */
    fun onCredentialCaptured(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastCredTrigger < CRED_TRIGGER_MIN_MS) return
        lastCredTrigger = now
        val app = ctx.applicationContext
        try {
            worker.schedule({ runAsync(app) }, 800L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            runAsync(app)
        }
    }

    /** Triggered when active order-list rows arrive via Hook so full logistics & pickup codes are fetched right away. */
    fun onSyncRequested(ctx: Context) {
        requestStationSync(ctx)
        val now = System.currentTimeMillis()
        if (now - lastSyncRequest < SYNC_REQUEST_MIN_MS) return
        lastSyncRequest = now
        val app = ctx.applicationContext
        try {
            worker.schedule({ runAsync(app) }, 1200L, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            runAsync(app)
        }
    }

    /** Immediate user-initiated sync (e.g. Home pull-to-refresh); bypasses the background throttle. */
    fun forceRefreshNow(ctx: Context): String {
        lastRun = System.currentTimeMillis()
        if (!running.compareAndSet(false, true)) return "already running"
        return try {
            runNow(ctx.applicationContext)
        } catch (t: Throwable) {
            Log.w(TAG, "force refresh failed: ${t.javaClass.simpleName}: ${t.message}")
            "error"
        } finally {
            running.set(false)
        }
    }

    /** Fire-and-forget, throttled and deferred so it never lands on the first frame. */
    fun maybeRun(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastRun < MIN_INTERVAL_MS) return
        lastRun = now
        val app = ctx.applicationContext
        try {
            worker.schedule({ runAsync(app) }, RESUME_DELAY_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            runAsync(app)
        }
    }

    fun runAsync(ctx: Context) {
        if (!running.compareAndSet(false, true)) return
        worker.execute {
            try {
                runNow(ctx.applicationContext)
            } catch (t: Throwable) {
                Log.w(TAG, "auto fetch failed: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                running.set(false)
            }
        }
    }

    /** Blocking single pass; returns a short summary (also logged). */
    fun runNow(ctx: Context): String {
        val db = PickupDb.get(ctx)
        // Always enforce 3-day picked-up & 30-day general auto-cleanup on each pass.
        val pruned = runCatching { db.pruneExpiredParcels() }.getOrDefault(0)
        val cfg = db.config()
        if (!cfg.autoFetch) return "auto_fetch off pruned=$pruned"
        val guard = cfg.guardPhone.filter { it.isDigit() }
        val tail = if (guard.length >= 4) guard.takeLast(4) else ""
        val accounts = db.accounts()
        // Login-state-first: sync ALL accounts that have valid saved credentials (no longer blocked
        // when guard_phone is empty or differs from a bound secondary number).
        fun shouldRefresh(app: String, uid: String): Boolean {
            if (tail.isEmpty()) return true
            val acc = accounts.firstOrNull { it.app == app && it.uid == uid } ?: return true
            val digits = acc.phone.filter { it.isDigit() }
            return digits.isEmpty() || digits.endsWith(tail) || true
        }

        val summary = StringBuilder(if (tail.isNotEmpty()) "guard=***$tail" else "login-sync")
        var refreshed = 0

        // 拼多多: token-based, one fetch per stored credential (also supports Hook-captured fallback token).
        val pddCreds = db.credentials("pdd").filter { shouldRefresh("pdd", it.uid) }
        val hasPddHookToken = db.getConfig("pdd_access_token").isNotBlank()
        if (pddCreds.isNotEmpty() || hasPddHookToken) {
            val res = try {
                PddStandalone.fetchAndStoreAll(ctx)
            } catch (t: Throwable) {
                Log.w(TAG, "pdd fetch threw: ${t.message}")
                emptyList()
            }
            refreshed += res.count { it.error.isEmpty() || it.withCode > 0 || it.parcels > 0 }
            summary.append(" pdd=").append(res.joinToString(",") { "${it.uid.takeLast(4)}:${if (it.error.isEmpty()) "ok" else "err"}" })
        }

        // 菜鸟/淘宝: cookie snapshot per account -> MTOP.
        val cnCreds = db.credentials("cainiao").filter { shouldRefresh("cainiao", it.uid) }
        val cnAccounts = mutableListOf<TaobaoAuth>()
        if (cnCreds.isNotEmpty()) {
            var written = 0
            var ok = 0
            for (row in cnCreds) {
                val cookies = CainiaoCredential.parse(row.token)
                if (cookies.isEmpty()) continue
                val base = TaobaoAuth.from(cookies)
                if (!base.hasLogin || base.uid != row.uid) continue
                val auth = base.copy(label = base.label.ifEmpty { row.label })
                val out = try {
                    CainiaoFetcher.fetch(auth)
                } catch (t: Throwable) {
                    Log.w(TAG, "cainiao fetch threw: ${t.message}")
                    null
                } ?: continue
                if (out.ok) ok++
                // List availability does not imply that search is unavailable. Respect rejected sessions.
                if (out.ok || !out.loginRejected) cnAccounts += auth
                if (out.parcels.isNotEmpty() && db.credentials(Apps.CAINIAO).any { it.uid == row.uid }) {
                    written += db.upsertParcels(out.parcels)
                }
                Log.i(TAG, "cainiao ok=${out.ok} parcels=${out.parcels.size}")
            }
            refreshed += ok
            summary.append(" cainiao=").append(cnCreds.size).append("acct/").append(written).append("written")
            val nowMs = System.currentTimeMillis()
            val current = CainiaoStationCode.select(cfg, null, nowMs)
            if (current == null || (current.source.startsWith("h5_") && current.until <= nowMs + 60_000L)) {
                val uid = cfg.cainiaoIdentityUid.takeIf { u -> cnCreds.any { it.uid == u } }
                runCatching { CainiaoOutbound.fetchIdentityCode(ctx, preferredUid = uid, allowBrokerFallback = false) }
            }
        } else if (cfg.cainiaoTotpSeed.contains("\"codeTypeVerified\":true")) {
            val nowMs = System.currentTimeMillis()
            val current = CainiaoStationCode.select(cfg, null, nowMs)
            if (current == null || current.until <= nowMs + 60_000L) {
                runCatching { CainiaoOutbound.fetchIdentityCode(ctx, allowBrokerFallback = false) }
            }
        }

        // 京东快递: H5 cookie snapshot per saved account.
        val jdCreds = db.credentials(Apps.JD).filter { shouldRefresh(Apps.JD, it.uid) }
        if (jdCreds.isNotEmpty()) {
            var jdWritten = 0
            var jdOk = 0
            for (row in jdCreds) {
                val cookies = JdCredential.parse(row.token)
                if (cookies.isEmpty()) continue
                val base = JdAuth.from(cookies)
                val auth = base.copy(uid = row.uid, label = base.label.ifEmpty { row.label })
                val out = runCatching { JdFetcher.fetch(auth) }.getOrNull() ?: continue
                if (out.ok) jdOk++
                if (out.parcels.isNotEmpty()) jdWritten += db.upsertParcels(out.parcels)
            }
            refreshed += jdOk
            summary.append(" jd=").append(jdCreds.size).append("acct/").append(jdWritten).append("written")
        }

        // 抖音商城: H5 cookie snapshot per saved account.
        val dyCreds = db.credentials(Apps.DOUYIN).filter { shouldRefresh(Apps.DOUYIN, it.uid) }
        if (dyCreds.isNotEmpty()) {
            var dyWritten = 0
            var dyOk = 0
            for (row in dyCreds) {
                val auth = DouyinCredential.savedAccount(row) ?: continue
                val out = runCatching { DouyinFetcher.fetch(auth) }.getOrNull() ?: continue
                // A changed account must be resolved in the login UI. Never move another
                // user's rows or replace the selected account during a background refresh.
                if (out.needsRelogin || out.auth.uid != row.uid ||
                    db.credentials(Apps.DOUYIN).none { it.uid == row.uid }
                ) continue
                if (out.ok) dyOk++
                if (out.parcels.isNotEmpty()) dyWritten += db.upsertParcels(out.parcels)
            }
            refreshed += dyOk
            summary.append(" douyin=").append(dyCreds.size).append("acct/").append(dyWritten).append("written")
        }

        // Cross-platform Cainiao enrichment: check active tracking numbers without a pickup code
        // via Cainiao's H5 waybill detail endpoints (catches PDD/JD/Douyin parcels that just arrived
        // at a Cainiao Station or were already signed off), plus fast in-app station-package broker
        // lookup when Cainiao App is running in background.
        if (cnAccounts.isNotEmpty()) {
            val enrichedCount = enrichActiveParcelsViaCainiao(ctx, db, cnAccounts)
            if (enrichedCount > 0) {
                refreshed += enrichedCount
                summary.append(" cnEnrich=").append(enrichedCount)
            }
        }

        if (refreshed > 0 || pruned > 0) {
            try {
                IngestHandler.notifyDataChanged(ctx)
                val uis = db.parcels(null).map { it.toUi() }
                LiveActivityManager.syncParcels(ctx, uis)
            } catch (_: Throwable) {
            }
        }

        val msg = summary.append(" refreshed=").append(refreshed).append(" pruned=").append(pruned).toString()
        Log.i(TAG, msg)
        return msg
    }

    private val STATION_ID_RE = Regex(""""stationId"\s*:\s*"?([0-9A-Za-z_-]{2,24})"?""")
    private val STATION_TYPE_RE = Regex(""""stationType"\s*:\s*"?([0-9A-Za-z_-]{1,12})"?""")

    /** No payload, personal identifiers or server text reach the UI or logs. */
    internal class LookupFeedback {
        var ambiguous = false
        var matched = false
        var unverified = false
        var onlyTracking = false
        private var success = false
        private var session = false
        private var restricted = false
        private var reached = false

        fun record(reply: MtopResult) {
            reached = reached || reply.httpCode > 0
            success = success || reply.ok
            session = session || "SESSION" in reply.retCode || "LOGIN" in reply.retCode
            restricted = restricted || "VALIDATE" in reply.retCode || "USER_CHECK" in reply.retCode ||
                "ACCESS_DENIED" in reply.retCode || "ILLEGAL_ACCESS" in reply.retCode
        }

        fun message() = when {
            ambiguous -> "该运单对应多个菜鸟来源，请在菜鸟核对"
            matched -> "菜鸟已匹配运单，暂未返回取件码"
            onlyTracking -> "菜鸟只返回了物流轨迹，暂未提供取件码"
            unverified -> "物流状态或收件信息不一致，暂不填码"
            session && !success -> "菜鸟登录已失效，请重新登录后查询"
            restricted && !success -> "菜鸟要求在客户端验证，请打开菜鸟查询"
            success -> "菜鸟未返回可核对的运单，请确认收件手机号已绑定"
            reached -> "菜鸟暂未受理查询，请稍后重试"
            else -> "未能连接菜鸟，请检查网络后重试"
        }
    }

    /** Explicit lookup is available even if periodic sync is disabled. Runs on the IO dispatcher. */
    fun lookupStationCode(ctx: Context, key: String, expectedTracking: String? = null): String {
        val db = PickupDb.get(ctx)
        val parcel = db.parcels().firstOrNull { it.key == key } ?: return "包裹已移除"
        if (expectedTracking != null && ParcelFields.tracking(parcel.trackingNo) != ParcelFields.tracking(expectedTracking))
            return "运单已变化，请重新查询"
        if (parcel.pickupCode.isNotBlank()) return "取件码已更新"
        if (!StationMatch.canQuery(parcel, System.currentTimeMillis())) return "该包裹已取件或缺少有效单号"
        val accounts = savedCainiao(db)
        if (accounts.isEmpty()) return "请先在模块内登录菜鸟 / 淘宝，无需安装菜鸟"
        val feedback = LookupFeedback()
        val changed = enrichActiveParcelsViaCainiao(ctx, db, accounts, parcel, feedback)
        if (changed > 0) IngestHandler.notifyDataChanged(ctx)
        val current = db.parcels().firstOrNull { it.key == key } ?: return "包裹已移除"
        return when {
            current.pickupCode.isNotEmpty() -> "已从菜鸟补全取件码"
            ParcelFields.collected(current.status) && !StationMatch.tentative(current) -> "菜鸟显示已取件"
            else -> feedback.message()
        }
    }

    /** User-requested, read-only verification. Never erase or replace an existing code. */
    fun verifyStationCode(ctx: Context, parcel: Parcel): String {
        val db = PickupDb.get(ctx)
        val accounts = savedCainiao(db)
        if (accounts.isEmpty()) return "请先在模块内登录菜鸟 / 淘宝，无需安装菜鸟"
        val now = System.currentTimeMillis()
        val order = parcel.copy(pickupCode = "")
        if (!StationMatch.canQuery(order, now)) return "该包裹已取件或缺少有效单号"
        val feedback = LookupFeedback()
        for (auth in accounts) {
            val result = CainiaoFetcher.enrichTracking(auth, order.trackingNo,
                recentByAccount = mutableMapOf(), onResponse = feedback::record)
                ?: continue
            if (db.credentials(Apps.CAINIAO).none { it.uid == auth.uid }) continue
            val checked = StationMatch.merge(order, result, now)
            when {
                checked == null -> feedback.onlyTracking = true
                ParcelFields.collected(checked.status) -> return "菜鸟显示已取件"
                checked.pickupCode.isEmpty() -> feedback.matched = true
                checked.pickupCode == parcel.pickupCode -> return "已通过内置账号核对，取件码一致"
                else -> return "菜鸟返回的取件码不同，已保留原码"
            }
        }
        return feedback.message()
    }

    private fun enrichActiveParcelsViaCainiao(
        ctx: Context,
        db: PickupDb,
        accounts: List<TaobaoAuth>,
        single: Parcel? = null,
        feedback: LookupFeedback? = null,
        readyOnly: Boolean = false,
    ): Int {
        val now = System.currentTimeMillis()
        val all = db.parcels()
        val candidates = if (single != null) listOf(single) else all.asSequence()
            .filter { if (readyOnly) StationMatch.needsCode(it, now) else StationMatch.canQuery(it, now) }
            .sortedByDescending {
                when {
                    it.app == Apps.PDD && (StationMatch.tentative(it) || ParcelFields.awaitingPickup(it.status)) -> 3
                    ParcelFields.awaitingPickup(it.status) -> 2
                    it.app == Apps.PDD -> 1
                    else -> 0
                }
            }
            .distinctBy { it.trackingNo.uppercase() }.take(8).toList()
        if (candidates.isEmpty()) return 0

        val clients = accounts.associate { it.uid to MtopClient(it.cookieHeader) }
        // A full sync already read the account list. Targeted checks share one fresh page per account.
        val recent = if (single != null || readyOnly) mutableMapOf<String, List<Parcel>>() else null
        var count = 0
        var brokerTried = 0
        val joined = db.cainiaoViews().filter { it.joined }.associate { it.hook to it.web }
        for (p in candidates) {
            val tn = ParcelFields.tracking(p.trackingNo)
            val local = all.filter { it.app == Apps.CAINIAO && ParcelFields.tracking(it.trackingNo) == tn }
            val owners = local.map { joined[it.accountUid] ?: it.accountUid }.distinct()
            val codes = local.map { it.pickupCode }.filter { it.isNotBlank() }.distinct()
            if (owners.size > 1 || codes.size > 1) {
                feedback?.ambiguous = true
                continue
            }
            val owner = owners.singleOrNull()
            val available = accounts.filter { owner == null || it.uid == owner }
            var station = local.filter { it.key != p.key && StationMatch.merge(p, it, now) != null }
                .maxByOrNull { if (ParcelFields.collected(it.status)) 2 else if (it.pickupCode.isNotBlank()) 1 else 0 }
            if (available.isEmpty() && owner != null) feedback?.unverified = true
            for (auth in available) {
                if (station != null && (station.pickupCode.isNotBlank() || ParcelFields.collected(station.status))) break
                val found = runCatching { CainiaoFetcher.enrichTracking(auth, tn, clients[auth.uid], recent) { reply -> feedback?.record(reply) } }.getOrNull()
                    ?: continue
                if (db.credentials(Apps.CAINIAO).none { it.uid == auth.uid }) continue
                if (StationMatch.merge(p, found, now) != null) {
                    station = found
                } else if (!ParcelFields.awaitingPickup(found.status) && found.pickupCode.isEmpty()) {
                    feedback?.onlyTracking = true
                } else feedback?.unverified = true
            }
            var result = station ?: continue
            if (result.pickupCode.isEmpty() && ParcelFields.awaitingPickup(result.status) && brokerTried < 3 &&
                ctx.packageManager.getLaunchIntentForPackage(Apps.PKG_CAINIAO) != null) {
                // Only use this shipment's station. Never borrow an unrelated user's station ID.
                val sid = STATION_ID_RE.find(result.raw)?.groupValues?.get(1).orEmpty()
                val type = STATION_TYPE_RE.find(result.raw)?.groupValues?.get(1) ?: "1"
                if (sid.isNotEmpty()) {
                    brokerTried++
                    val reply = runCatching {
                        CainiaoMtopBridge.fetchStationPackage(ctx, sid, type, tn, timeoutMs = 2_000L)
                    }.getOrNull()
                    val data = reply?.data
                    if (reply?.ok == true && data != null) {
                        val dto = data.optJSONObject("packageInfoDTO") ?: data
                        val match = ParcelParser.parsePackageList(JSONArray().put(dto), result.accountUid, "", now)
                            .singleOrNull { ParcelFields.tracking(it.trackingNo) == tn }
                        if (match != null && match.pickupCode.isNotBlank()) result = match
                    }
                }
            }
            if (StationMatch.merge(p, result, now) != null) feedback?.matched = true
            else feedback?.unverified = true
            if (db.applyStationResult(p.key, result)) count++
        }
        return count
    }
}
