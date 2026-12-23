package com.crola.pickup.standalone.pdd

import android.annotation.SuppressLint
import android.content.Context
import android.provider.Settings
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.h5.H5ResponseBridge
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.ParcelTime
import com.crola.pickup.store.PickupDb
import com.xunmeng.pinduoduo.secure.SecureNative
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

/**
 * 拼多多「内置直取」多账号实现。
 *
 * 凭证来源：PickupDb.credentials("pdd")。Hook 侧从 PDD 登录态 / pinUserFile 自动采集，
 * 每个 (app,uid) 一行；用户每切换一个 PDD 账号，就会多一条凭证。
 *
 * 已验证的接口链路（2026-12，PDD 8.28.0）：
 *   POST /api/aristotle/order_list_v4  body {"type":"all",...}
 *   GET  /api/express/shipping/track?shipping_id=&tracking_number=&query_type=1
 *        &entry_source=18&order_sn=&refer_scene=1
 *   -> shipping.pick_code / shipping.cabinet_info / shipping.sign_code_info
 *
 * 注意：
 *  - track 必须 GET；POST 会返回 {"error_code":"9990"}。
 *  - H5 登录的 PDDAccessToken 与 App AccessToken 不等效，打 App API 返回 40001。
 *    因此 H5 登录只保留作实验入口；真正可用的是 credentials 里的 App token。
 *  - 该账号目前 12 个已发货订单全部已取件，pick_code/cabinet_info/sign_code_info 为 null；
 *    字段结构已确认，拿到“待取件”订单时即会填充。
 */
object PddStandalone {

    const val APP = "pdd"
    const val PKG = "com.xunmeng.pinduoduo"
    const val H5_LOGIN_URL = "https://mobile.yangkeduo.com/login.html?from=https%3A%2F%2Fmobile.yangkeduo.com%2Fpersonal.html"
    const val H5_PERSONAL_URL = "https://mobile.yangkeduo.com/personal.html"
    const val H5_ORDERS_URL = "https://mobile.yangkeduo.com/orders.html"

    private const val API = "https://api.pinduoduo.com"
    private const val H5_PROXY_API = "https://mobile.yangkeduo.com/proxy/api"
    private const val UA = "Pinduoduo/8.28.0"
    private const val H5_MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val H5_COOKIE_URLS = listOf(
        "https://mobile.yangkeduo.com/",
        "https://mobile.yangkeduo.com/login.html",
        "https://mobile.yangkeduo.com/personal.html",
        "https://mobile.yangkeduo.com/orders.html",
        "https://yangkeduo.com/",
        "https://m.pinduoduo.com/",
    )

    data class Session(
        val accessToken: String,
        val uid: String,
        val uin: String = "",
        val source: String = "",
    )

    /** Result of fetching PDD's global station outbound identity barcode (Code 128). */
    data class IdentityCodeResult(
        val ok: Boolean,
        val code: String = "",
        val expireAtMs: Long = 0L,
        val mobileDesc: String = "",
        val error: String = "",
    )

    /** One bound pickup phone number returned by PDD's /api/apoc/express/detail. */
    data class BoundMobile(
        val mobileId: String,
        val mobileIdScene: Int = 1,
        val maskedPhone: String,
        val alias: String = "",
        val commonlyUsed: Boolean = false,
    )

    data class BoundMobileListResult(
        val ok: Boolean,
        val list: List<BoundMobile> = emptyList(),
        val error: String = "",
    )

    data class SmsSendResult(
        val ok: Boolean,
        val mobileId: String = "",
        val error: String = "",
    )

    data class SimpleResult(
        val ok: Boolean,
        val message: String = "",
    )

    /** 单个账号的拉取结果，用于 Activity 展示。 */
    data class AccountFetch(
        val uid: String,
        val label: String,
        val orders: Int,
        val shipped: Int,
        val parcels: Int,
        val withCode: Int,
        val error: String = "",
    )

