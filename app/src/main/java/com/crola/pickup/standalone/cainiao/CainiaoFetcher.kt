package com.crola.pickup.standalone.cainiao

import android.util.Log
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Parcel
import org.json.JSONObject

/**
 * End-to-end protocol step for the "built-in login" experiment:
 * cookie jar -> MTOP sign -> one list call (with a couple of data-shape fallbacks) -> [Parcel] list.
 *
 * API knowledge comes from the Cainiao 8.11.1207 smali recon:
 *  - mtop.cainiao.lpc.packageservice.querypackagedynlist.cn   (v1.0, pageSize/currentPage/appName...)
 *    The ".cn" route is only authorised for the Cainiao appKey. The H5 gateway accepts the
 *    suffix-less alias `...querypackagedynlist` with appKey 12574478 (verified: session-expired,
 *    i.e. the API exists and the sign passed) so that is what we call here.
 *  - mtop.cainiao.lpc.packageservice.user.package.count.query (v1.0) is used as a session probe.
 */
object CainiaoFetcher {

    private const val TAG = "PickupStandalone"

    const val API_LIST = "mtop.cainiao.lpc.packageservice.querypackagedynlist"
    const val API_LIST_VERSION = "1.0"
    const val API_SESSION = "mtop.cainiao.lpc.packageservice.user.package.count.query"
    /**
     * Real "my packages" list endpoint discovered in the app's H5 bundle
     * (pegasus page JS, `cnMtopRequest`). The app calls the `.cn` variant; the suffix-less
     * alias below is the one the Taobao H5 gateway authorises for a cookie2/web session
     * (verified: SUCCESS, data={currentPage,packages[],pageSize,totalPage}).
     */
    const val API_LIST_PDS = "mtop.cainiao.lpc.packageservice.queryPdsPackageDataList"
    const val API_MINIAPP_SEARCH = "mtop.cainiao.nbopen.miniapp.package.search"
    const val API_LOGISTICS_DETAIL = "mtop.cainiao.logisticsdetail.packages.pid.orderCode.mailNo.get"

    data class Outcome(
        val auth: TaobaoAuth,
        val api: String,
        val version: String,
        val ret: String,
        val ok: Boolean,
        val parcels: List<Parcel>,
        val error: String?,
        val probes: List<String>,
        val tokenIssued: Boolean,
        val sessionCount: Int = -1,
        val listCount: Int = -1,
        val loginRejected: Boolean = false,
    )

    private fun rejectsSession(code: String) = listOf("SESSION", "LOGIN", "ACCESS_DENIED", "USER_VALIDATE", "ILLEGAL_ACCESS")
        .any { code.contains(it, ignoreCase = true) }

    private fun listVariants(): List<JSONObject> = listOf(
        JSONObject()
            .put("appName", "cainiao")
            .put("currentPage", 1)
            .put("pageSize", 20)
            .put("needTemporality", false)
            .put("needDynInfo", "")
            .put("packageIdList", ""),
        JSONObject().put("currentPage", 1).put("pageSize", 20),
        JSONObject(),
    )

    private fun accountPage(page: Int): JSONObject {
        val info = JSONObject().put("needFindTemporality", true).put("needAppointment", true)
        return JSONObject().put("pageSize", 40).put("currentPage", page)
            .put("needTemporality", true).put("needDynInfo", info.toString().replace('"', '\''))
    }

    fun fetch(auth: TaobaoAuth): Outcome {
        val client = MtopClient(auth.cookieHeader)
        val probes = ArrayList<String>()
        var error: String? = null
        var tokenIssued = false
        var sessionCount = -1
        var denied = false

        // Probe: tells us whether the cookie2 session is accepted, and warms _m_h5_tk if the
        // gateway wants to hand one out.
        try {
            val session = client.call(API_SESSION, "1.0", JSONObject())
            tokenIssued = tokenIssued || session.tokenIssued
            probes.add("session=${session.retCode.ifEmpty { "?" }}")
            sessionCount = session.json?.optJSONObject("data")?.optInt("result", -1) ?: -1
            denied = rejectsSession(session.retCode)
        } catch (t: Throwable) {
            error = t.javaClass.simpleName
            Log.w(TAG, "session probe threw: $error")
        }

        if (denied) return Outcome(auth, API_SESSION, "1.0", "登录已失效", false, emptyList(),
            "请重新登录淘宝", probes, tokenIssued, sessionCount, loginRejected = true)

        val found = ArrayList<Parcel>()
        var chosen: MtopResult? = null
        var pdsRet: String? = null
        var pdsOk = false
        var listCount = -1

        // Primary path: the real list endpoint (returns data.packages[]).
        try {
            val r = client.call(API_LIST_PDS, API_LIST_VERSION, accountPage(1))
            tokenIssued = tokenIssued || r.tokenIssued
            pdsRet = r.retText()
            denied = rejectsSession(r.retCode)
            pdsOk = r.ok && r.json?.optJSONObject("data")?.optJSONArray("packages") != null
            probes.add("pds=${r.retCode.ifEmpty { "?" }}")
            if (pdsOk) {
                val data = r.json?.optJSONObject("data")
                val totalPage = data?.optInt("totalPage", 1) ?: 1
                val firstPackages = data?.optJSONArray("packages")
                listCount = firstPackages?.length() ?: 0
                found.addAll(ParcelParser.parsePackageList(firstPackages, auth.uid, auth.label, System.currentTimeMillis()))
                var p = 2
                while (p <= totalPage && p <= 5) {
                    val rp = client.call(API_LIST_PDS, API_LIST_VERSION, accountPage(p))
                    tokenIssued = tokenIssued || rp.tokenIssued
                    if (!rp.ok) break
                    val list = rp.json?.optJSONObject("data")?.optJSONArray("packages") ?: break
                    listCount += list.length()
                    found.addAll(ParcelParser.parsePackageList(list, auth.uid, auth.label, System.currentTimeMillis()))
                    p++
                }
            }
        } catch (t: Throwable) {
            error = t.javaClass.simpleName
            Log.w(TAG, "pds list threw: $error")
        }

        // An empty successful list is a valid result. No additional requests on session errors.
        if (!denied && !pdsOk && found.isEmpty()) {
            for (variant in listVariants()) {
                try {
                    val r = client.call(API_LIST, API_LIST_VERSION, variant)
                    tokenIssued = tokenIssued || r.tokenIssued
                    chosen = r
                    probes.add("list=${r.retCode.ifEmpty { "?" }}")
                    if (r.ok) break
                    val code = r.retCode
                    // Data-shape retries only help for argument errors; session/token/auth failures
                    // will not change with a different body.
                    if (code.contains("SESSION") || code.contains("TOKEN") ||
                        code.contains("UNAUTHORIZED") || code.contains("AUTH") ||
                        code.contains("ACCOUNT")
                    ) break
                } catch (t: Throwable) {
                    error = t.javaClass.simpleName
                    Log.w(TAG, "list call threw: $error")
                    break
                }
            }
            if (chosen?.ok == true) {
                found.addAll(ParcelParser.parse(chosen.json, auth.uid, auth.label, System.currentTimeMillis()))
            }
        }

        val parcels = ParcelFields.combine(found)
        return Outcome(
            auth = auth,
            api = if (pdsOk) API_LIST_PDS else API_LIST,
            version = API_LIST_VERSION,
            ret = chosen?.retText() ?: pdsRet ?: "(no response)",
            ok = pdsOk || chosen?.ok == true,
            parcels = parcels,
            error = error,
            probes = probes,
            tokenIssued = tokenIssued,
            sessionCount = sessionCount,
            listCount = listCount,
            loginRejected = denied || rejectsSession(chosen?.retCode.orEmpty()),
        )
    }

