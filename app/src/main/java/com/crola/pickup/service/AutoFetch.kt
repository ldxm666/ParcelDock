package com.crola.pickup.service

import android.content.Context
import android.util.Log
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.model.Apps
import com.crola.pickup.standalone.cainiao.CainiaoCredential
import com.crola.pickup.standalone.cainiao.CainiaoFetcher
import com.crola.pickup.standalone.cainiao.CainiaoOutbound
import com.crola.pickup.standalone.cainiao.TaobaoAuth
import com.crola.pickup.standalone.douyin.DouyinAuth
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
    private const val MIN_INTERVAL_MS = 60_000L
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
    private val running = AtomicBoolean(false)
    @Volatile
    private var lastRun = 0L
    @Volatile
    private var lastCredTrigger = 0L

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
        if (cnCreds.isNotEmpty()) {
            var written = 0
            var ok = 0
            for (row in cnCreds) {
                val cookies = CainiaoCredential.parse(row.token)
                if (cookies.isEmpty()) continue
                val base = TaobaoAuth.from(cookies)
                val auth = base.copy(uid = row.uid, label = base.label.ifEmpty { row.label })
                val out = try {
                    CainiaoFetcher.fetch(auth)
                } catch (t: Throwable) {
                    Log.w(TAG, "cainiao fetch threw: ${t.message}")
                    null
                } ?: continue
                if (out.ok) ok++
                if (out.parcels.isNotEmpty()) {
                    written += db.upsertParcels(out.parcels)
                }
                Log.i(TAG, "cainiao ${row.uid.takeLast(4)}: ok=${out.ok} count=${out.sessionCount} parcels=${out.parcels.size}")
            }
            refreshed += ok
            summary.append(" cainiao=").append(cnCreds.size).append("acct/").append(written).append("written")
            val nowMs = System.currentTimeMillis()
            val needCnCode = cfg.cainiaoCustomOutbound.isEmpty() && (
                cfg.cainiaoIdentityCode.isEmpty() ||
                    cfg.cainiaoIdentityExpireAt in 1L..(nowMs + 5 * 60_000L)
                )
            if (needCnCode) {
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
                val cookies = DouyinCredential.parse(row.token)
                if (cookies.isEmpty()) continue
                val auth = DouyinAuth.from(cookies, row.uid, row.label)
                val out = runCatching { DouyinFetcher.fetch(auth) }.getOrNull() ?: continue
                if (out.auth.hasLogin && out.auth.uid != row.uid && row.uid.isNotEmpty()) {
                    runCatching {
                        db.mergeAccount(Apps.DOUYIN, row.uid, out.auth.uid)
                        db.upsertCredential(
                            Apps.DOUYIN,
                            out.auth.uid,
                            DouyinCredential.snapshot(out.auth.cookies),
                            DouyinCredential.KIND_DOUYIN_COOKIE,
                            System.currentTimeMillis(),
                        )
                        db.upsertAccount(Apps.DOUYIN, out.auth.uid, out.auth.label, "", System.currentTimeMillis())
                        db.deleteCredential(Apps.DOUYIN, row.uid)
                        db.deleteAccount(Apps.DOUYIN, row.uid)
                    }
                }
                if (out.ok) dyOk++
                if (out.parcels.isNotEmpty()) dyWritten += db.upsertParcels(out.parcels)
            }
            refreshed += dyOk
            summary.append(" douyin=").append(dyCreds.size).append("acct/").append(dyWritten).append("written")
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
}
