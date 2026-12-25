package com.crola.pickup.store

import android.content.Context
import android.os.Bundle
import com.crola.pickup.model.Apps
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.cainiao.CainiaoOutbound
import com.crola.pickup.standalone.cainiao.CainiaoTotpGenerator
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Shared ingest implementation used by both [StoreProvider] (when package visibility
 * allows a direct ContentResolver call) and [IngestReceiver] (explicit broadcast, the
 * reliable path from an arbitrary hooked process on Android 11+).
 */
object IngestHandler {

    /**
     * Optional hook set by the module app's UI/service layer so new parcels arriving via
     * ContentProvider or broadcast immediately refresh the Live Activity without adding any
     * UI/live dependency to the store package.
     */
    @Volatile
    var onParcelsChanged: ((Context) -> Unit)? = null

    /**
     * Optional hook invoked when a new or updated login credential arrives from Hook ingest,
     * allowing the module app to trigger an automatic full API sync right away.
     */
    @Volatile
    var onCredentialCaptured: ((Context, String) -> Unit)? = null

    /**
     * Optional hook invoked when active order-list rows arrive without full pickup details,
     * allowing the module app to immediately fetch full logistics/cabinet pickup codes.
     */
    @Volatile
    var onSyncRequested: ((Context, String) -> Unit)? = null

    /** UI / service observers notified whenever local parcel or outbound-code state changes. */
    private val dataListeners = CopyOnWriteArraySet<() -> Unit>()

    fun addDataListener(listener: () -> Unit) {
        dataListeners.add(listener)
    }

    fun removeDataListener(listener: () -> Unit) {
        dataListeners.remove(listener)
    }

    fun notifyDataChanged(ctx: Context) {
        val appCtx = ctx.applicationContext
        runCatching { onParcelsChanged?.invoke(appCtx) }
        for (l in dataListeners) {
            runCatching { l() }
        }
    }

    fun allowedUid(uid: Int, ctx: Context): Boolean {
        if (uid <= 0) return true // unknown sender (pre-34 broadcast / framework)
        if (uid == android.os.Process.myUid()) return true
        if (uid == 1000) return true // system context fallback (isolated helper process)
        val pkgs = try {
            ctx.packageManager.getPackagesForUid(uid) ?: emptyArray()
        } catch (_: Throwable) {
            emptyArray()
        }
        return pkgs.any { it == Apps.PKG_PDD || it == Apps.PKG_CAINIAO || it == ctx.packageName }
    }

    /** Thin adapter: lets the receiver call through [StoreProvider] without duplicating db logic. */
    fun dispatch(ctx: Context, payload: String?) {
        val db = PickupDb.get(ctx)
        val res = ingest(db, payload)
        if (res.getInt("parcels", 0) > 0 || res.getBoolean("identityUpdated", false) || res.getBoolean("credUpdated", false)) {
            notifyDataChanged(ctx)
        }
        val credApp = res.getString("credApp").orEmpty()
        if (res.getBoolean("credUpdated", false) && credApp.isNotEmpty()) {
            runCatching { onCredentialCaptured?.invoke(ctx.applicationContext, credApp) }
        }
        val syncApp = res.getString("syncApp").orEmpty()
        if (res.getBoolean("syncRequested", false) && syncApp.isNotEmpty()) {
            runCatching { onSyncRequested?.invoke(ctx.applicationContext, syncApp) }
        }
    }

    fun handle(ctx: Context, payload: String?): Bundle {
        val db = PickupDb.get(ctx)
        val res = ingest(db, payload)
        if (res.getInt("parcels", 0) > 0 || res.getBoolean("identityUpdated", false) || res.getBoolean("credUpdated", false)) {
            notifyDataChanged(ctx)
        }
        val credApp = res.getString("credApp").orEmpty()
        if (res.getBoolean("credUpdated", false) && credApp.isNotEmpty()) {
            runCatching { onCredentialCaptured?.invoke(ctx.applicationContext, credApp) }
        }
        val syncApp = res.getString("syncApp").orEmpty()
        if (res.getBoolean("syncRequested", false) && syncApp.isNotEmpty()) {
            runCatching { onSyncRequested?.invoke(ctx.applicationContext, syncApp) }
        }
        return res
    }

