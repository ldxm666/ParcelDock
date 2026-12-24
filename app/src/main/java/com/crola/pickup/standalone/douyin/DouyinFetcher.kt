package com.crola.pickup.standalone.douyin

import android.util.Log
import com.crola.pickup.model.Parcel
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

/**
 * Automatic background H5/API fetcher for Douyin Mall orders, logistics & pickup codes.
 *
 * Uses the saved `douyin_cookie` snapshot (`sessionid` / `sid_tt` / `uid_tt`):
 *  1. Verifies session and resolves real `user_id_str` & `screen_name` via
 *     `https://www.douyin.com/passport/web/account/info/` (and web profile fallback).
 *  2. Queries Douyin Mall's official order-list APIs:
 *     - `POST https://ec.ecombdapi.com/order/yata/orderListQuery` (YATA v1.23.9)
 *     - `GET  https://ec.ecombdapi.com/order/list?order_status=0&page=1&size=20`
 *  3. Enriches every active order ID with `GET /order/logistics/logisticsDetail?order_id=...`
 *     so tracking numbers, station names, statuses, and pickup codes sync automatically in
 *     background [com.crola.pickup.service.AutoFetch] with zero manual scraping.
 */
object DouyinFetcher {

    private const val TAG = "DouyinStandalone"
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    data class AccountProfile(
        val ok: Boolean,
        val uid: String = "",
        val label: String = "",
        val error: String = "",
        val stoppedByHttp: Int? = null,
    )

    data class Outcome(
        val ok: Boolean,
        val auth: DouyinAuth,
        val parcels: List<Parcel>,
        val message: String,
        val needsRelogin: Boolean = false,
    )

    // A profile can still be valid when the separate order service needs a new login.
    // Only an order-list success counts as a completed sync, including an empty list.
    internal fun orderResult(
        auth: DouyinAuth,
        parcels: List<Parcel>,
        ordersRead: Boolean,
        loginRequired: Boolean,
    ): Outcome = when {
        loginRequired -> Outcome(false, auth, emptyList(), "抖音商城登录已失效，请重新登录或切换已保存账号", true)
        ordersRead -> Outcome(
            true, auth, parcels,
            if (parcels.isEmpty()) "同步成功，当前未发现可显示的包裹"
            else "已同步 ${parcels.size} 条抖音商城包裹，其中 ${parcels.count { it.pickupCode.isNotEmpty() }} 条有取件码",
        )
        else -> Outcome(false, auth, emptyList(), "暂时无法获取订单，已保留登录信息，请稍后重试")
    }

    fun fetchAccountProfile(cookieHeader: String, csrfToken: String = ""): AccountProfile {
        if (cookieHeader.isEmpty()) return AccountProfile(false, error = "无 cookie")

        // Primary: Douyin web passport account info (no cross-origin Origin header)
        val resp = httpRequest(
            method = "GET",
            url = "https://www.douyin.com/passport/web/account/info/",
            cookie = cookieHeader,
            referer = "https://www.douyin.com/",
            origin = null,
            csrfToken = csrfToken,
        )
        if (resp.code in stopCodes) return AccountProfile(false, stoppedByHttp = resp.code)
        Log.i(TAG, "profile passport HTTP ${resp.code} bodyLen=${resp.body.length} err=${resp.errType}")
        if (resp.code in 200..299 && resp.body.startsWith("{")) {
            val parsed = parsePassportAccountInfo(resp.body)
            if (parsed.ok) return parsed
            Log.i(TAG, "profile passport rejected: ${parsed.error}")
        }

        // Secondary: Douyin web self profile endpoint
        val resp2 = httpRequest(
            method = "GET",
            url = "https://www.douyin.com/aweme/v1/web/user/profile/self/?device_platform=webapp&aid=6383&channel=channel_pc_web",
            cookie = cookieHeader,
            referer = "https://www.douyin.com/",
            origin = null,
            csrfToken = csrfToken,
        )
        if (resp2.code in stopCodes) return AccountProfile(false, stoppedByHttp = resp2.code)
        Log.i(TAG, "profile webSelf HTTP ${resp2.code} bodyLen=${resp2.body.length} err=${resp2.errType}")
        if (resp2.code in 200..299 && resp2.body.startsWith("{")) {
            runCatching {
                val root = JSONObject(resp2.body)
                val user = root.optJSONObject("user")
                val uid = user?.optString("uid").orEmpty().ifEmpty { user?.optString("user_id").orEmpty() }
                val nick = user?.optString("nickname").orEmpty().trim()
                if (uid.isNotEmpty()) return AccountProfile(ok = true, uid = uid, label = nick)
            }
        }
        return AccountProfile(false, error = if (resp.code > 0) "HTTP ${resp.code}" else resp.errType.ifEmpty { "网络异常" })
    }

