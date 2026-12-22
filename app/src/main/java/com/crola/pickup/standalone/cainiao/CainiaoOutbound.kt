package com.crola.pickup.standalone.cainiao

import android.content.Context
import android.util.Log
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import org.json.JSONObject

/**
 * Built-in standalone Cainiao station outbound barcode fetcher (Code 128, `CS...`).
 *
 * Mirrors [com.crola.pickup.standalone.pdd.PddStandalone.fetchIdentityCode]: works directly
 * inside ParcelDock from the user's saved Taobao/Cainiao login cookies — NO Cainiao App
 * background process required!
 *
 * Resolution order:
 *  1. Built-in H5 login-state direct fetch via `mtop.cainiao.nbpickup.identity.code.mini.app`
 *     (the exact official endpoint used by Cainiao's Taobao H5 identity-code page, returning a
 *     20-char `CS20...` / `CS10...` station identity barcode valid for ~30 min).
 *  2. Local offline TOTP engine ([CainiaoTotpGenerator]) if an unexpired offline seed was
 *     previously cached.
 *  3. Optional passive fallback to the in-app Cainiao MTOP broker ([CainiaoMtopBridge]) only
 *     when neither login-state H5 nor offline seed is available (and opportunistically caches
 *     the offline TOTP seed if Cainiao happens to reply).
 *
 * Raw cookies, tokens, phone numbers, and identity codes are never logged.
 */
object CainiaoOutbound {

    private const val TAG = "PickupStandalone"
    private const val API_MINI_APP_ID = "mtop.cainiao.nbpickup.identity.code.mini.app"
    private const val API_H5_ID_FALLBACK = "mtop.cainiao.nbpickup.identitycode.get"
    const val CONFIG_TOTP_SEED = "cainiao_totp_seed"

    data class Result(
        val ok: Boolean,
        val code: String = "",
        val expireAtMs: Long = 0L,
        val source: String = "",
        val error: String = "",
    )

    fun fetchIdentityCode(
        ctx: Context,
        preferredUid: String? = null,
        allowBrokerFallback: Boolean = true,
        brokerTimeoutMs: Long = 3_500L,
    ): Result {
        val db = PickupDb.get(ctx)
        val creds = db.credentials("cainiao")
            .sortedWith(
                compareByDescending<com.crola.pickup.store.CredentialRow> {
                    !preferredUid.isNullOrEmpty() && it.uid == preferredUid
                }.thenByDescending { it.updatedAt }
            )

        var lastError = ""
        var triedAnyLogin = false

        // ── Tier 1: Built-in H5 login-state direct fetch (no Cainiao App needed) ──
        for (row in creds) {
            val cookies = CainiaoCredential.parse(row.token)
            if (cookies.isEmpty()) continue
            val auth = TaobaoAuth.from(cookies)
            if (!auth.hasLogin) continue
            triedAnyLogin = true

            val h5 = fetchViaH5(auth)
            if (h5.ok && h5.code.isNotEmpty()) {
                saveIdentityCode(ctx, db, h5.code, h5.expireAtMs, source = h5.source)
                return h5
            }
            if (h5.error.isNotEmpty()) lastError = h5.error
        }

        // ── Tier 2: Local offline TOTP engine (100% offline, no Cainiao App needed) ──
        val offline = generateFromCachedSeed(ctx, db)
        if (offline != null) {
            return offline
        }

        // ── Tier 3: Optional in-app broker fallback (for Hook-only users without H5 login) ──
        if (allowBrokerFallback) {
            val broker = CainiaoMtopBridge.fetchIdentityCodeViaBroker(ctx, timeoutMs = brokerTimeoutMs)
            if (broker != null && broker.ok) {
                val code = db.getConfig("cainiao_identity_code").trim()
                val expireAt = db.getConfig("cainiao_identity_expire_at").toLongOrNull() ?: 0L
                if (code.isNotEmpty()) {
                    // Best-effort cache of the offline TOTP seed while Cainiao is awake.
                    runCatching { CainiaoMtopBridge.tryCacheOfflineSeedViaBroker(ctx, timeoutMs = 2_500L) }
                    IngestHandler.notifyDataChanged(ctx)
                    return Result(ok = true, code = code, expireAtMs = expireAt, source = "broker")
                }
            }
        }

        val friendlyErr = when {
            !triedAnyLogin -> "请先在「我的 → 菜鸟登录」完成登录"
            lastError.isNotEmpty() -> lastError
            else -> "未能获取菜鸟出库码，请重试或重新登录菜鸟/淘宝"
        }
        return Result(ok = false, error = friendlyErr)
    }

