package com.crola.pickup.model

import org.json.JSONArray
import org.json.JSONObject

/**
 * Shared data shapes between the module UI (this app) and the hooked target apps
 * (拼多多 / 菜鸟). Everything crossing the process boundary is plain JSON strings so
 * the two sides never need to share class instances through the ContentProvider.
 */
data class Parcel(
    val key: String,
    val app: String,
    val accountUid: String,
    val accountLabel: String,
    val pickupCode: String,
    val barcode: String = "",
    val codeType: String = "",
    val stationName: String = "",
    val stationAddress: String = "",
    val carrier: String = "",
    val trackingNo: String = "",
    val phoneTail: String = "",
    val shelf: String = "",
    val status: String = "",
    val updatedAt: Long = 0L,
    val raw: String = "",
    val purchase: Purchase = Purchase(),
    // Local only. These fields are never accepted over IPC.
    val note: String = "",
    val coverId: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("key", key)
        put("app", app)
        put("accountUid", accountUid)
        put("accountLabel", accountLabel)
        put("pickupCode", pickupCode)
        put("barcode", barcode)
        put("codeType", codeType)
        put("stationName", stationName)
        put("stationAddress", stationAddress)
        put("carrier", carrier)
        put("trackingNo", trackingNo)
        put("phoneTail", phoneTail)
        put("shelf", shelf)
        put("status", status)
        put("updatedAt", updatedAt)
        put("raw", raw)
        if (!purchase.isEmpty) put("purchase", purchase.encode())
    }

    companion object {
        fun fromJson(o: JSONObject): Parcel = Parcel(
            key = o.optString("key"),
            app = o.optString("app"),
            accountUid = o.optString("accountUid"),
            accountLabel = o.optString("accountLabel"),
            pickupCode = o.optString("pickupCode"),
            barcode = o.optString("barcode"),
            codeType = o.optString("codeType"),
            stationName = o.optString("stationName"),
            stationAddress = o.optString("stationAddress"),
            carrier = o.optString("carrier"),
            trackingNo = o.optString("trackingNo"),
            phoneTail = o.optString("phoneTail"),
            shelf = o.optString("shelf"),
            status = o.optString("status"),
            updatedAt = o.optLong("updatedAt"),
            raw = o.optString("raw"),
            purchase = Purchase.decode(o.optString("purchase")),
        )
    }
}

data class AccountInfo(
    val app: String,
    val uid: String,
    val label: String = "",
    val phone: String = "",
)

/** Payload pushed from a hooked app into the module store. */
data class IngestPayload(
    val app: String,
    val uid: String,
    val label: String = "",
    val phone: String = "",
    val parcels: List<Parcel> = emptyList(),
    /** Login credential for this account (e.g. PDD access_token / Taobao cookie bundle). */
    val token: String = "",
    val tokenKind: String = "",
    /** PDD device identifiers captured from the real app's request headers. */
    val etag: String = "",
    val lat: String = "",
    /** PDD's real Cookie header (api_uid/acid/JSESSIONID...) captured from the cookie store. */
    val cookie: String = "",
    /** MD5(gc2.c.D(ctx, "com.xunmeng.pinduoduo.login.mvp.LoginPresenter")) captured in PDD. */
    val deviceId: String = "",
    /** Real header values captured from PDD's own requests (UA / x-pdd-info / x-app-ui). */
    val ua: String = "",
    val xPddInfo: String = "",
    val xAppUi: String = "",
    /** JSON object of static real request headers captured from PDD (x-pdd-queries etc.). */
    val headersJson: String = "",
    /** PDD AccessToken header captured from the logged-in app (optional for code request). */
    val accessToken: String = "",
    /** App-process session cookie header captured from MTOP requests (Cainiao). */
    val appCookie: String = "",
    /** JSON metadata for appCookie: {api, url, host, cookieNames}. */
    val appMeta: String = "",
    /** JSON object of app MTOP request headers captured from the app process (x-sid/x-uid/...). */
    val appHeaders: String = "",
    /** Cainiao display code and expiry only. */
    val cainiaoIdentityJson: String = "",
    /**
     * Cainiao offline TOTP seed JSON: `{"uid":"<taobao uid>","seed":{...}}`, captured from
     * `mtop.cainiao.nbpickup.native.identitycode.get[.cn]`. It never leaves the device: the
     * module process stores it in its own DB and mints the outbound code locally.
     */
    val cainiaoTotpSeedJson: String = "",
    /** Passive PDD outbound identity barcode metadata captured from trackbox responses. */
    val pddIdentityJson: String = "",
) {
    fun toJson(): String {
        val root = JSONObject()
        root.put("app", app)
        root.put("uid", uid)
        root.put("label", label)
        root.put("phone", phone)
        if (token.isNotEmpty()) {
            root.put("token", token)
            root.put("tokenKind", tokenKind)
        }
        if (etag.isNotEmpty()) root.put("etag", etag)
        if (lat.isNotEmpty()) root.put("lat", lat)
        if (cookie.isNotEmpty()) root.put("cookie", cookie)
        if (deviceId.isNotEmpty()) root.put("deviceId", deviceId)
        if (ua.isNotEmpty()) root.put("ua", ua)
        if (xPddInfo.isNotEmpty()) root.put("xPddInfo", xPddInfo)
        if (xAppUi.isNotEmpty()) root.put("xAppUi", xAppUi)
        if (headersJson.isNotEmpty()) root.put("headersJson", headersJson)
        if (accessToken.isNotEmpty()) root.put("accessToken", accessToken)
        if (appCookie.isNotEmpty()) root.put("appCookie", appCookie)
        if (appMeta.isNotEmpty()) root.put("appMeta", appMeta)
        if (appHeaders.isNotEmpty()) root.put("appHeaders", appHeaders)
        if (cainiaoIdentityJson.isNotEmpty()) root.put("cainiaoIdentityJson", cainiaoIdentityJson)
        if (cainiaoTotpSeedJson.isNotEmpty()) root.put("cainiaoTotpSeedJson", cainiaoTotpSeedJson)
        if (pddIdentityJson.isNotEmpty()) root.put("pddIdentityJson", pddIdentityJson)
        val arr = JSONArray()
        parcels.forEach { arr.put(it.toJson()) }
        root.put("parcels", arr)
        return root.toString()
    }
}