    /**
     * Queries Cainiao's H5 waybill search & logistics detail endpoints for one active tracking number.
     * Covers cross-platform parcels (e.g. PDD/Douyin/JD) delivered to a Cainiao Station even when
     * `queryPdsPackageDataList` omits them (`inPackageList=false`), and detects real-time station
     * arrival (`AGENT_SIGN` -> 待取件) or sign-off (`SIGN` -> 已签收).
     */
    fun enrichTracking(
        auth: TaobaoAuth,
        trackingNo: String,
        sharedClient: MtopClient? = null,
        recentByAccount: MutableMap<String, List<Parcel>>? = null,
        onResponse: ((MtopResult) -> Unit)? = null,
    ): Parcel? {
        val tn = ParcelFields.tracking(trackingNo)
        if (tn.isEmpty() || !auth.hasLogin) return null
        val client = sharedClient ?: MtopClient(auth.cookieHeader)
        val now = System.currentTimeMillis()
        val pieces = ArrayList<Parcel>(3)
        var packageId = ""
        runCatching {
            val sRes = client.call(API_MINIAPP_SEARCH, "1.0", JSONObject().put("mailNo", tn))
            onResponse?.invoke(sRes)
            if (rejectsSession(sRes.retCode)) return null
            if (sRes.ok) {
                ParcelParser.parseMiniappSearch(sRes.json, tn, auth.uid, auth.label, now)?.let {
                    pieces.add(it)
                    packageId = ParcelParser.matchedPackageId(sRes.json, tn)
                }
            }
        }
        runCatching {
            val dRes = client.call(
                API_LOGISTICS_DETAIL,
                "1.0",
                JSONObject().put("mailNo", tn).put("appName", "GUOGUO"),
            )
            onResponse?.invoke(dRes)
            if (rejectsSession(dRes.retCode)) return ParcelParser.combineLookup(pieces, tn)
            if (dRes.ok) {
                ParcelParser.parseDetailMailNo(dRes.json, tn, auth.uid, auth.label, now)?.let { pieces.add(it) }
            }
        }
        val current = ParcelParser.combineLookup(pieces, tn)
        if (current == null && pieces.isNotEmpty()) return null
        if (current != null && current.pickupCode.isBlank() && ParcelFields.awaitingPickup(current.status) &&
            packageId.isNotEmpty()) {
            // Only the ID returned by this account for this exact waybill may be used.
            runCatching {
                val page = listVariants().first().put("packageIdList", org.json.JSONArray().put(packageId).toString())
                val card = client.call(API_LIST, API_LIST_VERSION, page)
                onResponse?.invoke(card)
                if (rejectsSession(card.retCode)) return current
                if (card.ok) {
                    val fields = ParcelParser.parse(card.json, auth.uid, auth.label, now)
                    pieces.addAll(fields.filter { ParcelFields.tracking(it.trackingNo) == tn })
                }
            }
        }
        // Search and the account list may be updated at different times. After returning from
        // Taobao check the same account's recent cards once, without importing unrelated rows.
        val matched = ParcelParser.combineLookup(pieces, tn)
        if (recentByAccount == null || (matched == null && pieces.isNotEmpty()) ||
            matched != null && (matched.pickupCode.isNotBlank() || ParcelFields.collected(matched.status))) return matched
        val recent = recentByAccount.getOrPut(auth.uid) {
            runCatching {
                val reply = client.call(API_LIST_PDS, API_LIST_VERSION, accountPage(1))
                onResponse?.invoke(reply)
                val cards = if (reply.ok) reply.json?.optJSONObject("data")?.optJSONArray("packages") else null
                ParcelParser.parseCards(cards, auth.uid, auth.label, now)
            }.getOrDefault(emptyList())
        }
        return ParcelParser.combineLookup(pieces + recent, tn)
    }
}