    private fun ingest(db: PickupDb, payload: String?): Bundle {
        if (payload == null) return Bundle().apply { putBoolean("ok", false) }
        return try {
            val root = JSONObject(payload)
            val app = root.optString("app")
            if (app != Apps.PDD && app != Apps.CAINIAO) {
                return Bundle().apply { putBoolean("ok", false); putString("error", "bad app") }
            }
            // PDD device headers (ETag + lat), cookie header and device_id captured from the
            // real app; stored as config for the standalone signer / SMS login.
            val etag = root.optString("etag")
            val lat = root.optString("lat")
            val cookie = root.optString("cookie")
            val deviceId = root.optString("deviceId")
            val ua = root.optString("ua")
            val xPddInfo = root.optString("xPddInfo")
            val xAppUi = root.optString("xAppUi")
            val headersJson = root.optString("headersJson")
            val accessToken = root.optString("accessToken")
            val appCookie = root.optString("appCookie")
            val appMeta = root.optString("appMeta")
            val appHeaders = root.optString("appHeaders")
            val cainiaoIdentityJson = root.optString("cainiaoIdentityJson")
            val cainiaoTotpSeedJson = root.optString("cainiaoTotpSeedJson")
            val pddIdentityJson = root.optString("pddIdentityJson")
            val hasDeviceEnv = etag.isNotEmpty() || lat.isNotEmpty() || cookie.isNotEmpty() ||
                deviceId.isNotEmpty() || ua.isNotEmpty() || xPddInfo.isNotEmpty() || xAppUi.isNotEmpty() ||
                headersJson.isNotEmpty() || accessToken.isNotEmpty() ||
                appCookie.isNotEmpty() || appMeta.isNotEmpty() || appHeaders.isNotEmpty() ||
                cainiaoIdentityJson.isNotEmpty() || cainiaoTotpSeedJson.isNotEmpty() ||
                pddIdentityJson.isNotEmpty()
            var identityUpdated = false
            var credUpdated = false
            if (app == Apps.PDD && hasDeviceEnv) {
                if (etag.isNotEmpty()) db.setConfig("pdd_etag", etag)
                if (lat.isNotEmpty()) db.setConfig("pdd_lat", lat)
                if (cookie.isNotEmpty()) db.setConfig("pdd_cookie", cookie)
                if (deviceId.isNotEmpty()) db.setConfig("pdd_device_id", deviceId)
                if (ua.isNotEmpty() && !ua.equals("android/okhttp", ignoreCase = true)) {
                    db.setConfig("pdd_ua", ua)
                }
                if (xPddInfo.isNotEmpty()) db.setConfig("pdd_x_pdd_info", xPddInfo)
                if (xAppUi.isNotEmpty()) db.setConfig("pdd_x_app_ui", xAppUi)
                if (headersJson.isNotEmpty() && !headersJson.contains("\"p-proc\":\"titan\"", ignoreCase = true)) {
                    db.setConfig("pdd_headers", headersJson)
                }
                if (accessToken.isNotEmpty()) {
                    val prevTok = db.getConfig("pdd_access_token")
                    db.setConfig("pdd_access_token", accessToken)
                    // Hook-first: whenever the real PDD App supplies a live AccessToken, ALWAYS
                    // keep the account credential upgraded to kind="pdd_access_token" (replacing
                    // stale/kicked H5 tokens even if config previously saw the same App token).
                    val existingPdd = db.accounts().firstOrNull {
                        it.app == Apps.PDD && !it.uid.startsWith("phone:") && it.uid != "unknown"
                    }
                    if (existingPdd != null) {
                        val prevCred = db.credentials(Apps.PDD).firstOrNull { it.uid == existingPdd.uid }
                        val needsUpgrade = prevCred == null ||
                            prevCred.token != accessToken ||
                            prevCred.kind != "pdd_access_token"
                        if (needsUpgrade) {
                            db.upsertCredential(Apps.PDD, existingPdd.uid, accessToken, "pdd_access_token", System.currentTimeMillis())
                            credUpdated = true
                        }
                    } else if (prevTok != accessToken || db.credentials(Apps.PDD).isEmpty()) {
                        credUpdated = true
                    }
                }
                if (pddIdentityJson.isNotEmpty()) {
                    identityUpdated = savePassivePddIdentity(db, pddIdentityJson) || identityUpdated
                }
            }
            if (app == Apps.CAINIAO && hasDeviceEnv) {
                if (appCookie.isNotEmpty()) db.setConfig("cainiao_app_cookie", appCookie)
                if (appMeta.isNotEmpty()) db.setConfig("cainiao_app_meta", appMeta)
                if (appHeaders.isNotEmpty()) db.setConfig("cainiao_app_headers", appHeaders)
                if (cainiaoIdentityJson.isNotEmpty()) {
                    identityUpdated = savePassiveCainiaoIdentity(db, cainiaoIdentityJson)
                }
                if (cainiaoTotpSeedJson.isNotEmpty()) {
                    identityUpdated = savePassiveCainiaoTotpSeed(db, cainiaoTotpSeedJson) || identityUpdated
                }
            }
            var uid = root.optString("uid")
            // Normalize the standalone-login prefix so hook captures and standalone
            // captures attribute to the same account row.
            if (app == Apps.CAINIAO && uid.startsWith("cn:")) uid = uid.removePrefix("cn:")
            val arr = root.optJSONArray("parcels")
            val hasIncomingParcels = arr != null && arr.length() > 0
            // Guard against older hook builds or pre-login captures: never allow synthetic
            // "phone:*" accounts, and collapse "unknown" into an existing real account when one
            // exists. If no real account exists yet but real Hook parcels arrived, store them under
            // a temporary "hook_default" bucket that auto-merges once the real UID is seen.
            if (uid.startsWith("phone:") || uid == "unknown") {
                val existingReal = db.accounts().singleOrNull {
                    it.app == app && !it.uid.startsWith("phone:") && it.uid != "unknown" && it.uid != HOOK_FALLBACK_UID
                }
                if (existingReal != null) {
                    uid = existingReal.uid
                } else if (hasIncomingParcels) {
                    uid = HOOK_FALLBACK_UID
                } else {
                    return Bundle().apply {
                        putBoolean("ok", true)
                        putInt("parcels", 0)
                        putBoolean("identityUpdated", identityUpdated)
                        putBoolean("credUpdated", credUpdated)
                        if (credUpdated) putString("credApp", app)
                    }
                }
            }
            if (uid.isEmpty()) {
                if ((app == Apps.PDD || app == Apps.CAINIAO) && hasDeviceEnv) {
                    return Bundle().apply {
                        putBoolean("ok", true)
                        putBoolean("identityUpdated", identityUpdated)
                        putBoolean("credUpdated", credUpdated)
                        if (credUpdated) putString("credApp", app)
                    }
                }
                return Bundle().apply { putBoolean("ok", false); putString("error", "no uid") }
            }
            val now = System.currentTimeMillis()
            if (app == Apps.CAINIAO) {
                // Merge the legacy "cn:<uid>" row written by early standalone builds.
                db.mergeAccount(app, "cn:$uid", uid)
            }
            if (uid != HOOK_FALLBACK_UID && db.accounts().none { it.app == app && it.uid != uid && it.uid != HOOK_FALLBACK_UID }) {
                // Merge any early Hook parcels captured before the real UID was observed.
                db.mergeAccount(app, HOOK_FALLBACK_UID, uid)
            }
            val incomingLabel = root.optString("label").let {
                when {
                    it.startsWith("尾号") -> ""
                    it.isEmpty() && uid == HOOK_FALLBACK_UID -> "${Apps.label(app)} Hook"
                    else -> it
                }
            }
            // Never let a parcel's station contactPhone overwrite the PDD account phone.
            val incomingPhone = if (app == Apps.PDD) "" else root.optString("phone")
            db.upsertAccount(app, uid, incomingLabel, incomingPhone, now)
            val token = root.optString("token")
            if (token.isNotEmpty()) {
                val prevCred = db.credentials(app).firstOrNull { it.uid == uid }
                if (prevCred == null || prevCred.token != token) {
                    credUpdated = true
                }
                db.upsertCredential(app, uid, token, root.optString("tokenKind"), now)
            }
            val hasSavedCred = db.credentials(app).any { it.uid == uid && it.token.isNotEmpty() }
            val parcels = ArrayList<Parcel>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val rawP = Parcel.fromJson(o)
                    if (rawP.key.isEmpty() || rawP.app != app) continue
                    val cleanP = sanitizeIncomingHookParcel(rawP, uid, incomingLabel, hasSavedCred, now) ?: continue
                    parcels.add(cleanP)
                }
            }
            val n = db.upsertParcels(ParcelFields.combine(parcels))
            val needsEnrich = app == Apps.PDD && parcels.any {
                it.pickupCode.isEmpty() && !ParcelFields.collected(it.status) &&
                    (it.raw.contains("\"express_hint\"") || it.raw.contains("\"ertracking_number\""))
            }
            Bundle().apply {
                putBoolean("ok", true)
                putInt("parcels", n)
                putBoolean("identityUpdated", identityUpdated)
                putBoolean("credUpdated", credUpdated)
                if (credUpdated) putString("credApp", app)
                if (needsEnrich) {
                    putBoolean("syncRequested", true)
                    putString("syncApp", app)
                }
            }
        } catch (t: Throwable) {
            Bundle().apply { putBoolean("ok", false); putString("error", t.toString()) }
        }
    }

    /** Accept the displayed station code only. No locally generated fallback. */
    private fun savePassiveCainiaoIdentity(db: PickupDb, raw: String): Boolean = runCatching {
        val data = JSONObject(raw)
        val code = data.optString("identityCode", "").trim()
        // Account the Cainiao app was logged into when the code was shown (Login.getUserId):
        // the same bare Taobao uid the built-in login stores from the `unb` cookie. An empty
        // uid means the capture could not be attributed; it stays unbound and is never served
        // for a selected account.
        val uid = data.optString("uid", "").trim().removePrefix("cn:")
        val until = CainiaoStationCode.expiration(data.opt("expireTime"), System.currentTimeMillis())
        db.saveCainiaoCode(code, until, CainiaoStationCode.SOURCE_APP, uid)
    }.getOrDefault(false)

    /**
     * Stores the offline TOTP seed the Cainiao App used to mint its own identity code, bound to
     * the account it was captured for. The seed never leaves the device: it is only read back by
     * [CainiaoOutbound] to generate the code locally, with no Cainiao App process and no network.
     * An unbound seed is dropped — a code minted from another account's seed is worthless at the
     * station and would mix accounts inside ParcelDock.
     */
    private fun savePassiveCainiaoTotpSeed(db: PickupDb, raw: String): Boolean = runCatching {
        val data = JSONObject(raw)
        val uid = data.optString("uid", "").trim().removePrefix("cn:")
        if (uid.isEmpty()) return false
        val seed = CainiaoTotpGenerator.OfflineSeed.fromJson(data.optString("seed", "")) ?: return false
        if (!seed.isStationUsable()) return false
        db.setConfig(CainiaoOutbound.CONFIG_TOTP_SEED, seed.toJson())
        db.setConfig(CainiaoOutbound.CONFIG_TOTP_SEED_UID, uid)
        true
    }.getOrDefault(false)

    /** Persists passively captured PDD outbound identity barcode from Hook traffic. */
    private fun savePassivePddIdentity(db: PickupDb, raw: String): Boolean {
        return try {
            val o = JSONObject(raw)
            val code = o.optString("identificationCode", "").trim()
            if (code.length !in 10..64) return false
            val now = System.currentTimeMillis()
            val expireMills = o.optLong("expireMills", 600_000L).coerceIn(60_000L, 3_600_000L)
            db.setConfig("pdd_identity_code", code)
            db.setConfig("pdd_identity_expire_at", (now + expireMills).toString())
            true
        } catch (_: Throwable) {
            false
        }
    }

    private const val HOOK_FALLBACK_UID = "hook_default"

    /**
     * Gatekeeper inside the module process so even a not-yet-restarted hooked target app
     * cannot pollute the DB with historical e-commerce order rows, search echoes, numeric
     * status codes ("4"/"20"), or buyer home addresses masquerading as pickup stations.
     */
    internal fun sanitizeIncomingHookParcel(
        p: Parcel,
        canonicalUid: String,
        canonicalLabel: String,
        hasSavedCred: Boolean,
        now: Long,
    ): Parcel? {
        val tracking = ParcelFields.tracking(p.trackingNo)
        val pickup = ParcelFields.pickup(p.pickupCode).takeUnless { it.equals(tracking, true) }.orEmpty()
        if (tracking.isEmpty() && pickup.isEmpty()) return null
        val raw = p.raw
        if (raw.contains("\"smsCode\"", true) || raw.contains("\"loginCode\"", true) ||
            raw.contains("\"captcha\"", true)) return null
        // 1. Drop Cainiao search-input echo objects.
        if (raw.contains("\"inputText\"") && p.pickupCode.isEmpty() && p.stationName.isEmpty()) {
            return null
        }
        // 2. Drop bare historical PDD e-commerce order-list rows that carry no pickup/station/trace/active-hint data.
        val isOrderRow = raw.contains("\"order_goods\"") || raw.contains("\"order_amount\"") ||
            raw.contains("\"combined_order_status\"") || raw.contains("\"pay_status\"")
        val hintStatusActive = ParcelFields.awaitingPickup(p.status) ||
            p.status in setOf("待取件", "派送中", "运输中", "已发货")
        val completedOrderFlag = !hintStatusActive && (
            Regex("\"combined_order_status\"\\s*:\\s*4(?:\\D|$)").containsMatchIn(raw) ||
                Regex("\"status\"\\s*:\\s*4(?:\\D|$)").containsMatchIn(raw) ||
                Regex("\"shipping_status\"\\s*:\\s*2(?:\\D|$)").containsMatchIn(raw)
            )
        val hasActiveOrderHint = !completedOrderFlag &&
            (raw.contains("\"express_hint\"") || raw.contains("\"ertracking_number\""))
        if (isOrderRow && p.pickupCode.isEmpty() && p.stationName.isEmpty() &&
            !raw.contains("\"traces\"") && !hasActiveOrderHint
        ) {
            return null
        }
        // 3. Normalize numeric status codes.
        val rawSt = p.status.trim()
        val cleanStatus = when {
            rawSt.isEmpty() -> ""
            rawSt.all { it.isDigit() } -> {
                val completedOrder = isOrderRow && !raw.contains("\"traces\"") &&
                    (rawSt == "4" || Regex("\"combined_order_status\"\\s*:\\s*4(?:\\D|$)").containsMatchIn(raw) ||
                        Regex("\"shipping_status\"\\s*:\\s*2(?:\\D|$)").containsMatchIn(raw))
                if (completedOrder) "已签收" else ""
            }
            else -> rawSt
        }
        val pickedLike = ParcelFields.collected(cleanStatus) || cleanStatus.isBlank() && (
            raw.contains("\"statusTag\":\"已取件\"") || raw.contains("\"statusTag\":\"已签收\"") ||
                raw.contains("\"logisticStatus\":\"SIGN\"", true))
        // PDD CabinetInfo.Result status=3 means picked-up at station.
        val pddCabinetPicked = p.app == Apps.PDD && raw.contains("\"pickupCodeTip\"") &&
            Regex("\"status\"\\s*:\\s*3(?:\\D|$)").containsMatchIn(raw)
        val effectivePicked = pickedLike || pddCabinetPicked

        // 4. Smart Hook filter: allow genuine PDD Hook parcels (unpicked pickup codes even without
        //    trackingNo, plus real logistics/transit/station rows carrying trackingNo) so Hook-only
        //    users get complete parcel imports even before/without manual login. Only exclude noisy
        //    tracking-less picked-up echoes (which duplicate already-picked rows).
        if (p.app == Apps.PDD) {
            val hasLogisticsSignal = raw.contains("\"traces\"") ||
                p.stationName.isNotEmpty() ||
                p.carrier.isNotEmpty() ||
                cleanStatus.isNotEmpty()
            if (effectivePicked && tracking.isEmpty()) return null
            if (pickup.isEmpty() && (tracking.isEmpty() || !hasLogisticsSignal)) return null
        } else if (p.app == Apps.CAINIAO) {
            // A saved login does not imply that the last sync included every waybill.
            if (effectivePicked && tracking.isEmpty()) return null
            if (pickup.isEmpty() && p.stationName.isBlank() && p.carrier.isBlank() && cleanStatus.isBlank()) return null
            if (hasSavedCred && pickup.isEmpty() && p.stationName.isBlank() &&
                p.carrier.isBlank() && cleanStatus.contains("搜索")) return null
        }

        // 5. Retention gate: exclude picked > 3 days and non-ready > 30 days.
        val realTs = ParcelTime.eventTimeMs(raw, p.key, fallbackTs = p.updatedAt)
        val isReady = !effectivePicked && pickup.isNotEmpty()
        if (effectivePicked && ParcelTime.isOlderThan(realTs, ParcelTime.PICKED_RETENTION_MS, now)) return null
        if (!isReady && ParcelTime.isOlderThan(realTs, ParcelTime.MAX_AGE_MS, now)) return null

        // 6. Strip buyer home delivery addresses captured without a real pickup station,
        //    and relocate station names misclassified into `carrier` (e.g. CabinetInfo.companyName).
        val stationLikeCarrier = looksLikeStationName(p.carrier)
        val cleanStation = p.stationName.ifEmpty { if (stationLikeCarrier) p.carrier else "" }
        val cleanCarrier = if (stationLikeCarrier) "" else p.carrier
        val cleanAddr = if (cleanStation.isEmpty() && looksLikeHomeAddress(p.stationAddress)) "" else p.stationAddress
        val cleanLabel = when {
            p.accountLabel.isNotEmpty() && !p.accountLabel.startsWith("尾号") -> p.accountLabel
            else -> canonicalLabel
        }
        return p.copy(
            accountUid = canonicalUid,
            trackingNo = tracking,
            pickupCode = pickup,
            accountLabel = cleanLabel,
            stationName = cleanStation,
            carrier = cleanCarrier,
            status = if (pddCabinetPicked && cleanStatus.isEmpty()) "已取件" else cleanStatus,
            stationAddress = cleanAddr,
            updatedAt = if (realTs > 0L) realTs else p.updatedAt,
        )
    }

    private fun looksLikeStationName(name: String): Boolean {
        val t = name.trim()
        if (t.isEmpty()) return false
        val hints = listOf("驿站", "快递柜", "丰巢", "多多", "兔喜", "妈妈驿站", "快递超市", "快递点", "自提", "代收", "收发室", "门卫")
        return hints.any { t.contains(it) }
    }

    private fun looksLikeHomeAddress(addr: String): Boolean {
        val t = addr.trim()
        if (t.isEmpty()) return false
        val stationHint = listOf("驿站", "快递柜", "丰巢", "菜鸟", "多多", "兔喜", "妈妈驿站", "自提", "代收", "快递超市", "快递点", "收发室", "门卫")
        if (stationHint.any { t.contains(it) }) return false
        return t.contains("省") && t.contains("市")
    }
}
