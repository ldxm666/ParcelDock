package com.crola.pickup.standalone.jd

import android.util.Log
import com.crola.pickup.model.Parcel
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Direct cookie-authenticated H5 API fetcher for JD Express & JD Mall orders.
 *
 * Uses the saved `jd_cookie` snapshot (`pt_key` + `pt_pin`) to query JD M-site order/logistics
 * endpoints during background AutoFetch and "刷新全部账号". When JD's Color gateway requires
 * interactive browser context (`h5st`), the user can also sync live inside [JdStandaloneActivity]'s
 * embedded WebView via [com.crola.pickup.standalone.h5.H5ResponseBridge].
 */
object JdFetcher {

    private const val TAG = "JdStandalone"
    private const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    data class Outcome(
        val ok: Boolean,
        val auth: JdAuth,
        val parcels: List<Parcel>,
        val message: String,
        val needsWebSync: Boolean = false,
    )

    fun fetch(auth: JdAuth): Outcome {
        if (!auth.hasLogin || auth.cookieHeader.isEmpty()) {
            return Outcome(
                ok = false,
                auth = auth,
                parcels = emptyList(),
                message = "未检测到京东登录态（缺少 pt_key / pt_pin）",
                needsWebSync = true,
            )
        }

        val now = System.currentTimeMillis()
        val merged = LinkedHashMap<String, Parcel>()
        var anyHttpOk = false
        var lastErr = ""

        val candidates = listOf(
            // 1. JD M-site unified order list (lite_newUserAllOrderList on api.m.jd.com)
            Endpoint(
                name = "lite_newUserAllOrderList",
                url = "https://api.m.jd.com/api?functionId=lite_newUserAllOrderList" +
                    "&appid=jd-cphdeveloper-m&client=m&clientVersion=1.2.5&t=$now" +
                    "&body=" + enc("""{"page":"1","pagesize":"20","orderType":"all","newUiSwitch":"1"}"""),
                referer = "https://wqs.jd.com/order/orderlist_merge.shtml",
                origin = "https://wqs.jd.com",
            ),
            // 2. JD M-site current / wait-receive orders
            Endpoint(
                name = "getCurrentOrderList",
                url = "https://api.m.jd.com/api?functionId=getCurrentOrderList" +
                    "&appid=jd-cphdeveloper-m&client=m&clientVersion=1.2.5&t=$now" +
                    "&body=" + enc("""{"page":"1","pagesize":"20"}"""),
                referer = "https://wqs.jd.com/order/orderlist_merge.shtml",
                origin = "https://wqs.jd.com",
            ),
            // 3. JD classic M-site wait4Delivery order list
            Endpoint(
                name = "newUserAllOrderList",
                url = "https://api.m.jd.com/client.action?functionId=newUserAllOrderList" +
                    "&client=m&clientVersion=1.2.5&t=$now" +
                    "&body=" + enc("""{"page":"1","pagesize":"20","orderType":"wait4Delivery"}"""),
                referer = "https://trade.m.jd.com/order/orderlist_jdm.shtml",
                origin = "https://trade.m.jd.com",
            ),
            // 4. JD WQS wait-receive orders endpoint (classic H5 order list)
            Endpoint(
                name = "wqOrderList",
                url = "https://wq.jd.com/bases/orderlist/list?callersource=mainorder&t=$now&sceneval=2&order_type=3&start_page=1&page_size=20",
                referer = "https://wqs.jd.com/order/orderlist_merge.shtml",
                origin = "https://wqs.jd.com",
            ),
        )

        for (ep in candidates) {
            val resp = httpGet(ep.url, auth.cookieHeader, ep.referer, ep.origin)
            if (resp.code in 200..299 && resp.body.startsWith("{")) {
                val root = runCatching { JSONObject(resp.body) }.getOrNull()
                val errCode = root?.optString("code").orEmpty()
                val errMsg = root?.optString("msg").orEmpty().ifEmpty { root?.optString("message").orEmpty() }
                val notLogged = errCode == "3" || errCode == "101" || errMsg.contains("未登录")
                if (notLogged) {
                    lastErr = "登录态已过期，请重新登录"
                    continue
                }
                val parsed = JdParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                if (parsed.isNotEmpty()) {
                    anyHttpOk = true
                    for (p in parsed) merged.putIfAbsent(p.key, p)
                } else if (errCode == "0" || root?.has("orderList") == true || root?.has("data") == true) {
                    anyHttpOk = true
                } else if (errMsg.isNotEmpty()) {
                    lastErr = "${ep.name}: $errMsg"
                }
            } else {
                lastErr = "${ep.name}: HTTP ${resp.code}"
            }
        }

        Log.i(TAG, "fetch uidTail=${auth.uid.takeLast(4)} ok=$anyHttpOk parcels=${merged.size} lastErr=$lastErr")
        return if (anyHttpOk) {
            Outcome(
                ok = true,
                auth = auth,
                parcels = merged.values.toList(),
                message = if (merged.isEmpty()) "接口正常，暂无近 30 天待取/在途包裹（也可在下方查件页实时抓取）" else "已同步 ${merged.size} 条包裹",
                needsWebSync = merged.isEmpty(),
            )
        } else {
            Outcome(
                ok = false,
                auth = auth,
                parcels = emptyList(),
                message = lastErr.ifEmpty { "直连受网关风控限制，请在下方 H5 查件页打开即可自动同步" },
                needsWebSync = true,
            )
        }
    }

    private data class Endpoint(val name: String, val url: String, val referer: String, val origin: String)
    private data class HttpResp(val code: Int, val body: String)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun httpGet(url: String, cookie: String, referer: String, origin: String): HttpResp {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 12_000
            readTimeout = 15_000
            instanceFollowRedirects = true
        }
        return try {
            conn.setRequestProperty("User-Agent", MOBILE_UA)
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.setRequestProperty("Referer", referer)
            conn.setRequestProperty("Origin", origin)
            conn.setRequestProperty("Cookie", cookie)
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