    private fun parsePassportAccountInfo(body: String): AccountProfile {
        return try {
            val root = JSONObject(body)
            val data = root.optJSONObject("data")
            val errCode = data?.optInt("error_code", 0) ?: 0
            if (root.optString("message") != "success" || errCode != 0 || data == null) {
                AccountProfile(false, error = "errCode=$errCode")
            } else {
                val uid = data.optString("user_id_str")
                    .ifEmpty { data.optLong("user_id", 0L).takeIf { it > 0L }?.toString().orEmpty() }
                val nick = data.optString("screen_name").ifEmpty { data.optString("name") }.trim()
                AccountProfile(ok = uid.isNotEmpty(), uid = uid, label = nick)
            }
        } catch (t: Throwable) {
            AccountProfile(false, error = t.javaClass.simpleName)
        }
    }

    private val stopCodes = setOf(401, 403, 429)

    fun fetch(baseAuth: DouyinAuth): Outcome {
        if (!baseAuth.hasLogin || baseAuth.cookieHeader.isEmpty()) {
            return Outcome(
                ok = false,
                auth = baseAuth,
                parcels = emptyList(),
                message = "未检测到抖音登录态（请先完成 H5 登录）",
                needsRelogin = true,
            )
        }

        val csrfToken = baseAuth.cookies["passport_csrf_token"].orEmpty()
            .ifEmpty { baseAuth.cookies["passport_csrf_token_default"].orEmpty() }

        // 1. Resolve live UID & nickname via official passport account info.
        val profile = fetchAccountProfile(baseAuth.cookieHeader, csrfToken)
        profile.stoppedByHttp?.let { return orderResult(baseAuth, emptyList(), false, it == 401) }
        val auth = if (profile.ok && profile.uid.isNotEmpty()) {
            baseAuth.copy(
                uid = profile.uid,
                label = profile.label.ifEmpty { baseAuth.label },
            )
        } else {
            baseAuth
        }

        val now = System.currentTimeMillis()
        val merged = LinkedHashMap<String, Parcel>()
        val orderIds = LinkedHashSet<String>()
        var anyOk = false
        fun interrupted(loginRequired: Boolean) = orderResult(auth, emptyList(), false, loginRequired)

        // 2. Query official Douyin Mall YATA order list (exact OrderCommonYataRequest schema:
        // tab=0 all orders, tab=3 wait-receive; query_params omitted on first page).
        val yataTabs = listOf(0, 3)
        val yataUrls = listOf(
            "https://ec.ecombdapi.com/order/yata/orderListQuery?aid=1128",
            "https://ec.ecombdapi.com/order/yata/orderListQuery",
            "https://ec.ecombdapi.com/order/yata/orderListQuery?aid=6383",
        )
        for (url in yataUrls) {
            var urlSuccess = false
            for (tab in yataTabs) {
                val body = buildYataOrderListBody(tab = tab)
                val resp = httpRequest(
                    method = "POST",
                    url = url,
                    cookie = auth.cookieHeader,
                    referer = "https://www.douyin.com/",
                    origin = null,
                    csrfToken = csrfToken,
                    body = body,
                )
                if (resp.code in stopCodes) return interrupted(resp.code == 401)
                if (resp.code in 200..299 && resp.body.startsWith("{")) {
                    val root = runCatching { JSONObject(resp.body) }.getOrNull()
                    val statusCode = root?.optInt("status_code", -1) ?: -1
                    val statusMsg = root?.optString("status_msg").orEmpty().ifEmpty { root?.optString("msg").orEmpty() }
                    val topKeys = sampleKeys(root)
                    val parsed = DouyinParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                    val ids = DouyinParcelParser.extractOrderIds(resp.body)
                    Log.i(TAG, "yata tab=$tab HTTP ${resp.code} sc=$statusCode len=${resp.body.length} keys=[$topKeys] ids=${ids.size} parsed=${parsed.size}")
                    if (statusCode == 250000002 || statusMsg.contains("重新登录") || statusMsg.contains("未登录")) {
                        return interrupted(true)
                    }
                    for (p in parsed) mergeParcel(merged, p)
                    orderIds.addAll(ids)
                    if (statusCode == 0 || parsed.isNotEmpty() || ids.isNotEmpty()) {
                        anyOk = true
                        urlSuccess = true
                    }
                } else {
                    Log.i(TAG, "yata tab=$tab HTTP ${resp.code} bodyLen=${resp.body.length} err=${resp.errType}")
                }
            }
            if (urlSuccess) break
        }

        // 3. Query classic REST order list only if YATA orderListQuery did not succeed
        if (!anyOk) {
            val listUrls = listOf(
                "https://ec.ecombdapi.com/order/list?aid=1128&order_status=0&page=1&size=20",
                "https://ec.ecombdapi.com/order/list?order_status=0&page=1&size=20",
            )
            for (url in listUrls) {
                val resp = httpRequest(
                    method = "GET",
                    url = url,
                    cookie = auth.cookieHeader,
                    referer = "https://www.douyin.com/",
                    origin = null,
                    csrfToken = csrfToken,
                )
                if (resp.code in stopCodes) return interrupted(resp.code == 401)
                if (resp.code in 200..299 && resp.body.startsWith("{")) {
                    val root = runCatching { JSONObject(resp.body) }.getOrNull()
                    val msg = root?.optString("msg").orEmpty().ifEmpty { root?.optString("message").orEmpty() }
                    val codeStr = root?.optString("code").orEmpty()
                    val statusCode = root?.optInt("status_code", -1) ?: -1
                    val parsed = DouyinParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                    val ids = DouyinParcelParser.extractOrderIds(resp.body)
                    Log.i(TAG, "orderList HTTP ${resp.code} code=$codeStr sc=$statusCode keys=[${sampleKeys(root)}] ids=${ids.size} parsed=${parsed.size}")
                    if (msg.contains("未登录") || msg.contains("会话过期") || codeStr == "10001010A") {
                        return interrupted(true)
                    }
                    for (p in parsed) mergeParcel(merged, p)
                    orderIds.addAll(ids)
                    if (codeStr == "0" || statusCode == 0 || parsed.isNotEmpty() || ids.isNotEmpty()) {
                        anyOk = true
                        break
                    }
                } else {
                    Log.i(TAG, "orderList HTTP ${resp.code} bodyLen=${resp.body.length} err=${resp.errType}")
                }
            }
        }

        // 4. Fetch detailed logistics (courier, tracking_no, station, traces, pickup_code) for each active order ID
        for (oid in orderIds.take(15)) {
            val encodedOid = URLEncoder.encode(oid, "UTF-8")
            val resp = httpRequest(
                method = "GET",
                url = "https://ec.ecombdapi.com/order/logistics/logisticsDetail?aid=1128&order_id=$encodedOid",
                cookie = auth.cookieHeader,
                referer = "https://www.douyin.com/",
                origin = null,
                csrfToken = csrfToken,
            )
            if (resp.code in stopCodes) return interrupted(resp.code == 401)
            if (resp.code in 200..299 && resp.body.startsWith("{")) {
                val parsed = DouyinParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                for (p in parsed) mergeParcel(merged, p)
            }
        }

        Log.i(TAG, "autoFetch ok=$anyOk orders=${orderIds.size} parcels=${merged.size}")
        return orderResult(auth, merged.values.toList(), anyOk, false)
    }