    fun androidId(ctx: Context): String =
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) ?: ""

    /**
     * 从当前 WebView 的 Cookie 读 PDD H5 会话（扫描全部 yangkeduo/pinduoduo 域）。
     */
    fun readH5Session(): Session? {
        val cm = CookieManager.getInstance()
        val map = LinkedHashMap<String, String>()
        for (url in H5_COOKIE_URLS) {
            val cookie = try {
                cm.getCookie(url)
            } catch (_: Throwable) {
                null
            } ?: continue
            for (part in cookie.split(";")) {
                val i = part.indexOf('=')
                if (i > 0) {
                    val k = part.substring(0, i).trim()
                    val v = part.substring(i + 1).trim()
                    if (k.isNotEmpty() && v.isNotEmpty() && !map.containsKey(k)) map[k] = v
                }
            }
        }
        val token = map["PDDAccessToken"].orEmpty()
        if (token.isEmpty()) return null
        val uid = map["pdd_user_id"].orEmpty().ifEmpty { "h5_" + sha1Short(token) }
        return Session(token, uid, map["pdd_user_uin"].orEmpty(), "h5")
    }

    /** Extracts a PDD H5 login session directly from intercepted login/verification JSON responses. */
    fun parseH5SessionFromJson(raw: String): Session? {
        if (!raw.contains("access_token") && !raw.contains("PDDAccessToken")) return null
        return try {
            val root = JSONObject(raw)
            val data = root.optJSONObject("result") ?: root.optJSONObject("data") ?: root
            val token = data.optString("access_token")
                .ifEmpty { root.optString("access_token") }
                .trim()
            if (token.length < 16) return null
            val uid = data.optString("uid")
                .ifEmpty { data.optLong("uid", 0L).takeIf { it > 0L }?.toString().orEmpty() }
                .ifEmpty { root.optString("uid") }
                .ifEmpty { "h5_" + sha1Short(token) }
            val uin = data.optString("uin").ifEmpty { root.optString("uin") }.trim()
            Session(token, uid, uin, "h5")
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * H5 登录 WebView 入口：
     *  - 去除 Android WebView 默认 `; wv)` UA 标识，避免验证页误判原生桥接导致通过验证码后无响应；
     *  - 指定 `?from=personal.html` 回跳目标并配置完整 WebChromeClient / MixedContent；
     *  - 同时挂载只读 XHR/fetch 监听，即使验证码通过后前端未跳转也能第一时间捕获登录凭证。
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun setupH5Login(web: WebView, onSession: (Session?) -> Unit) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            // Always replace Android WebView's default "; wv)" UA with clean mobile Chrome UA so
            // PDD's psnl_verification.html runs standard H5 redirect/cookie callbacks cleanly.
            userAgentString = H5_MOBILE_UA
        }
        H5ResponseBridge.attach(web, onJsonResponse = { _, body ->
            val fromJson = parseH5SessionFromJson(body)
            if (fromJson != null) {
                web.post { onSession(fromJson) }
            } else {
                cm.flush()
                readH5Session()?.let { s -> web.post { onSession(s) } }
            }
        })
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.confirm()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.confirm()
                return true
            }

            override fun onCloseWindow(window: WebView?) {
                cm.flush()
                val s = readH5Session()
                if (s != null) {
                    onSession(s)
                } else {
                    web.loadUrl(H5_PERSONAL_URL)
                }
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                val http = url.startsWith("http://", true) || url.startsWith("https://", true)
                if (!http) {
                    Log.i("PddH5Login", "blocked non-http url scheme: ${url.take(80)}")
                    // If PDD tried to bounce back via pinduoduo:// after verification, check cookies immediately.
                    cm.flush()
                    readH5Session()?.let { onSession(it) }
                    return true
                }
                return false
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    Log.w("PddH5Login", "main frame error: ${error?.description}")
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                cm.flush()
                H5ResponseBridge.inject(view)
                onSession(readH5Session())
            }
        }
        web.loadUrl(H5_LOGIN_URL)
    }

    private fun sha1Short(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until minOf(6, d.size)) sb.append(String.format(Locale.ROOT, "%02x", d[i]))
        return sb.toString()
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

    private data class Resp(val code: Int, val json: JSONObject?, val text: String)

    private fun request(
        method: String,
        path: String,
        token: String,
        etag: String,
        antiToken: String,
        body: JSONObject? = null,
        uid: String = "",
        preferH5Proxy: Boolean = false,
    ): Resp {
        if (preferH5Proxy) {
            val h5Resp = rawRequest(
                method = method,
                fullUrl = buildH5ProxyUrl(path, uid),
                token = token,
                etag = etag,
                antiToken = antiToken,
                body = body,
                h5Cookie = buildH5Cookie(token, uid),
            )
            if (h5Resp.code in 200..299 && h5Resp.json != null && h5Resp.json.optInt("error_code", 0) != 40001) {
                return h5Resp
            }
        }
        val appResp = rawRequest(
            method = method,
            fullUrl = API + path,
            token = token,
            etag = etag,
            antiToken = antiToken,
            body = body,
            h5Cookie = "",
        )
        val appAuthFailed = appResp.code == 424 || appResp.json?.optInt("error_code", 0) == 40001
        if (!preferH5Proxy && appAuthFailed) {
            val h5Resp = rawRequest(
                method = method,
                fullUrl = buildH5ProxyUrl(path, uid),
                token = token,
                etag = etag,
                antiToken = antiToken,
                body = body,
                h5Cookie = buildH5Cookie(token, uid),
            )
            if (h5Resp.code in 200..299 && h5Resp.json != null) return h5Resp
        }
        return appResp
    }

    private fun buildH5ProxyUrl(path: String, uid: String): String {
        val cleanUid = uid.takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }.orEmpty()
        val sep = if (path.contains("?")) "&" else "?"
        return if (cleanUid.isNotEmpty()) "$H5_PROXY_API$path${sep}pdduid=$cleanUid" else "$H5_PROXY_API$path"
    }

    private fun buildH5Cookie(token: String, uid: String): String = buildString {
        append("PDDAccessToken=").append(token)
        if (uid.isNotEmpty() && uid.all { it.isDigit() }) {
            append("; pdd_user_id=").append(uid)
        }
    }

    private fun rawRequest(
        method: String,
        fullUrl: String,
        token: String,
        etag: String,
        antiToken: String,
        body: JSONObject? = null,
        h5Cookie: String = "",
    ): Resp {
        val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15_000
            readTimeout = 20_000
            doOutput = body != null
        }
        try {
            conn.setRequestProperty("Content-Type", "application/json;charset=UTF-8")
            conn.setRequestProperty("AccessToken", token)
            if (etag.isNotEmpty()) conn.setRequestProperty("ETag", etag)
            if (h5Cookie.isNotEmpty()) {
                conn.setRequestProperty("Cookie", h5Cookie)
                conn.setRequestProperty("Referer", H5_ORDERS_URL)
                conn.setRequestProperty("Origin", "https://mobile.yangkeduo.com")
                conn.setRequestProperty("User-Agent", H5_MOBILE_UA)
            } else {
                conn.setRequestProperty("Referer", "Android")
                conn.setRequestProperty("x-pdd-info", "bold_free=&bold_product=&front=0&tz=&ccy=")
                conn.setRequestProperty("x-app-ui", "dm=light&zm=1")
                conn.setRequestProperty("User-Agent", UA)
            }
            if (antiToken.isNotEmpty()) conn.setRequestProperty("anti-token", antiToken)
            if (body != null) {
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val json = try {
                if (text.isEmpty()) null else JSONObject(text)
            } catch (_: Throwable) {
                null
            }
            return Resp(code, json, text)
        } catch (t: Throwable) {
            return Resp(-1, null, t.message ?: t.javaClass.simpleName)
        } finally {
            conn.disconnect()
        }
    }

    private fun makeAntiToken(ctx: Context, etag: String): String {
        return try {
            SecureNative.o(ctx, java.lang.Long.valueOf(System.currentTimeMillis()), etag.ifEmpty { "dummy" })
        } catch (_: Throwable) {
            ""
        }
    }

    private data class OrdersResult(val orders: List<JSONObject>?, val error: String)

    /**
     * 列出账号的全部订单。已验证 type="all" 能返回全部订单（含未发货/已发货）。
     * 不要用 type="refresh"（会返回空 orders）。
     */
    private fun fetchOrders(session: Session, etag: String, antiToken: String): OrdersResult {
        val body = JSONObject().apply {
            put("type", "all")
            put("key_word", "")
            put("pay_extend_map", JSONObject())
            put("lego_cached_template", JSONObject())
            put("enabled_dark_mode", "2")
        }
        val preferH5 = session.source.startsWith("h5", ignoreCase = true)
        val resp = request("POST", "/api/aristotle/order_list_v4", session.accessToken, etag, antiToken, body, session.uid, preferH5)
        val root = resp.json
        if (resp.code !in 200..399 || root == null) {
            return OrdersResult(null, "order_list_v4 HTTP ${resp.code} ${resp.text.take(120)}")
        }
        val arr = root.optJSONArray("orders")
            ?: return OrdersResult(null, "order_list_v4 无 orders: ${resp.text.take(120)}")
        val out = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(it) }
        }
        return OrdersResult(out, "")
    }

    private fun effectiveEtag(ctx: Context): String {
        val captured = runCatching { PickupDb.get(ctx).getConfig("pdd_etag").trim() }.getOrDefault("")
        return captured.ifEmpty { androidId(ctx) }
    }

    /**
     * 拉取单个账号的订单+物流，解析 pick_code / cabinet_info。
     * 返回 AccountFetch 与解析出的 Parcel 列表；失败时 orders 为 null，error 带原因。
     */
    private fun fetchAccount(ctx: Context, session: Session, label: String): Pair<AccountFetch, List<Parcel>> {
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val preferH5 = session.source.startsWith("h5", ignoreCase = true)
        val ordersRes = fetchOrders(session, etag, anti)
        val orders = ordersRes.orders
            ?: return AccountFetch(session.uid, label, 0, 0, 0, 0, ordersRes.error) to emptyList()

        val db = PickupDb.get(ctx)
        val now = System.currentTimeMillis()
        val parcels = ArrayList<Parcel>()
        var shipped = 0
        var trackFailed = 0
        var lastTrackError = ""
        for (o in orders) {
            val sid = o.optString("shipping_id")
            val tn = o.optString("tracking_number")
            val sn = o.optString("order_sn")
            if (sn.isEmpty() || tn.isEmpty() || sid.isEmpty() || sid == "0") continue

            val orderCompleted = o.optInt("status", -1) == 4 ||
                o.optInt("combined_order_status", -1) == 4 ||
                o.optInt("shipping_status", -1) == 2
            val orderTsMs = maxOf(
                o.optLong("receive_time", 0L).let { if (it > 1_000_000_000_000L) it else it * 1000L },
                o.optLong("shipping_time", 0L).let { if (it > 1_000_000_000_000L) it else it * 1000L },
                o.optLong("order_time", 0L).let { if (it > 1_000_000_000_000L) it else it * 1000L },
            )
            // Skip orders older than 30 days (and completed orders >3 days or manually dismissed) before extra API calls.
            if (orderTsMs > 0L && ParcelTime.isOlderThan(orderTsMs, ParcelTime.MAX_AGE_MS, now)) continue
            if (orderCompleted && orderTsMs > 0L && ParcelTime.isOlderThan(orderTsMs, ParcelTime.PICKED_RETENTION_MS, now)) continue
            if (orderCompleted && db.isDismissed("pdd:$sn", APP, tn)) continue

            shipped++
            val path = "/api/express/shipping/track?shipping_id=" + encode(sid) +
                "&tracking_number=" + encode(tn) +
                "&query_type=1&entry_source=18&order_sn=" + encode(sn) +
                "&refer_scene=1"
            val resp = request("GET", path, session.accessToken, etag, anti, null, session.uid, preferH5)
            val shipping = resp.json?.optJSONObject("shipping")
            if (resp.code !in 200..399 || shipping == null) {
                trackFailed++
                lastTrackError = "track HTTP ${resp.code} ${resp.text.take(120)}"
                continue
            }
            val latest = shipping.optJSONArray("traces")?.optJSONObject(0)
            val rawStatus = latest?.optString("statusTag")?.takeIf { it.isNotEmpty() && it != "null" }
                ?: shipping.optString("shipping_status")
            val latestInfo = latest?.optString("info").orEmpty()
            val latestTimeMs = ParcelTime.parseDateTime(latest?.optString("time"))
            val eventTs = when {
                latestTimeMs > 0L -> latestTimeMs
                orderTsMs > 0L -> orderTsMs
                else -> now
            }
            val status = when {
                rawStatus.isNotEmpty() && !rawStatus.all { it.isDigit() } -> rawStatus
                orderCompleted -> "已签收"
                latestInfo.contains("已签收") || latestInfo.contains("已取件") -> "已签收"
                latestInfo.contains("暂无物流") -> "已发货"
                else -> ""
            }
            val isPicked = status.contains("已取") || status.contains("已签收") || status.contains("签收")
            if (isPicked && ParcelTime.isOlderThan(eventTs, ParcelTime.PICKED_RETENTION_MS, now)) continue
            if (isPicked && db.isDismissed("pdd:$sn", APP, tn)) continue

            var pick = shipping.optString("pick_code").takeIf { it.isNotEmpty() && it != "null" } ?: ""
            val cabinet = shipping.optJSONObject("cabinet_info")
            var station = cabinet?.let { c ->
                listOf("cabinet_name", "name", "station_name", "title")
                    .firstNotNullOfOrNull { k ->
                        c.optString(k).takeIf { it.isNotEmpty() && it != "null" }
                    }
            } ?: ""
            // Only take station/cabinet address, never shipping.address (buyer's home delivery address).
            var address = cabinet?.optString("address")?.takeIf { it.isNotEmpty() && it != "null" }.orEmpty()
            val shelf = cabinet?.optString("shelf").orEmpty()
            var phone = shipping.optString("phone")
            val raw = shipping.toString()
            var scanCode = shipping.optJSONObject("scan_code_info")
                ?.let { it.optString("scan_code_display").ifEmpty { it.optString("scan_code") } }
                ?.takeIf { it.isNotEmpty() && it != "null" }
                ?: ""

            // Enrich with /api/express/cabinet/{order_sn}: returns station name, real pickup code
            // and scanCodeInfo even when shipping/track leaves pick_code/cabinet_info null.
            if (pick.isEmpty() || station.isEmpty()) {
                val cabResp = request("GET", "/api/express/cabinet/${encode(sn)}?enabled_dark_mode=2", session.accessToken, etag, anti, null, session.uid, preferH5)
                val cabRes = cabResp.json?.optJSONObject("result")
                if (cabResp.code in 200..399 && cabRes != null) {
                    val cabCode = cabRes.optString("code").takeIf { it.isNotEmpty() && it != "null" }.orEmpty()
                    val cabCompany = cabRes.optString("companyName").takeIf { it.isNotEmpty() && it != "null" }.orEmpty()
                    val cabAddr = cabRes.optString("address").takeIf { it.isNotEmpty() && it != "null" }.orEmpty()
                    val cabScan = cabRes.optJSONObject("scanCodeInfo")
                        ?.optString("scanCodeDisplay")
                        ?.takeIf { it.isNotEmpty() && it != "null" }
                        .orEmpty()
                    if (pick.isEmpty() && cabCode.isNotEmpty()) pick = cabCode
                    if (station.isEmpty() && cabCompany.isNotEmpty()) station = cabCompany
                    if (address.isEmpty() && cabAddr.isNotEmpty()) address = cabAddr
                    if (scanCode.isEmpty() && cabScan.isNotEmpty()) scanCode = cabScan
                    if (phone.isEmpty() || com.crola.pickup.core.PhoneTail.tail(phone).isEmpty()) {
                        val cp = cabRes.optString("contactPhone")
                        if (cp.isNotEmpty()) phone = cp
                    }
                }
            }

            parcels.add(
                Parcel(
                    key = "pdd:$sn",
                    app = APP,
                    accountUid = session.uid,
                    accountLabel = label,
                    pickupCode = pick,
                    // Outbound barcode comes from dedicated scan_code field only; never copy pickupCode.
                    barcode = scanCode,
                    codeType = if (pick.isNotEmpty()) "pickup_code" else "",
                    stationName = station,
                    stationAddress = address,
                    carrier = shipping.optString("shipping_name"),
                    trackingNo = tn,
                    phoneTail = com.crola.pickup.core.PhoneTail.tail(phone),
                    shelf = shelf,
                    status = status,
                    updatedAt = eventTs,
                    raw = raw.take(8000),
                )
            )
        }
        // Pull waiting-pickup & recent station packages across ALL bound phone numbers.
        val existingTracks = parcels.mapNotNull { it.trackingNo.takeIf(String::isNotEmpty) }.toHashSet()
        for (tp in fetchTrackboxWaiting(session, label, etag, anti) + fetchTrackboxStationPackages(db, session, label, etag, anti, now)) {
            if (tp.trackingNo.isEmpty() || existingTracks.add(tp.trackingNo)) {
                parcels.add(tp)
            }
        }
        val err = if (trackFailed > 0) "track 失败 $trackFailed 单（$lastTrackError）" else ""
        val res = AccountFetch(
            uid = session.uid,
            label = label,
            orders = orders.size,
            shipped = shipped,
            parcels = parcels.size,
            withCode = parcels.count { it.pickupCode.isNotEmpty() },
            error = err,
        )
        return res to parcels
    }

    /**
     * 安全合并写库：新结果 pick_code 为空时保留 DB 里已有的非空取件码；
     * 不删任何已有行，不覆盖其他账号。
     */
    private fun storeMerged(db: PickupDb, uid: String, label: String, list: List<Parcel>) {
        val oldList = db.parcels(uid)
        val oldByKey = oldList.associateBy { it.key }
        val oldByTrack = oldList.filter { it.trackingNo.isNotEmpty() }.associateBy { it.trackingNo }
        val merged = ArrayList<Parcel>(list.size)
        for (p in list) {
            val prev = oldByKey[p.key] ?: p.trackingNo.takeIf { it.isNotEmpty() }?.let { oldByTrack[it] }
            if (prev == null) {
                merged.add(p)
                continue
            }
            val keepCode = p.pickupCode.isEmpty() && prev.pickupCode.isNotEmpty()
            merged.add(
                p.copy(
                    accountLabel = label.ifEmpty { prev.accountLabel },
                    pickupCode = if (keepCode) prev.pickupCode else p.pickupCode,
                    barcode = if (keepCode) prev.barcode else p.barcode,
                    codeType = if (keepCode) prev.codeType else p.codeType,
                    stationName = p.stationName.ifEmpty { prev.stationName },
                    stationAddress = p.stationAddress.ifEmpty { prev.stationAddress },
                    shelf = p.shelf.ifEmpty { prev.shelf },
                    phoneTail = p.phoneTail.ifEmpty { prev.phoneTail },
                )
            )
        }
        db.upsertParcels(merged)
    }

    /** 单账号拉取并写库（保留给外部/手动 token 调用）。 */
    fun fetchAndStore(ctx: Context, session: Session): List<Parcel> {
        val label = session.uid.take(8)
        val (res, list) = fetchAccount(ctx, session, label)
        val db = PickupDb.get(ctx)
        if (list.isNotEmpty()) storeMerged(db, session.uid, label, list)
        if (res.error.isEmpty() || list.isNotEmpty()) {
            db.upsertAccount(APP, session.uid, "", "", System.currentTimeMillis())
        }
        return list
    }

    /**
     * Automatically fetches PDD's global station outbound identity barcode (Code 128, `dd...`,
     * TTL ~10 min) via POST /api/express_trackbox/generate_identification_code using the user's
     * stored PDD AccessToken (works with both H5 login token and App token).
     */
    fun fetchIdentityCode(ctx: Context): IdentityCodeResult {
        val db = PickupDb.get(ctx)
        val creds = db.credentials(APP).filter { it.token.isNotEmpty() }
        val fallbackTok = db.getConfig("pdd_access_token").trim()
        val tokens = ArrayList<Pair<String, String>>()
        for (c in creds) tokens.add(c.uid to c.token)
        if (tokens.isEmpty() && fallbackTok.isNotEmpty()) tokens.add("" to fallbackTok)
        if (tokens.isEmpty()) {
            return IdentityCodeResult(ok = false, error = "请先在「我的 → 拼多多登录」完成登录")
        }
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val body = JSONObject().put("entry_source", "APP")
        var lastErr = "获取失败"
        for ((_, tok) in tokens) {
            val resp = request("POST", "/api/express_trackbox/generate_identification_code", tok, etag, anti, body)
            val root = resp.json
            val ok = resp.code in 200..399 && root?.optBoolean("success", false) == true
            val result = root?.optJSONObject("result")
            val code = result?.optString("identification_code").orEmpty().trim()
            if (ok && code.isNotEmpty()) {
                val expireMills = result?.optLong("expire_mills", 600_000L)?.coerceAtLeast(60_000L) ?: 600_000L
                val expireAt = System.currentTimeMillis() + expireMills
                val mobileDesc = result?.optJSONObject("mobile_info")?.optString("mobile_info_desc").orEmpty()
                db.setConfig("pdd_identity_code", code)
                db.setConfig("pdd_identity_expire_at", expireAt.toString())
                IngestHandler.notifyDataChanged(ctx)
                return IdentityCodeResult(
                    ok = true,
                    code = code,
                    expireAtMs = expireAt,
                    mobileDesc = mobileDesc,
                )
            }
            val errMsg = root?.optString("error_msg").orEmpty().ifEmpty {
                "HTTP ${resp.code} ${resp.text.take(80)}"
            }
            lastErr = errMsg
        }
        return IdentityCodeResult(ok = false, error = lastErr)
    }

    /** Pulls currently waiting-pickup packages from PDD's trackbox cabinet summary endpoint. */
    private fun fetchTrackboxWaiting(session: Session, label: String, etag: String, anti: String): List<Parcel> {
        val out = ArrayList<Parcel>()
        try {
            val resp = request(
                "POST",
                "/api/express_trackbox/list/cabinet/package",
                session.accessToken,
                etag,
                anti,
                JSONObject().put("entry_source", 1),
                session.uid,
                session.source.startsWith("h5", ignoreCase = true),
            )
            val combineList = resp.json?.optJSONObject("result")?.optJSONArray("combine_list") ?: return out
            val now = System.currentTimeMillis()
            for (i in 0 until combineList.length()) {
                val group = combineList.optJSONObject(i) ?: continue
                val station = group.optString("company_name")
                val address = group.optString("address")
                val tracks = group.optJSONArray("combine_track_list") ?: continue
                for (j in 0 until tracks.length()) {
                    val item = tracks.optJSONObject(j) ?: continue
                    val rawPick = item.optString("pick_code").trim()
                    val code = rawPick.removePrefix("取件码").trim(' ', ':', '：')
                    val tn = item.optString("tracking_number").trim()
                    val sn = item.optString("order_sn").trim()
                    // Only treat entries that actually carry a waiting pickup code as waiting-pickup.
                    if (code.isEmpty()) continue
                    val itemStatusDesc = item.optString("status_desc").ifEmpty { item.optString("status_text") }.trim()
                    val resolvedStatus = if (itemStatusDesc.isNotEmpty() && !itemStatusDesc.all { it.isDigit() }) {
                        itemStatusDesc
                    } else {
                        "待取件"
                    }
                    val key = if (sn.isNotEmpty()) "pdd:$sn" else "pdd:tb:$tn:$code"
                    out.add(
                        Parcel(
                            key = key,
                            app = APP,
                            accountUid = session.uid,
                            accountLabel = label,
                            pickupCode = code,
                            barcode = "",
                            codeType = "pickup_code",
                            stationName = station,
                            stationAddress = address,
                            carrier = item.optString("shipping_name"),
                            trackingNo = tn,
                            phoneTail = "",
                            shelf = "",
                            status = resolvedStatus,
                            updatedAt = now,
                            raw = item.toString().take(3000),
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w("PddStandalone", "trackbox waiting fetch failed: ${t.message}")
        }
        return out
    }

    /**
     * Pulls station packages associated with ALL bound phone numbers (including non-PDD parcels
     * delivered to Duoduo Stations under bound family/secondary numbers).
     */
    private fun fetchTrackboxStationPackages(
        db: PickupDb,
        session: Session,
        label: String,
        etag: String,
        anti: String,
        now: Long,
    ): List<Parcel> {
        val out = ArrayList<Parcel>()
        try {
            val resp = request(
                "POST",
                "/api/express_trackbox/station/package",
                session.accessToken,
                etag,
                anti,
                JSONObject().put("entry_source", "APP").put("page", 1).put("size", 20),
                session.uid,
                session.source.startsWith("h5", ignoreCase = true),
            )
            val result = resp.json?.optJSONObject("result") ?: return out
            // 1. Waiting-pickup packages (if returned under package_list / waiting_list / combine_list)
            val waitingArr = result.optJSONArray("package_list") ?: result.optJSONArray("waiting_list")
            if (waitingArr != null) {
                for (i in 0 until waitingArr.length()) {
                    val item = waitingArr.optJSONObject(i) ?: continue
                    val rawPick = item.optString("pick_code").ifEmpty { item.optString("code") }.trim()
                    val code = rawPick.removePrefix("取件码").trim(' ', ':', '：')
                    val tn = item.optString("tracking_number").trim()
                    if (code.isEmpty() && tn.isEmpty()) continue
                    val ts = ParcelTime.parseDateTime(item.optString("operate_time")).takeIf { it > 0L } ?: now
                    val key = if (tn.isNotEmpty()) "pdd:st:$tn" else "pdd:st:$code"
                    out.add(
                        Parcel(
                            key = key,
                            app = APP,
                            accountUid = session.uid,
                            accountLabel = label,
                            pickupCode = code,
                            barcode = "",
                            codeType = if (code.isNotEmpty()) "pickup_code" else "",
                            stationName = item.optString("address").ifEmpty { item.optString("company_name") },
                            stationAddress = "",
                            carrier = item.optString("shipping_name"),
                            trackingNo = tn,
                            phoneTail = "",
                            shelf = "",
                            status = if (code.isNotEmpty()) "待取件" else "运输中",
                            updatedAt = ts,
                            raw = item.toString().take(3000),
                        )
                    )
                }
            }
            // 2. Recently picked-up station packages across bound phones (only within 3-day retention & not dismissed)
            val outArr = result.optJSONArray("package_out_list")
            if (outArr != null) {
                for (i in 0 until outArr.length()) {
                    val item = outArr.optJSONObject(i) ?: continue
                    val tn = item.optString("tracking_number").trim()
                    if (tn.isEmpty()) continue
                    val ts = ParcelTime.parseDateTime(item.optString("operate_time"))
                    if (ts > 0L && ParcelTime.isOlderThan(ts, ParcelTime.PICKED_RETENTION_MS, now)) continue
                    val key = "pdd:st:$tn"
                    if (db.isDismissed(key, APP, tn)) continue
                    out.add(
                        Parcel(
                            key = key,
                            app = APP,
                            accountUid = session.uid,
                            accountLabel = label,
                            pickupCode = "",
                            barcode = "",
                            codeType = "",
                            stationName = item.optString("address"),
                            stationAddress = "",
                            carrier = item.optString("shipping_name"),
                            trackingNo = tn,
                            phoneTail = "",
                            shelf = "",
                            status = "已取件",
                            updatedAt = if (ts > 0L) ts else now,
                            raw = item.toString().take(3000),
                        )
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w("PddStandalone", "station/package fetch failed: ${t.message}")
        }
        return out
    }

    // ── Bound pickup phone management (official PDD /api/apoc/* & /api/francis/* endpoints) ──

    private fun primaryToken(ctx: Context): String {
        val db = PickupDb.get(ctx)
        val fromCred = db.credentials(APP).firstOrNull { it.token.isNotEmpty() }?.token.orEmpty()
        return fromCred.ifEmpty { db.getConfig("pdd_access_token").trim() }
    }

    /** Lists all phone numbers currently bound to the user's PDD pickup box (max 8). */
    fun fetchBoundMobiles(ctx: Context): BoundMobileListResult {
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return BoundMobileListResult(false, error = "请先登录拼多多账号")
        val etag = androidId(ctx)
        val anti = makeAntiToken(ctx, etag)
        val resp = request("POST", "/api/apoc/express/detail", tok, etag, anti, JSONObject())
        val root = resp.json
        if (resp.code !in 200..399 || root == null || !root.optBoolean("success", false)) {
            val err = root?.optString("error_msg").orEmpty().ifEmpty { "HTTP ${resp.code}" }
            return BoundMobileListResult(false, error = err)
        }
        val arr = root.optJSONArray("new_binding_list")
        val list = ArrayList<BoundMobile>(arr?.length() ?: 0)
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("mobile_id").trim()
                val mock = o.optString("mock_mobile").ifEmpty { o.optString("fuzzy_mobile") }.trim()
                if (id.isEmpty() && mock.isEmpty()) continue
                list.add(
                    BoundMobile(
                        mobileId = id,
                        mobileIdScene = o.optInt("mobile_id_scene", 1),
                        maskedPhone = mock,
                        alias = o.optString("alias").takeIf { it != "null" }.orEmpty().trim(),
                        commonlyUsed = o.optBoolean("commonly_used", false),
                    )
                )
            }
        }
        return BoundMobileListResult(true, list = list)
    }

    /** Sends a 6-digit SMS verification code to bind a new phone number for pickup lookup. */
    fun sendBindMobileSms(ctx: Context, phone: String): SmsSendResult {
        val digits = phone.filter { it.isDigit() }
        if (digits.length != 11) return SmsSendResult(false, error = "请输入 11 位手机号")
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return SmsSendResult(false, error = "请先登录拼多多账号")
        val etag = androidId(ctx)
        val anti = makeAntiToken(ctx, etag)
        val body = JSONObject().apply {
            put("mobile", digits)
            put("mobile_type", 1)
            put("digits", 6)
            put("scene", "1000123")
        }
        val resp = request("POST", "/api/francis/mobile/code/auth/query", tok, etag, anti, body)
        val root = resp.json
        val ok = resp.code in 200..399 && root?.optBoolean("result", false) == true
        val mobileId = root?.optString("mobile_id").orEmpty()
        return if (ok && mobileId.isNotEmpty()) {
            SmsSendResult(true, mobileId = mobileId)
        } else {
            SmsSendResult(false, error = root?.optString("error_msg").orEmpty().ifEmpty { "发送失败（HTTP ${resp.code}）" })
        }
    }

    /** Verifies SMS code, binds the phone number (with optional alias), and triggers station sync. */
    fun verifyAndBindMobile(ctx: Context, mobileId: String, smsCode: String, alias: String = ""): SimpleResult {
        val code = smsCode.filter { it.isDigit() }
        if (mobileId.isBlank()) return SimpleResult(false, "请先获取验证码")
        if (code.length < 4) return SimpleResult(false, "请输入完整验证码")
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return SimpleResult(false, "请先登录拼多多账号")
        val etag = androidId(ctx)
        val anti = makeAntiToken(ctx, etag)
        val verifyBody = JSONObject().apply {
            put("mobile_id", mobileId)
            put("code", code)
            put("scene", "1000123")
        }
        val vResp = request("POST", "/api/francis/mobile/code/auth/verify", tok, etag, anti, verifyBody)
        val vRoot = vResp.json
        val sessionId = vRoot?.optString("session_id").orEmpty()
        if (vResp.code !in 200..399 || vRoot?.optBoolean("result", false) != true || sessionId.isEmpty()) {
            return SimpleResult(false, vRoot?.optString("error_msg").orEmpty().ifEmpty { "验证码校验失败" })
        }
        val bindBody = JSONObject().apply {
            put("session_id", sessionId)
            if (alias.trim().isNotEmpty()) put("alias", alias.trim().take(5))
            put("verify_scene", "1000123")
            put("protocol_code", "QJXXJSFWTK1_1")
            put("entry_source", "APP")
        }
        val bResp = request("POST", "/api/apoc/binding/mobile/dsd/new/express/mobile", tok, etag, anti, bindBody)
        val bRoot = bResp.json
        if (bResp.code !in 200..399 || bRoot?.optBoolean("success", false) != true) {
            return SimpleResult(false, bRoot?.optString("error_msg").orEmpty().ifEmpty { "绑定失败（HTTP ${bResp.code}）" })
        }
        // Trigger server-side station package linking for the newly bound mobile.
        runCatching {
            request("POST", "/api/express_trackbox/bind/mobile/station/package", tok, etag, anti, JSONObject())
        }
        return SimpleResult(true, "绑定成功")
    }

    /** Updates the remark/alias (up to 5 chars) of a bound PDD pickup mobile. */
    fun updateBoundMobileAlias(ctx: Context, mobileId: String, scene: Int, alias: String): SimpleResult {
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return SimpleResult(false, "请先登录拼多多账号")
        val etag = androidId(ctx)
        val anti = makeAntiToken(ctx, etag)
        val body = JSONObject().apply {
            put("mobile_id", mobileId)
            put("alias", alias.trim().take(5))
            put("anti_content", anti)
            put("mobile_id_scene", scene)
        }
        val resp = request("POST", "/api/apoc/express/mobile/alias", tok, etag, anti, body)
        val root = resp.json
        val ok = resp.code in 200..399 && root?.optBoolean("success", false) == true
        return if (ok) SimpleResult(true, "备注已更新")
        else SimpleResult(false, root?.optString("error_msg").orEmpty().ifEmpty { "备注修改失败" })
    }

    /** Marks a bound mobile as the commonly-used primary mobile for outbound identity code & pickup. */
    fun setCommonUsedMobile(ctx: Context, mobileId: String, scene: Int): SimpleResult {
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return SimpleResult(false, "请先登录拼多多账号")
        val etag = androidId(ctx)
        val anti = makeAntiToken(ctx, etag)
        val body = JSONObject().apply {
            put("mobile_id_scene", scene)
            put("mobile_id", mobileId)
        }
        val resp = request("POST", "/api/apoc/binding/mobile/dsd/commonly/used", tok, etag, anti, body)
        val root = resp.json
        val ok = resp.code in 200..399 && root?.optBoolean("success", false) == true
        return if (ok) SimpleResult(true, "已设为常用号码")
        else SimpleResult(false, root?.optString("error_msg").orEmpty().ifEmpty { "设置失败" })
    }

    /** Unbinds a mobile from the user's PDD pickup box. */
    fun unbindMobile(ctx: Context, mobileId: String, scene: Int): SimpleResult {
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return SimpleResult(false, "请先登录拼多多账号")
        val etag = androidId(ctx)
        val anti = makeAntiToken(ctx, etag)
        val body = JSONObject().apply {
            put("mobile", mobileId)
            put("box_popup_service", "express_assistant")
            put("anti_content", anti)
            put("mobile_id_scene", scene)
        }
        val resp = request("POST", "/api/lobit/express/mobile/unbind", tok, etag, anti, body)
        val root = resp.json
        val ok = resp.code in 200..399 && root?.optBoolean("success", false) == true
        return if (ok) SimpleResult(true, "该手机号已解绑")
        else SimpleResult(false, root?.optString("error_msg").orEmpty().ifEmpty { "解绑失败" })
    }

    /**
     * 遍历 credentials("pdd") 的所有账号，逐个拉取并写库。
     * 单账号失败只记录在 AccountFetch.error，不影响其他账号。
     */
    fun fetchAndStoreAll(ctx: Context): List<AccountFetch> {
        // Refresh PDD global outbound identity code alongside parcel sync.
        runCatching { fetchIdentityCode(ctx) }
        val db = PickupDb.get(ctx)
        val creds = db.credentials(APP).toMutableList()
        if (creds.isEmpty()) {
            val hookTok = db.getConfig("pdd_access_token").trim()
            if (hookTok.isNotEmpty()) {
                val fallbackUid = db.accounts().firstOrNull { it.app == APP && it.uid.isNotEmpty() }?.uid ?: "hook_default"
                creds.add(
                    com.crola.pickup.store.CredentialRow(
                        app = APP,
                        uid = fallbackUid,
                        token = hookTok,
                        kind = "pdd_hook_token",
                        updatedAt = System.currentTimeMillis(),
                        label = "拼多多 Hook",
                    )
                )
            }
        }
        val out = ArrayList<AccountFetch>(creds.size)
        for (c in creds) {
            val label = c.label.ifEmpty { c.uid.take(8) }
            if (c.token.isEmpty()) {
                out.add(AccountFetch(c.uid, label, 0, 0, 0, 0, "token 为空"))
                continue
            }
            try {
                val session = Session(c.token, c.uid, "", c.kind)
                val (res, list) = fetchAccount(ctx, session, label)
                if (list.isNotEmpty()) storeMerged(db, c.uid, label, list)
                if (res.error.isEmpty() || list.isNotEmpty()) {
                    db.upsertAccount(APP, c.uid, c.label, "", System.currentTimeMillis())
                }
                out.add(res)
            } catch (t: Throwable) {
                out.add(
                    AccountFetch(
                        c.uid, label, 0, 0, 0, 0,
                        "异常 ${t.javaClass.simpleName}: ${t.message}",
                    )
                )
            }
        }
        return out
    }

    /** 手动导入单个 token（无 PDD App 时的兜底）。 */
    fun importToken(ctx: Context, token: String, uid: String, label: String = ""): Boolean {
        val t = token.trim()
        val u = uid.trim()
        if (t.isEmpty() || u.isEmpty()) return false
        val db = PickupDb.get(ctx)
        db.upsertCredential(APP, u, t, "manual", System.currentTimeMillis())
        if (label.isNotBlank()) {
            db.upsertAccount(APP, u, label.trim(), "", System.currentTimeMillis())
        }
        return true
    }

    /** H5 登录成功后的会话入库（kind=h5），供账号列表展示与直连拉取。 */
    fun saveH5Session(ctx: Context, s: Session): Boolean {
        if (s.accessToken.isBlank()) return false
        val effUid = s.uid.trim().ifEmpty { "h5_" + sha1Short(s.accessToken) }
        val now = System.currentTimeMillis()
        val db = PickupDb.get(ctx)
        db.upsertCredential(APP, effUid, s.accessToken, "h5", now)
        db.upsertAccount(APP, effUid, "", "", now)
        IngestHandler.notifyDataChanged(ctx)
        return true
    }

    /** 手动导入 pinUserFile 的 JSON：{"access_token":"...","uid":"...","uin":"..."}。 */
    fun importPinUserJson(ctx: Context, json: String): Boolean {
        return try {
            val o = JSONObject(json.trim())
            importToken(ctx, o.optString("access_token"), o.optString("uid"))
        } catch (_: Throwable) {
            false
        }
    }
}
