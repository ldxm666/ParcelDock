package com.crola.pickup.standalone.douyin

import android.util.Log
import com.crola.pickup.model.Parcel
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Automatic background H5/API fetcher for Douyin Mall orders, logistics & pickup codes.
 *
 * Uses the saved `douyin_cookie` snapshot (`sessionid` / `sid_tt` / `uid_tt`):
 *  1. Verifies session and resolves real `user_id_str` & `screen_name` via
 *     `https://www.douyin.com/passport/web/account/info/`.
 *  2. Queries Douyin Mall's official order-list APIs:
 *     - `POST https://ec.ecombdapi.com/order/yata/orderListQuery` (YATA v1.23.9)
 *     - `POST https://ec.snssdk.com/order/yata/orderListQuery`
 *     - `GET  https://ec.ecombdapi.com/order/list?order_status=0&page=1&size=20`
 *     - `GET  https://ec.snssdk.com/order/list?order_status=0&page=1&size=20`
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
    )

    data class Outcome(
        val ok: Boolean,
        val auth: DouyinAuth,
        val parcels: List<Parcel>,
        val message: String,
        val needsRelogin: Boolean = false,
    )

    fun fetchAccountProfile(cookieHeader: String): AccountProfile {
        if (cookieHeader.isEmpty()) return AccountProfile(false, error = "无 cookie")
        val resp = httpRequest(
            method = "GET",
            url = "https://www.douyin.com/passport/web/account/info/",
            cookie = cookieHeader,
            referer = "https://www.douyin.com/",
        )
        if (resp.code !in 200..299 || !resp.body.startsWith("{")) {
            return AccountProfile(false, error = "HTTP ${resp.code}")
        }
        return try {
            val root = JSONObject(resp.body)
            val data = root.optJSONObject("data")
            val errCode = data?.optInt("error_code", 0) ?: 0
            if (root.optString("message") != "success" || errCode != 0 || data == null) {
                AccountProfile(false, error = data?.optString("description").orEmpty().ifEmpty { "会话已失效" })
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

        // 1. Resolve live UID & nickname via official passport account info.
        val profile = fetchAccountProfile(baseAuth.cookieHeader)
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
        var authExpired = false
        var lastErr = ""

        // 2. Query official Douyin Mall YATA order list (all + wait-receive tab_id=2)
        val yataBodies = listOf(
            buildYataOrderListBody(tabId = 0),
            buildYataOrderListBody(tabId = 2),
        )
        val yataHosts = listOf("https://ec.ecombdapi.com", "https://ec.snssdk.com")
        for (host in yataHosts) {
            var hostSuccess = false
            for (body in yataBodies) {
                val resp = httpRequest(
                    method = "POST",
                    url = "$host/order/yata/orderListQuery",
                    cookie = auth.cookieHeader,
                    referer = "https://haohuo.jinritemai.com/",
                    body = body,
                )
                if (resp.code in 200..299 && resp.body.startsWith("{")) {
                    val root = runCatching { JSONObject(resp.body) }.getOrNull()
                    val statusCode = root?.optInt("status_code", -1) ?: -1
                    val statusMsg = root?.optString("status_msg").orEmpty().ifEmpty { root?.optString("msg").orEmpty() }
                    if (statusCode == 250000002 || statusMsg.contains("重新登录") || statusMsg.contains("未登录")) {
                        authExpired = true
                        lastErr = "抖音登录态已过期，请重新登录"
                        continue
                    }
                    val parsed = DouyinParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                    for (p in parsed) mergeParcel(merged, p)
                    orderIds.addAll(DouyinParcelParser.extractOrderIds(resp.body))
                    if (statusCode == 0 || parsed.isNotEmpty() || orderIds.isNotEmpty()) {
                        anyOk = true
                        hostSuccess = true
                    } else if (statusMsg.isNotEmpty()) {
                        lastErr = statusMsg
                    }
                }
            }
            if (hostSuccess) break
        }

        // 3. Also query classic REST order list as fallback/supplement
        val listUrls = listOf(
            "https://ec.ecombdapi.com/order/list?order_status=0&page=1&size=20",
            "https://ec.snssdk.com/order/list?order_status=0&page=1&size=20",
        )
        for (url in listUrls) {
            val resp = httpRequest(
                method = "GET",
                url = url,
                cookie = auth.cookieHeader,
                referer = "https://haohuo.jinritemai.com/",
            )
            if (resp.code in 200..299 && resp.body.startsWith("{")) {
                val root = runCatching { JSONObject(resp.body) }.getOrNull()
                val msg = root?.optString("msg").orEmpty().ifEmpty { root?.optString("message").orEmpty() }
                val codeStr = root?.optString("code").orEmpty()
                val statusCode = root?.optInt("status_code", -1) ?: -1
                if (msg.contains("未登录") || msg.contains("会话过期")) {
                    authExpired = true
                    lastErr = "抖音商城登录态已过期，请重新登录"
                    continue
                }
                val parsed = DouyinParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                for (p in parsed) mergeParcel(merged, p)
                orderIds.addAll(DouyinParcelParser.extractOrderIds(resp.body))
                if (codeStr == "0" || statusCode == 0 || parsed.isNotEmpty() || orderIds.isNotEmpty()) {
                    anyOk = true
                    break
                } else if (msg.isNotEmpty() && lastErr.isEmpty()) {
                    lastErr = msg
                }
            }
        }

        // 4. Fetch detailed logistics (courier, tracking_no, station, traces, pickup_code) for each active order ID
        for (oid in orderIds.take(15)) {
            val encodedOid = URLEncoder.encode(oid, "UTF-8")
            var gotDetail = false
            for (host in yataHosts) {
                val resp = httpRequest(
                    method = "GET",
                    url = "$host/order/logistics/logisticsDetail?order_id=$encodedOid",
                    cookie = auth.cookieHeader,
                    referer = "https://haohuo.jinritemai.com/",
                )
                if (resp.code in 200..299 && resp.body.startsWith("{")) {
                    val parsed = DouyinParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                    if (parsed.isNotEmpty()) {
                        for (p in parsed) mergeParcel(merged, p)
                        gotDetail = true
                        break
                    }
                }
            }
            if (!gotDetail) continue
        }

        Log.i(TAG, "autoFetch uidTail=${auth.uid.takeLast(4)} ok=$anyOk profileOk=${profile.ok} orders=${orderIds.size} parcels=${merged.size} err=$lastErr")
        return when {
            anyOk -> Outcome(
                ok = true,
                auth = auth,
                parcels = merged.values.toList(),
                message = if (merged.isNotEmpty()) {
                    "已自动同步 ${merged.size} 条抖音商城包裹（含取件码 ${merged.values.count { it.pickupCode.isNotEmpty() }} 条）"
                } else {
                    "后台同步成功，当前无近 30 天待取/在途包裹"
                },
            )
            profile.ok -> Outcome(
                ok = true,
                auth = auth,
                parcels = merged.values.toList(),
                message = lastErr.ifEmpty { "账号有效（${auth.label}），已加入后台自动同步队列" },
            )
            else -> Outcome(
                ok = false,
                auth = auth,
                parcels = emptyList(),
                message = lastErr.ifEmpty { "登录态校验未通过，请重新登录抖音账号" },
                needsRelogin = authExpired,
            )
        }
    }

    private fun buildYataOrderListBody(tabId: Int): String {
        val queryParams = JSONObject().apply {
            put("tab_id", tabId)
            put("cursor", 0)
            put("size", 20)
            put("scene", "order_list")
        }.toString()
        val exParams = JSONObject().apply {
            put("tab_id", tabId)
            put("page_name", "order_list_page")
            put("btm", "a1.b6871.c0.d0")
            put("is_in_applet", false)
            put("is_in_first_applet_page", false)
        }
        return JSONObject().apply {
            put("ex_params", exParams)
            put("query_params", queryParams)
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

    private data class HttpResp(val code: Int, val body: String)

    private fun httpRequest(
        method: String,
        url: String,
        cookie: String,
        referer: String,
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
            conn.setRequestProperty("Origin", "https://haohuo.jinritemai.com")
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
            HttpResp(-1, t.message ?: t.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }
}
