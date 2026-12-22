package com.crola.pickup.standalone.cainiao

import android.util.Log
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
    )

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

    /**
     * Pickup-code related query endpoints. None of them takes a station argument in its
     * smali request class except positionName/verifyVersion, so a bare call tells us
     * whether a logged-in Taobao session is enough or a station id is mandatory.
     */
    private fun pickupDiagnostics(): List<Pair<String, JSONObject>> = listOf(
        "mtop.cainiao.nbpickup.identitycode.get.cn" to JSONObject(),
        "mtop.cainiao.nbpickup.phone.pickup.package.get.cn" to JSONObject(),
        "mtop.cainiao.nbpickup.phone.pickup.code.get.cn" to JSONObject(),
    )

    fun fetch(auth: TaobaoAuth): Outcome {
        val client = MtopClient(auth.cookieHeader)
        val probes = ArrayList<String>()
        var error: String? = null
        var tokenIssued = false
        var sessionCount = -1

        // Probe: tells us whether the cookie2 session is accepted, and warms _m_h5_tk if the
        // gateway wants to hand one out.
        try {
            val session = client.call(API_SESSION, "1.0", JSONObject())
            tokenIssued = tokenIssued || session.tokenIssued
            probes.add("session=${session.retCode.ifEmpty { "?" }}")
            sessionCount = session.json?.optJSONObject("data")?.optInt("result", -1) ?: -1
            Log.d(TAG, "session probe ret=${session.retText()} count=$sessionCount")
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "session probe threw: $error")
        }

        val found = ArrayList<Parcel>()
        var chosen: MtopResult? = null
        var pdsRet: String? = null
        var pdsOk = false
        var listCount = -1

        // Primary path: the real list endpoint (returns data.packages[]).
        try {
            val info = JSONObject()
                .put("needFindTemporality", true)
                .put("needAppointment", true)
            val page = JSONObject()
                .put("pageSize", 40)
                .put("currentPage", 1)
                .put("needTemporality", false)
                .put("needDynInfo", info.toString().replace('"', '\''))
            val r = client.call(API_LIST_PDS, API_LIST_VERSION, page)
            tokenIssued = tokenIssued || r.tokenIssued
            pdsRet = r.retText()
            pdsOk = r.ok
            probes.add("pds=${r.retCode.ifEmpty { "?" }}")
            Log.d(TAG, "pds list ret=$pdsRet")
            if (r.ok) {
                val data = r.json?.optJSONObject("data")
                val totalPage = data?.optInt("totalPage", 1) ?: 1
                val firstPackages = data?.optJSONArray("packages")
                listCount = firstPackages?.length() ?: 0
                found.addAll(ParcelParser.parsePackageList(firstPackages, auth.uid, auth.label, System.currentTimeMillis()))
                var p = 2
                while (p <= totalPage && p <= 5) {
                    val next = JSONObject()
                        .put("pageSize", 40)
                        .put("currentPage", p)
                        .put("needTemporality", false)
                        .put("needDynInfo", info.toString().replace('"', '\''))
                    val rp = client.call(API_LIST_PDS, API_LIST_VERSION, next)
                    tokenIssued = tokenIssued || rp.tokenIssued
                    if (!rp.ok) break
                    val list = rp.json?.optJSONObject("data")?.optJSONArray("packages") ?: break
                    listCount += list.length()
                    found.addAll(ParcelParser.parsePackageList(list, auth.uid, auth.label, System.currentTimeMillis()))
                    p++
                }
            }
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "pds list threw: $error")
        }

        // Fallback: old experimental call (needs packageIdList, kept so the probe still says why it fails).
        if (found.isEmpty()) {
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
                    error = t.message ?: t.javaClass.simpleName
                    Log.w(TAG, "list call threw: $error")
                    break
                }
            }
            if (chosen?.ok == true) {
                found.addAll(ParcelParser.parse(chosen.json, auth.uid, auth.label, System.currentTimeMillis()))
            }
        }

        // Diagnostics only when the list call did not give us anything.
        if (found.isEmpty() && auth.hasLogin) {
            for ((api, body) in pickupDiagnostics()) {
                try {
                    val r = client.call(api, "1.0", body)
                    tokenIssued = tokenIssued || r.tokenIssued
                    val short = api.removePrefix("mtop.cainiao.")
                    probes.add("$short=${r.retCode.ifEmpty { "?" }}")
                    if (r.ok) {
                        found.addAll(ParcelParser.parse(r.json, auth.uid, auth.label, System.currentTimeMillis()))
                    }
                } catch (t: Throwable) {
                    error = t.message ?: t.javaClass.simpleName
                    Log.w(TAG, "diag $api threw: $error")
                }
            }
            Log.d(TAG, "pickup diagnostics: ${probes.joinToString(" / ")}")
        }

        val parcels = found.distinctBy { it.key }
        Log.d(
            TAG,
            "fetch done ok=${pdsOk || chosen?.ok == true} ret=${pdsRet ?: chosen?.retText()} parcels=${parcels.size} " +
                "cookies=${client.cookieNames().size} hasLogin=${auth.hasLogin} count=$sessionCount",
        )
        return Outcome(
            auth = auth,
            api = if (pdsOk) API_LIST_PDS else API_LIST,
            version = API_LIST_VERSION,
            ret = pdsRet ?: chosen?.retText() ?: "(no response)",
            ok = pdsOk || chosen?.ok == true,
            parcels = parcels,
            error = error,
            probes = probes,
            tokenIssued = tokenIssued,
            sessionCount = sessionCount,
            listCount = listCount,
        )
    }
}
