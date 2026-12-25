package com.crola.pickup.service

import android.content.Context
import android.util.Log
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.model.Apps
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.standalone.cainiao.CainiaoCredential
import com.crola.pickup.standalone.cainiao.CainiaoFetcher
import com.crola.pickup.standalone.cainiao.CainiaoMtopBridge
import com.crola.pickup.standalone.cainiao.CainiaoOutbound
import com.crola.pickup.standalone.cainiao.MtopClient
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
        var primaryCnAuth: TaobaoAuth? = null
        if (cnCreds.isNotEmpty()) {
            var written = 0
            var ok = 0
            for (row in cnCreds) {
                val cookies = CainiaoCredential.parse(row.token)
                if (cookies.isEmpty()) continue
                val base = TaobaoAuth.from(cookies)
                if (!base.hasLogin || base.uid != row.uid) continue
                val auth = base.copy(label = base.label.ifEmpty { row.label })
                if (primaryCnAuth == null) primaryCnAuth = auth
                val out = try {
                    CainiaoFetcher.fetch(auth)
                } catch (t: Throwable) {
                    Log.w(TAG, "cainiao fetch threw: ${t.message}")
                    null
                } ?: continue
                if (out.ok) ok++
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
        val cnAuth = primaryCnAuth
        if (cnAuth != null) {
            val enrichedCount = enrichActiveParcelsViaCainiao(ctx, db, cnAuth)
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

    private fun enrichActiveParcelsViaCainiao(
        ctx: Context,
        db: PickupDb,
        cnAuth: TaobaoAuth,
    ): Int {
        val all = db.parcels(null)
        val candidates = ArrayList<com.crola.pickup.model.Parcel>()
        val seenTn = HashSet<String>()
        for (p in all) {
            val tn = p.trackingNo.trim().uppercase()
            if (tn.isEmpty() || p.pickupCode.isNotEmpty() || ParcelFields.collected(p.status)) continue
            if (seenTn.add(tn)) candidates.add(p)
            if (candidates.size >= 8) break
        }
        if (candidates.isEmpty()) return 0

        // Discover the user's known Cainiao stationId/stationType from recent Cainiao raw records (if any).
        var fallbackStationId = ""
        var fallbackStationType = "1"
        for (p in all) {
            if (p.app != Apps.CAINIAO || p.raw.isEmpty()) continue
            val sid = STATION_ID_RE.find(p.raw)?.groupValues?.get(1).orEmpty()
            if (sid.isNotEmpty()) {
                fallbackStationId = sid
                fallbackStationType = STATION_TYPE_RE.find(p.raw)?.groupValues?.get(1).orEmpty().ifEmpty { "1" }
                break
            }
        }

        val client = MtopClient(cnAuth.cookieHeader)
        val updates = ArrayList<com.crola.pickup.model.Parcel>()
        var brokerTried = 0
        for (p in candidates) {
            val enriched = runCatching { CainiaoFetcher.enrichTracking(cnAuth, p.trackingNo, client) }.getOrNull()
            var nextCode = enriched?.pickupCode.orEmpty().ifEmpty { p.pickupCode }
            val nextStation = p.stationName.ifEmpty { enriched?.stationName.orEmpty() }
            val nextCarrier = p.carrier.ifEmpty { enriched?.carrier.orEmpty() }
            val nextStatus = when {
                enriched != null && ParcelFields.collected(enriched.status) -> enriched.status
                enriched != null && ParcelFields.awaitingPickup(enriched.status) -> enriched.status
                p.status.isEmpty() && enriched != null -> enriched.status
                else -> p.status
            }
            val nextTs = maxOf(p.updatedAt, enriched?.updatedAt ?: 0L)

            // If arrived at a Cainiao Station and still missing pickupCode, opportunistically ask
            // the in-app Cainiao MTOP broker (returns packageInfoDTO.pickupCode when Cainiao is alive).
            val atCainiaoStation = nextCode.isEmpty() && !ParcelFields.collected(nextStatus) && (
                nextStation.contains("菜鸟") || ParcelFields.awaitingPickup(nextStatus)
                )
            if (atCainiaoStation && brokerTried < 3) {
                val sid = STATION_ID_RE.find(p.raw)?.groupValues?.get(1).orEmpty().ifEmpty { fallbackStationId }
                val stype = STATION_TYPE_RE.find(p.raw)?.groupValues?.get(1).orEmpty().ifEmpty { fallbackStationType }
                if (sid.isNotEmpty()) {
                    brokerTried++
                    val reply = runCatching {
                        CainiaoMtopBridge.fetchStationPackage(ctx, sid, stype, p.trackingNo, timeoutMs = 2_000L)
                    }.getOrNull()
                    if (reply?.ok == true && reply.data != null) {
                        val dto = reply.data.optJSONObject("packageInfoDTO") ?: reply.data
                        val code = ParcelFields.pickupFrom(dto)
                            .ifEmpty { ParcelFields.pickupFrom(dto, listOf("authCode")) }
                        if (code.isNotEmpty()) nextCode = code
                    }
                }
            }

            if (nextCode != p.pickupCode || nextStation != p.stationName ||
                nextCarrier != p.carrier || nextStatus != p.status
            ) {
                updates.add(
                    p.copy(
                        pickupCode = nextCode,
                        codeType = if (nextCode.isNotEmpty()) "pickup_code" else p.codeType,
                        stationName = nextStation,
                        carrier = nextCarrier,
                        status = nextStatus,
                        updatedAt = nextTs,
                    )
                )
            }
        }
        if (updates.isNotEmpty()) {
            db.upsertParcels(updates)
        }
        return updates.size
    }
}