    /** Generates a fresh code locally if an unexpired offline TOTP seed is saved. */
    fun generateFromCachedSeed(ctx: Context, db: PickupDb = PickupDb.get(ctx)): Result? {
        val rawSeed = db.getConfig(CONFIG_TOTP_SEED)
        if (rawSeed.isBlank()) return null
        val seed = CainiaoTotpGenerator.OfflineSeed.fromJson(rawSeed) ?: return null
        val gen = CainiaoTotpGenerator.generate(seed) ?: return null
        saveIdentityCode(ctx, db, gen.code, gen.windowExpireAtMs, source = "offline_totp")
        Log.d(TAG, "cainiao outbound generated locally via offline TOTP len=${gen.code.length}")
        return Result(
            ok = true,
            code = gen.code,
            expireAtMs = gen.windowExpireAtMs,
            source = "offline_totp",
        )
    }

    /** Calls Taobao/Cainiao H5 MTOP endpoints directly using the saved Taobao cookie snapshot. */
    fun fetchViaH5(auth: TaobaoAuth): Result {
        val client = MtopClient(auth.cookieHeader)
        val attempts = listOf(
            Triple(
                API_MINI_APP_ID,
                "1.0",
                JSONObject().put("appName", "TAOBAO").put("positionName", "TAOBAO_GUOGUO"),
            ),
            Triple(
                API_MINI_APP_ID,
                "1.0",
                JSONObject().put("appName", "TAOBAO").put("positionName", "GUOGUO"),
            ),
            Triple(
                API_H5_ID_FALLBACK,
                "1.0",
                JSONObject().put("appName", "GUOGUO").put("verifyVersion", "V2"),
            ),
        )
        var lastError = ""
        for ((api, version, body) in attempts) {
            val res = try {
                client.call(api, version, body)
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                continue
            }
            Log.d(TAG, "cainiao outbound h5 api=$api ret=${res.retCode} http=${res.httpCode}")
            if (!res.ok) {
                if (res.retCode.contains("SESSION") || res.retCode.contains("LOGIN")) {
                    return Result(ok = false, error = "菜鸟/淘宝登录态已过期，请前往「我的 → 菜鸟登录」重新登录")
                }
                lastError = res.retText().take(60)
                continue
            }
            val model = res.json?.optJSONObject("data")?.optJSONObject("model") ?: continue
            val code = model.optString("identityCode", "").trim()
            if (code.isNotEmpty()) {
                val expireAtMs = parseExpireAtMs(model.opt("expireTime"))
                return Result(
                    ok = true,
                    code = code,
                    expireAtMs = expireAtMs,
                    source = "h5_mini_app",
                )
            }
            if (model.has("mobileExists") && !model.optBoolean("mobileExists", true)) {
                lastError = "当前淘宝/菜鸟账号未绑定手机号，请先绑定手机号"
            }
        }
        return Result(ok = false, error = lastError.ifEmpty { "菜鸟暂未返回出库码，请确认账号已绑定取件手机号" })
    }

    fun parseExpireAtMs(raw: Any?, nowMs: Long = System.currentTimeMillis()): Long {
        val sec = when (raw) {
            is Number -> raw.toLong()
            is String -> raw.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
        return when {
            sec > 1_000_000_000_000L -> sec
            sec > 1_000_000_000L -> sec * 1000L
            sec > 0L -> nowMs + sec.coerceAtLeast(60L) * 1000L
            else -> nowMs + 25L * 60L * 1000L
        }
    }

    fun saveIdentityCode(
        ctx: Context,
        db: PickupDb,
        code: String,
        expireAtMs: Long,
        expireRaw: String = "",
        source: String = "h5_mini_app",
    ) {
        if (code.isBlank()) return
        db.setConfig("cainiao_identity_code", code.trim())
        if (expireRaw.isNotEmpty()) {
            db.setConfig("cainiao_identity_expire", expireRaw)
        } else if (expireAtMs > 0L) {
            db.setConfig("cainiao_identity_expire", expireAtMs.toString())
        }
        if (expireAtMs > 0L) {
            db.setConfig("cainiao_identity_expire_at", expireAtMs.toString())
        }
        db.setConfig("cainiao_identity_source", source)
        IngestHandler.notifyDataChanged(ctx)
    }

    fun saveOfflineSeed(db: PickupDb, seed: CainiaoTotpGenerator.OfflineSeed) {
        if (!seed.isValid()) return
        db.setConfig(CONFIG_TOTP_SEED, seed.toJson())
    }
}