    private fun sampleKeys(root: JSONObject?): String {
        if (root == null) return ""
        val out = ArrayList<String>(8)
        val it = root.keys()
        while (it.hasNext() && out.size < 8) out.add(it.next())
        return out.joinToString(",")
    }

    private fun buildYataOrderListBody(tab: Int): String {
        val orderListParams = JSONObject().apply {
            put("tab", tab)
            put("is_first_enter", true)
        }
        val exParams = JSONObject().apply {
            put("is_split", "0")
            put("is_in_applet", false)
            put("is_in_first_applet_page", false)
            put("page_type", "YATA_Android")
            put("query_type", 1)
            put("order_list_params", orderListParams)
            put("status_bar_height", 44)
            put("hide_guess_you_like", true)
            put("safe_area_bottom_height", 0)
            put("yata_session_id", UUID.randomUUID().toString())
            put("btm", "a1.b6871.c0.d0")
            put("system_font_scale", 1.0)
            put("custom_dynamic_params", JSONObject())
        }
        return JSONObject().apply {
            put("ex_params", exParams)
            put("yata_version", "1.23.9")
        }.toString()
    }

    private fun mergeParcel(map: MutableMap<String, Parcel>, incoming: Parcel) {
        val prev = map[incoming.key]
        if (prev == null) {
            map[incoming.key] = incoming
            return
        }
        map[incoming.key] = prev.copy(
            pickupCode = incoming.pickupCode.ifEmpty { prev.pickupCode },
            barcode = incoming.barcode.ifEmpty { prev.barcode },
            stationName = incoming.stationName.ifEmpty { prev.stationName },
            stationAddress = incoming.stationAddress.ifEmpty { prev.stationAddress },
            carrier = incoming.carrier.ifEmpty { prev.carrier },
            trackingNo = incoming.trackingNo.ifEmpty { prev.trackingNo },
            phoneTail = incoming.phoneTail.ifEmpty { prev.phoneTail },
            shelf = incoming.shelf.ifEmpty { prev.shelf },
            status = incoming.status.ifEmpty { prev.status },
            updatedAt = maxOf(prev.updatedAt, incoming.updatedAt),
        )
    }

    private data class HttpResp(val code: Int, val body: String, val errType: String = "")

    private fun httpRequest(
        method: String,
        url: String,
        cookie: String,
        referer: String,
        origin: String?,
        csrfToken: String,
        body: String? = null,
    ): HttpResp {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 12_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            doOutput = body != null
        }
        return try {
            conn.setRequestProperty("User-Agent", MOBILE_UA)
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.setRequestProperty("Referer", referer)
            if (!origin.isNullOrEmpty()) conn.setRequestProperty("Origin", origin)
            if (csrfToken.isNotEmpty()) conn.setRequestProperty("x-tt-passport-csrf-token", csrfToken)
            conn.setRequestProperty("Cookie", cookie)
            if (body != null) {
                conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }?.trim().orEmpty()
            HttpResp(code, text)
        } catch (t: Throwable) {
            HttpResp(-1, "", t.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }
}