/** Module-side configuration read by hooked apps (via provider "config" call). */
data class ModuleConfig(
    val guardPhone: String = "",
    val autoFetch: Boolean = true,
    /** Captured from PDD's own tv1.d.e(true): ETag + lat headers (required by login risk control). */
    val pddEtag: String = "",
    val pddLat: String = "",
    /** Global Cainiao station identity / outbound barcode (mtop.cainiao.nbpickup.identitycode.get.cn). */
    val cainiaoIdentityCode: String = "",
    val cainiaoIdentityExpire: String = "",
    val cainiaoIdentityExpireAt: Long = 0L,
    val cainiaoIdentitySource: String = "",
    val cainiaoIdentityUid: String = "",
    /** Optional manual/screen-captured override for Cainiao outbound barcode. */
    val cainiaoCustomOutbound: String = "",
    val cainiaoCustomExpireAt: Long = 0L,
    val cainiaoCustomUid: String = "",
    val cainiaoScreenCode: String = "",
    val cainiaoScreenExpireAt: Long = 0L,
    /** Offline TOTP seed (`OfflineSeed.toJson()`) and the account it was captured for. */
    val cainiaoTotpSeed: String = "",
    val cainiaoTotpSeedUid: String = "",
    /** Auto-fetched PDD global station identity barcode (/api/express_trackbox/generate_identification_code). */
    val pddIdentityCode: String = "",
    val pddIdentityExpireAt: Long = 0L,
    /** Optional manual/screen-captured override for PDD outbound barcode (kept separate from Cainiao). */
    val pddOutboundCode: String = "",
)

object Apps {
    const val PDD = "pdd"
    const val CAINIAO = "cainiao"
    const val JD = "jd"
    const val DOUYIN = "douyin"
    const val SCREEN = "screen"

    const val PKG_PDD = "com.xunmeng.pinduoduo"
    const val PKG_CAINIAO = "com.cainiao.wireless"
    const val PKG_TAOBAO = "com.taobao.taobao"
    const val PKG_JD = "com.jd.jdlogistic"
    const val PKG_DOUYIN = "com.ss.android.ugc.livelite"

    fun label(app: String): String = when (app) {
        PDD -> "拼多多"
        CAINIAO -> "菜鸟"
        JD -> "京东快递"
        DOUYIN -> "抖音商城"
        SCREEN -> "截屏识码"
        else -> app
    }

    fun ofPackage(pkg: String): String? = when (pkg) {
        PKG_PDD -> PDD
        PKG_CAINIAO -> CAINIAO
        else -> null
    }
}
