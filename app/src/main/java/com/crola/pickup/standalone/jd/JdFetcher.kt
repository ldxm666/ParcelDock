package com.crola.pickup.standalone.jd

import android.util.Log
import com.crola.pickup.model.Parcel
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Automatic background H5/API fetcher for JD Express & JD Mall parcels.
 *
 * Uses the saved `jd_cookie` snapshot (`pt_key` + `pt_pin`) to query:
 *  1. Official JD Express LOP production gateway (`POST https://lop-proxy.jd.com/order/searchOrder`
 *     & `/order/searchOrderNew` with `LOP-DN: logistics-mrd.jd.com`, `appid: 158`, `ticket_type: m`),
 *     which directly returns received waybills (`receiveData` / `packageReceiveData`) including
 *     tracking numbers, latest traces, station info, and pickup codes (`receiveCode` / `pickupCode`);
 *  2. JD M-site order endpoints as secondary fallbacks.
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
        var authExpired = false
        var lastErr = ""

        val ticketType = if (auth.cookies["pt_key"].isNullOrEmpty() && !auth.cookies["wq_skey"].isNullOrEmpty()) "wq" else "m"

        // 1. Primary: Official JD Express LOP production endpoints (returns received parcels + receiveCode)
        val lopBody = buildSearchOrderBody(auth.uid)
        val lopEndpoints = listOf(
            LopEndpoint("lop-searchOrder", "https://lop-proxy.jd.com/order/searchOrder", "logistics-mrd.jd.com", 158, "https://m.jdl.com"),
            LopEndpoint("lop-searchOrderNew", "https://lop-proxy.jd.com/order/searchOrderNew", "logistics-mrd.jd.com", 158, "https://m.jdl.com"),
            LopEndpoint("jdl-searchOrder", "https://proxy.jdl.com/order/searchOrder", "logistics-mrd.jd.com", 1042, "https://m.jdl.com"),
        )
        for (ep in lopEndpoints) {
            val resp = httpLopPost(ep, auth.cookieHeader, ticketType, lopBody)
            if (resp.code == 401) {
                Log.i(TAG, "${ep.name} HTTP 401")
                authExpired = true
                lastErr = "京东登录态已失效，请重新登录"
                continue
            }
            if (resp.code in 200..299 && resp.body.startsWith("{")) {
                val root = runCatching { JSONObject(resp.body) }.getOrNull()
                val topKeys = buildList {
                    val it = root?.keys()
                    while (it != null && it.hasNext() && size < 8) add(it.next())
                }.joinToString(",")
                val errObj = root?.optJSONObject("error_response")
                if (errObj != null) {
                    val code = errObj.optInt("code", 0)
                    Log.i(TAG, "${ep.name} HTTP ${resp.code} errCode=$code keys=[$topKeys]")
                    if (code == 142) authExpired = true
                    lastErr = errObj.optString("zh_desc").ifEmpty { "${ep.name}: code=$code" }
                    continue
                }
                val parsed = JdParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                Log.i(TAG, "${ep.name} HTTP ${resp.code} keys=[$topKeys] parsed=${parsed.size}")
                for (p in parsed) mergeParcel(merged, p)
                val hasReceiveStruct = root != null && (
                    root.has("receiveData") || root.has("packageReceiveData") ||
                        root.has("sendData") || root.has("fastReceiveData") ||
                        root.optInt("code", -1) == 1 || root.optInt("code", -1) == 0
                    )
                if (parsed.isNotEmpty() || hasReceiveStruct) {
                    anyHttpOk = true
                    if (merged.isNotEmpty()) break
                } else {
                    val msg = root?.optString("message").orEmpty().ifEmpty { root?.optString("msg").orEmpty() }
                    if (msg.isNotEmpty() && lastErr.isEmpty()) lastErr = msg
                }
            } else {
                Log.i(TAG, "${ep.name} HTTP ${resp.code} bodyLen=${resp.body.length}")
                if (resp.code > 0) lastErr = "${ep.name}: HTTP ${resp.code}"
            }
        }

        // 2. Secondary fallback: JD M-site order list endpoints
        if (!anyHttpOk) {
            val candidates = listOf(
                Endpoint(
                    name = "newUserAllOrderList",
                    url = "https://api.m.jd.com/client.action?functionId=newUserAllOrderList" +
                        "&client=m&clientVersion=1.2.5&t=$now" +
                        "&body=" + enc("""{"page":"1","pagesize":"20","orderType":"wait4Delivery"}"""),
                    referer = "https://trade.m.jd.com/order/orderlist_jdm.shtml",
                    origin = "https://trade.m.jd.com",
                ),
                Endpoint(
                    name = "lite_newUserAllOrderList",
                    url = "https://api.m.jd.com/api?functionId=lite_newUserAllOrderList" +
                        "&appid=jd-cphdeveloper-m&client=m&clientVersion=1.2.5&t=$now" +
                        "&body=" + enc("""{"page":"1","pagesize":"20","orderType":"all","newUiSwitch":"1"}"""),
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
                    if (errCode == "3" || errCode == "101" || errMsg.contains("未登录")) {
                        authExpired = true
                        lastErr = "京东登录态已过期，请重新登录"
                        continue
                    }
                    val parsed = JdParcelParser.parseJson(resp.body, auth.uid, auth.label, now)
                    for (p in parsed) mergeParcel(merged, p)
                    if (parsed.isNotEmpty() || errCode == "0" || root?.has("orderList") == true) {
                        anyHttpOk = true
                    } else if (errMsg.isNotEmpty() && lastErr.isEmpty()) {
                        lastErr = "${ep.name}: $errMsg"
                    }
                }
            }
        }

        Log.i(TAG, "autoFetch uidTail=${auth.uid.takeLast(4)} ok=$anyHttpOk expired=$authExpired parcels=${merged.size} lastErr=$lastErr")
        return when {
            anyHttpOk -> Outcome(
                ok = true,
                auth = auth,
                parcels = merged.values.toList(),
                message = if (merged.isEmpty()) {
                    "后台同步成功，当前无近 30 天待取/在途京东包裹"
                } else {
                    "已自动同步 ${merged.size} 条京东包裹（含取件码 ${merged.values.count { it.pickupCode.isNotEmpty() }} 条）"
                },
                needsWebSync = false,
            )
            authExpired -> Outcome(
                ok = false,
                auth = auth,
                parcels = emptyList(),
                message = lastErr.ifEmpty { "京东登录态已过期，请重新登录" },
                needsWebSync = true,
            )
            else -> Outcome(
                ok = false,
                auth = auth,
                parcels = emptyList(),
                message = lastErr.ifEmpty { "后台同步暂未返回包裹，请稍后重试或重新登录" },
                needsWebSync = true,
            )
        }
    }

    private fun buildSearchOrderBody(pin: String): String {
        val req = JSONObject().apply {
            if (pin.isNotEmpty() && pin != "jd_web") put("operator", pin)
            put("channelInfo", JSONObject().apply {
                put("versionRequest", 0)
                put("orderMedium", "JD-H5")
                put("businessEntry", "800")
            })
            put("baseCondition", JSONObject().apply {
                // Qs.RECV = 1 (receiveData / packageReceiveData = 我收的快递)
                put("searchTypeList", JSONArray().put(1))
            })
            put("pageInfo", JSONObject().apply {
                put("pageSize", 20)
                put("pageNum", 1)
            })
            put("extendProps", JSONObject().apply {
                put("volumeUnit", "M3")
                put("version", 1)
            })
        }
        return JSONArray().put(req).toString()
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

    private data class LopEndpoint(val name: String, val url: String, val lopDn: String, val appId: Int, val origin: String)
    private data class Endpoint(val name: String, val url: String, val referer: String, val origin: String)
    private data class HttpResp(val code: Int, val body: String)

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun httpLopPost(ep: LopEndpoint, cookie: String, ticketType: String, jsonBody: String): HttpResp {
        val conn = (URL(ep.url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            doOutput = true
        }
        return try {
            val appParams = JSONObject().apply {
                put("appid", ep.appId)
                put("ticket_type", ticketType)
                put("biz", "express")
            }.toString()
            val clientInfo = JSONObject().apply {
                put("appName", "c2c")
                put("client", "m")
            }.toString()
            conn.setRequestProperty("User-Agent", MOBILE_UA)
            conn.setRequestProperty("Accept", "application/json, text/plain, */*")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8")
            conn.setRequestProperty("LOP-DN", ep.lopDn)
            conn.setRequestProperty("AppParams", appParams)
            conn.setRequestProperty("ClientInfo", clientInfo)
            conn.setRequestProperty("Origin", ep.origin)
            conn.setRequestProperty("Referer", "${ep.origin}/")
            conn.setRequestProperty("Cookie", cookie)
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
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
