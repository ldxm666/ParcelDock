package com.crola.pickup.standalone.douyin

import android.util.Log
import com.crola.pickup.model.Parcel
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Direct cookie-authenticated H5 API fetcher for Douyin Mall orders & logistics.
 *
 * 1. Verifies session and resolves real `user_id_str` & `screen_name` via
 *    `https://www.douyin.com/passport/web/account/info/`.
 * 2. Queries official Douyin Mall endpoints (`ec.ecombdapi.com/order/list`,
 *    `ec.snssdk.com/order/list`, and `ec.ecombdapi.com/order/logistics/logisticsDetail`)
 *    with the saved `douyin_cookie` snapshot.
 * 3. Complements live in-WebView XHR/fetch capture inside [DouyinStandaloneActivity].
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
        val needsWebSync: Boolean = false,
    )

    fun fetchAccountProfile(cookieHeader: String): AccountProfile {
        if (cookieHeader.isEmpty()) return AccountProfile(false, error = "无 cookie")
        val resp = httpGet(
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
                message = "未检测到抖音登录态（缺少 sessionid / sid_tt）",
                needsWebSync = true,
            )
        }

        // Upgrade uid/nickname from live passport info if available.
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
        var lastErr = ""

        val listUrls = listOf(
            "https://ec.ecombdapi.com/order/list?order_status=0&page=1&size=20" to "https://haohuo.jinritemai.com/",
            "https://ec.snssdk.com/order/list?order_status=0&page=1&size=20" to "https://haohuo.jinritemai.com/",
        )

        for ((url, ref) in listUrls) {
            val resp = httpGet(url, auth.cookieHeader, ref)
            if (resp.code in 200..299 && resp.body.startsWith("{")) {
                val root = runCatching { JSONObject(resp.body) }.getOrNull()
                val msg = root?.optString("msg").orEmpty().ifEmpty { root?.optString("message").orEmpty() }
                val codeStr = root?.optString("code").orEmpty()
                val statusCode = root?.optInt("status_code", -1) ?: -1
                if (msg.contains("未登录") || msg.contains("会话过期")) {
                    lastErr = "抖音商城登录态已过期，请重新登录"
                    continue
                }
                if (msg.contains("风险") || msg.contains("验证")) {
                    lastErr = "接口触发风控校验，请在下方 H5 页面浏览订单自动同步"
                    continue
                }
                val parsed = DouyinParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                for (p in parsed) merged.putIfAbsent(p.key, p)
                orderIds.addAll(DouyinParcelParser.extractOrderIds(resp.body))
                if (codeStr == "0" || statusCode == 0 || parsed.isNotEmpty() || orderIds.isNotEmpty()) {
                    anyOk = true
                    break
                } else if (msg.isNotEmpty()) {
                    lastErr = msg
                }
            } else {
                lastErr = "HTTP ${resp.code}"
            }
        }

        // Enrich discovered order IDs with logisticsDetail (tracking_no + pickup_code + station).
        for (oid in orderIds.take(12)) {
            val url = "https://ec.ecombdapi.com/order/logistics/logisticsDetail?order_id=" + URLEncoder.encode(oid, "UTF-8")
            val resp = httpGet(url, auth.cookieHeader, "https://haohuo.jinritemai.com/")
            if (resp.code in 200..299 && resp.body.startsWith("{")) {
                val parsed = DouyinParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                for (p in parsed) {
                    val prev = merged[p.key]
                    if (prev == null || (prev.pickupCode.isEmpty() && p.pickupCode.isNotEmpty())) {
                        merged[p.key] = p
                    }
                }
            }
        }

        Log.i(TAG, "fetch uidTail=${auth.uid.takeLast(4)} ok=$anyOk profileOk=${profile.ok} parcels=${merged.size} err=$lastErr")
        return if (anyOk || profile.ok) {
            Outcome(
                ok = anyOk || merged.isNotEmpty(),
                auth = auth,
                parcels = merged.values.toList(),
                message = when {
                    merged.isNotEmpty() -> "已同步 ${merged.size} 条抖音商城包裹"
                    anyOk -> "接口正常，暂无近 30 天待取/在途包裹"
                    else -> lastErr.ifEmpty { "账号已验证有效，请在下方 H5 页面查看订单以实时同步" }
                },
                needsWebSync = merged.isEmpty(),
            )
        } else {
            Outcome(
                ok = false,
                auth = auth,
                parcels = emptyList(),
                message = lastErr.ifEmpty { "请在下方完成抖音 H5 登录并打开订单页" },
                needsWebSync = true,
            )
        }
    }

    private data class HttpResp(val code: Int, val body: String)

    private fun httpGet(url: String, cookie: String, referer: String): HttpResp {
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
