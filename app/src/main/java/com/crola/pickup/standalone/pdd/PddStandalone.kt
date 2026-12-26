package com.crola.pickup.standalone.pdd

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.crola.pickup.core.JsonScan
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.core.PddFacts
import com.crola.pickup.hook.DeviceProfile
import com.crola.pickup.model.Parcel
import com.crola.pickup.standalone.WebProfiles
import com.crola.pickup.standalone.h5.H5ResponseBridge
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.ParcelTime
import com.crola.pickup.store.PickupDb
import com.xunmeng.pinduoduo.secure.SecureNative
import org.json.JSONArray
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

    /**
     * Same Chrome build, reported as an Android tablet. Chrome on Android tablets omits the
     * "Mobile" token from the UA — that token is the standard signal an H5 page uses to pick
     * the phone flow, so dropping it is what makes mobile.yangkeduo.com treat this WebView as
     * a pad and (per the user's report) open a session that coexists with the phone app login.
     *
     * 机型名与 Android 版本都从 [DeviceProfile] 取：版本沿用真机 Build.VERSION.RELEASE，
     * 与 PDD App 进程里被改写的 Build 字段保持同一台设备，不会出现「UA 说 Android 14、真机是 15」。
     */
    val H5_TABLET_UA: String =
        "Mozilla/5.0 (Linux; Android ${DeviceProfile.androidRelease()}; ${DeviceProfile.MODEL}) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    /** 与 UA 里 Chrome/124.0.0.0 对应的完整版本号（Client Hints 用）。 */
    private const val H5_CHROME_FULL_VERSION = "124.0.6367.82"

    /**
     * 平板指纹 JS：在页面脚本之前执行，把 navigator / screen / devicePixelRatio 覆盖成
     * Pixel Tablet 的值（2560x1600 @2x = 800x1280 CSS px），让 PDD 前端算出来的 _nano_fp
     * 与 UA / Client Hints 落在同一类设备上。
     *
     * 故意不覆盖 window.innerWidth / innerHeight —— 那两个由 WebView 真实宽度决定，硬改会让
     * 布局与真实视口脱节；screen.* 比 innerWidth 大在平板的分屏 / 小窗场景下同样成立。
     */
    private const val H5_TABLET_FP_JS = """(function(){
  try {
    var def = function (o, p, g) {
      try { Object.defineProperty(o, p, { get: g, configurable: true, enumerable: true }); } catch (e) {}
    };
    var N = Navigator.prototype;
    def(N, 'platform', function () { return 'Linux armv8l'; });
    def(N, 'maxTouchPoints', function () { return 5; });
    def(N, 'hardwareConcurrency', function () { return 8; });
    def(N, 'deviceMemory', function () { return 8; });
    def(N, 'webdriver', function () { return false; });
    var S = Screen.prototype;
    def(S, 'width', function () { return 800; });
    def(S, 'height', function () { return 1280; });
    def(S, 'availWidth', function () { return 800; });
    def(S, 'availHeight', function () { return 1280; });
    def(S, 'colorDepth', function () { return 24; });
    def(S, 'pixelDepth', function () { return 24; });
    def(window, 'devicePixelRatio', function () { return 2; });
    try {
      if (navigator.userAgentData) {
        def(navigator.userAgentData, 'mobile', function () { return false; });
        def(navigator.userAgentData, 'platform', function () { return 'Android'; });
      }
    } catch (e) {}
  } catch (e) {}
})();"""

    /** Flip to false to fall back to the pre-tablet phone identity for the whole H5 layer. */
    private const val H5_TABLET_SPOOF = true

    /**
     * Identity the H5 layer presents to mobile.yangkeduo.com: the login WebView and the H5
     * proxy API requests. The App API identity ([UA], [PddSigner]) is a different,
     * Pinduoduo-native identity and is deliberately left untouched.
     */
    private val H5_BROWSER_UA: String = if (H5_TABLET_SPOOF) H5_TABLET_UA else H5_MOBILE_UA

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
     * Cookie store the PDD H5 login page lives in: the dedicated "parceldock_pdd" WebView profile
     * when the device WebView supports multiple profiles, otherwise the shared store (the old
     * behaviour). Reads and writes must use the same store, so callers that bound a WebView pass
     * the manager they got from [WebProfiles.bind].
     */
    fun h5CookieManager(): CookieManager =
        WebProfiles.cookieManager(WebProfiles.PDD) ?: CookieManager.getInstance()

    /**
     * 从当前 WebView 的 Cookie 读 PDD H5 会话（扫描全部 yangkeduo/pinduoduo 域）。
     */
    fun readH5Session(cm: CookieManager = h5CookieManager()): Session? {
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
     *  - 以平板浏览器标识打开页面（[H5_TABLET_UA]），让 mobile.yangkeduo.com 按平板发会话，
     *    从而与手机 App 的登录并行而不是互相顶号；
     *  - 同页再叠 Client Hints 元数据与 documentStart 指纹 JS（navigator / screen / devicePixelRatio），
     *    让 UA、Sec-CH-UA-* 与 JS 读到的屏幕参数三者说的是同一台平板；
     *  - Cookie 走 [cm]（多 profile 支持时是 "parceldock_pdd" 独立 cookie 库）；
     *  - 指定 `?from=personal.html` 回跳目标并配置完整 WebChromeClient / MixedContent；
     *  - 同时挂载只读 XHR/fetch 监听，即使验证码通过后前端未跳转也能第一时间捕获登录凭证。
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun setupH5Login(
        web: WebView,
        cm: CookieManager = h5CookieManager(),
        onSession: (Session?) -> Unit,
    ) {
        cm.setAcceptCookie(true)
        // A profile cookie manager is not required to honour the per-WebView third-party flag;
        // the PDD cookies are first-party for mobile.yangkeduo.com either way.
        runCatching { cm.setAcceptThirdPartyCookies(web, true) }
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
            // Tablet identity: same wide-viewport flags a pad WebView uses, plus the pad UA.
            userAgentString = H5_BROWSER_UA
        }
        // 深一层平板伪装：Client Hints（Sec-CH-UA-Mobile: ?0）与 UA 对齐 + 页面脚本前的指纹 JS。
        // 两者都按 WebView 能力探测，老 WebView 不支持就静默跳过，不影响登录流程。
        var documentStartJs = false
        if (H5_TABLET_SPOOF) {
            applyTabletClientHints(web)
            documentStartJs = applyTabletFingerprint(web)
            Log.i("PddH5Login", "tablet spoof: ua=1 hints=1 docStartJs=$documentStartJs")
        }
        H5ResponseBridge.attach(web, onJsonResponse = { _, body ->
            val fromJson = parseH5SessionFromJson(body)
            if (fromJson != null) {
                web.post { onSession(fromJson) }
            } else {
                cm.flush()
                readH5Session(cm)?.let { s -> web.post { onSession(s) } }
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
                val s = readH5Session(cm)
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
                    readH5Session(cm)?.let { onSession(it) }
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                // 老 WebView 没有 DOCUMENT_START_SCRIPT：退回到页面刚开始加载时补注一次。
                // defineProperty 可重复调用，重复注入不会报错。
                if (H5_TABLET_SPOOF && !documentStartJs) {
                    runCatching { view?.evaluateJavascript(H5_TABLET_FP_JS, null) }
                }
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
                onSession(readH5Session(cm))
            }
        }
        web.loadUrl(H5_LOGIN_URL)
    }

    /**
     * Client Hints（Sec-CH-UA-Mobile / Platform / Platform-Version / Model / Architecture）与平板 UA 对齐。
     * 只设 UA 字符串的话，Chrome 仍会在请求头里发 `Sec-CH-UA-Mobile: ?1`（手机），与 UA 自相矛盾 ——
     * 这本身就是一条现成的「UA 被改过」的检测信号。WebView 不支持 USER_AGENT_METADATA 时直接跳过。
     */
    private fun applyTabletClientHints(web: WebView) {
        val supported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)
        }.getOrDefault(false)
        if (!supported) return
        try {
            val brands = listOf(
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Google Chrome")
                    .setMajorVersion("124")
                    .setFullVersion(H5_CHROME_FULL_VERSION)
                    .build(),
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Chromium")
                    .setMajorVersion("124")
                    .setFullVersion(H5_CHROME_FULL_VERSION)
                    .build(),
                UserAgentMetadata.BrandVersion.Builder()
                    .setBrand("Not-A.Brand")
                    .setMajorVersion("99")
                    .setFullVersion("99.0.0.0")
                    .build(),
            )
            val meta = UserAgentMetadata.Builder()
                .setBrandVersionList(brands)
                .setFullVersion(H5_CHROME_FULL_VERSION)
                .setPlatform("Android")
                .setPlatformVersion(DeviceProfile.androidRelease() + ".0.0")
                .setArchitecture("arm")
                .setModel(DeviceProfile.MODEL)
                .setMobile(false)
                .setBitness(64)
                .setWow64(false)
                .build()
            WebSettingsCompat.setUserAgentMetadata(web.settings, meta)
        } catch (t: Throwable) {
            Log.w("PddH5Login", "ua metadata skipped: ${t.javaClass.simpleName}")
        }
    }

    /**
     * 挂上 [H5_TABLET_FP_JS]：支持 DOCUMENT_START_SCRIPT 时用 documentStart 注入（页面脚本之前执行）；
     * 返回 false 表示没挂上，调用方在 onPageStarted 里用 evaluateJavascript 兜底。
     */
    private fun applyTabletFingerprint(web: WebView): Boolean {
        val supported = runCatching {
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        }.getOrDefault(false)
        if (!supported) return false
        return try {
            WebViewCompat.addDocumentStartJavaScript(web, H5_TABLET_FP_JS, setOf("*"))
            true
        } catch (t: Throwable) {
            Log.w("PddH5Login", "documentStart js skipped: ${t.javaClass.simpleName}")
            false
        }
    }

    private fun sha1Short(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until minOf(6, d.size)) sb.append(String.format(Locale.ROOT, "%02x", d[i]))
        return sb.toString()
    }

    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8")

    private data class Resp(val code: Int, val json: JSONObject?, val text: String)

    /** Real PDD App headers captured via LSPosed Hook so API calls reuse the exact App session. */
    internal data class AppHeaderEnv(
        val ua: String = "",
        val xPddInfo: String = "",
        val xAppUi: String = "",
        val lat: String = "",
        val cookie: String = "",
        val extra: Map<String, String> = emptyMap(),
    )

    private val EXCLUDED_EXTRA_HEADERS = setOf(
        "cookie", "accesstoken", "etag", "lat", "anti-token", "x-p-t", "x-p1",
        "user-agent", "x-pdd-info", "x-app-ui", "content-type", "referer", "host",
        "accept-encoding", "content-length", "p-proc", "p-proc-time", "x-b3-ptracer", "x-yak-llt",
    )

    internal fun isUsableAppUa(ua: String): Boolean {
        val t = ua.trim()
        if (t.isEmpty() || t.equals("android/okhttp", ignoreCase = true)) return false
        return t.contains("Pinduoduo", true) || t.contains("phh_android", true) || t.contains("Mozilla", true)
    }

    internal fun sanitizeExtraHeaders(rawJson: String): Map<String, String> {
        val extraMap = LinkedHashMap<String, String>()
        val trimmed = rawJson.trim()
        if (!trimmed.startsWith("{")) return extraMap
        runCatching {
            val o = JSONObject(trimmed)
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val low = k.lowercase(Locale.ROOT)
                if (low in EXCLUDED_EXTRA_HEADERS) continue
                val v = o.optString(k).trim()
                if (v.isNotEmpty() && v.all { it.code in 0x20..0x7E }) extraMap[k] = v
            }
        }
        return extraMap
    }

    private fun loadAppHeaderEnv(ctx: Context): AppHeaderEnv = runCatching {
        val db = PickupDb.get(ctx)
        val rawUa = db.getConfig("pdd_ua").trim()
        AppHeaderEnv(
            ua = if (isUsableAppUa(rawUa)) rawUa else "",
            xPddInfo = db.getConfig("pdd_x_pdd_info").trim(),
            xAppUi = db.getConfig("pdd_x_app_ui").trim(),
            lat = db.getConfig("pdd_lat").trim(),
            cookie = db.getConfig("pdd_cookie").trim(),
            extra = sanitizeExtraHeaders(db.getConfig("pdd_headers")),
        )
    }.getOrDefault(AppHeaderEnv())

    internal fun isHookAppKind(kind: String): Boolean =
        kind.equals("pdd_access_token", ignoreCase = true) ||
            kind.equals("pdd_hook_token", ignoreCase = true)

    /** Snapshot of Hook-captured PDD session environment (non-secret status flags for UI). */
    data class HookEnvStatus(
        val hasHookToken: Boolean,
        val hasEtag: Boolean,
        val hasHeaders: Boolean,
        val hasDeviceId: Boolean,
        val activeHookAccountCount: Int,
    )

    fun hookEnvStatus(ctx: Context): HookEnvStatus {
        val db = PickupDb.get(ctx)
        val creds = db.credentials(APP)
        val hookCreds = creds.count { it.token.isNotEmpty() && isHookAppKind(it.kind) }
        return HookEnvStatus(
            hasHookToken = hookCreds > 0 || db.getConfig("pdd_access_token").isNotBlank(),
            hasEtag = db.getConfig("pdd_etag").isNotBlank(),
            hasHeaders = db.getConfig("pdd_ua").isNotBlank() || db.getConfig("pdd_x_pdd_info").isNotBlank(),
            hasDeviceId = db.getConfig("pdd_device_id").isNotBlank(),
            activeHookAccountCount = hookCreds,
        )
    }

    private fun request(
        method: String,
        path: String,
        token: String,
        etag: String,
        antiToken: String,
        body: JSONObject? = null,
        uid: String = "",
        preferH5Proxy: Boolean = false,
        appEnv: AppHeaderEnv = AppHeaderEnv(),
        ctx: Context? = null,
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
        var appResp = rawRequest(
            method = method,
            fullUrl = API + path,
            token = token,
            etag = etag,
            antiToken = antiToken,
            body = body,
            h5Cookie = "",
            appEnv = appEnv,
        )
        fun isCleanOk(r: Resp): Boolean =
            r.code in 200..299 && r.json != null && r.json.optInt("error_code", 0) == 0

        // If captured App headers (e.g. stale/polluted headers) caused rejection, retry once with clean minimal App headers.
        if (!isCleanOk(appResp) && appEnv != AppHeaderEnv()) {
            Log.i(
                "PddStandalone",
                "retrying ${path.substringBefore('?')} with minimal headers (prev http=${appResp.code} err=${appResp.json?.optInt("error_code", 0)})",
            )
            val cleanResp = rawRequest(
                method = method,
                fullUrl = API + path,
                token = token,
                etag = etag,
                antiToken = antiToken,
                body = body,
                h5Cookie = "",
                appEnv = AppHeaderEnv(),
            )
            if (isCleanOk(cleanResp) || appResp.code !in 200..299) {
                appResp = cleanResp
            }
        }
        // If a POST still hit risk/signature rejection, retry once with full PddSigner (x-p1 + x-p-t).
        val errCode = appResp.json?.optInt("error_code", 0) ?: 0
        if (!isCleanOk(appResp) && method == "POST" && body != null && ctx != null &&
            (appResp.code == 403 || appResp.code == 424 || errCode in setOf(40001, 54001, 54011))
        ) {
            val signed = runCatching {
                PddSigner.sign(ctx, path, body.toString().toByteArray(Charsets.UTF_8), etag)
            }.getOrNull()
            if (signed != null && signed.xp1.isNotEmpty()) {
                val signedEnv = appEnv.copy(
                    extra = appEnv.extra + mapOf("x-p1" to signed.xp1, "x-p-t" to signed.xpt),
                )
                val signedResp = rawRequest(
                    method = method,
                    fullUrl = API + path,
                    token = token,
                    etag = etag,
                    antiToken = signed.antiToken.ifEmpty { antiToken },
                    body = body,
                    h5Cookie = "",
                    appEnv = signedEnv,
                )
                if (isCleanOk(signedResp)) appResp = signedResp
            }
        }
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
        appEnv: AppHeaderEnv = AppHeaderEnv(),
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
                conn.setRequestProperty("User-Agent", H5_BROWSER_UA)
            } else {
                conn.setRequestProperty("Referer", "Android")
                conn.setRequestProperty(
                    "x-pdd-info",
                    appEnv.xPddInfo.ifEmpty { "bold_free=&bold_product=&front=0&tz=&ccy=" },
                )
                conn.setRequestProperty(
                    "x-app-ui",
                    appEnv.xAppUi.ifEmpty { "dm=light&zm=1" },
                )
                conn.setRequestProperty("User-Agent", appEnv.ua.ifEmpty { UA })
                if (appEnv.lat.isNotEmpty()) conn.setRequestProperty("lat", appEnv.lat)
                if (appEnv.cookie.isNotEmpty()) conn.setRequestProperty("Cookie", appEnv.cookie)
                for ((k, v) in appEnv.extra) {
                    conn.setRequestProperty(k, v)
                }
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

    internal data class OrderEntry(
        val json: JSONObject,
        val fromUnreceived: Boolean = false,
        val purchase: com.crola.pickup.model.Purchase = com.crola.pickup.model.Purchase.from(json),
    )

    internal data class ExtractedOrders(
        val orders: List<OrderEntry>,
        val legoParcels: List<Parcel>,
    )

    internal data class OrderShippingMeta(
        val shippingId: String,
        val trackingNo: String,
        val expressHintMsg: String,
        val hintCarrier: String,
        val hintStatus: String,
        val hintPickupCode: String,
    )

    private val URL_SHIPPING_ID_RE = Regex("""(?:shipping_id|ershipping_id)=([0-9]{1,20})""", RegexOption.IGNORE_CASE)
    private val URL_TRACKING_RE = Regex("""(?:tracking_number|ertracking_number|trackingNo|mail_no|waybill_no)=([A-Za-z0-9\-]{6,40})""", RegexOption.IGNORE_CASE)

    private fun cleanShippingId(raw: String?): String {
        val s = raw.orEmpty().trim()
        return if (s.isEmpty() || s == "0" || s.equals("null", true)) "" else s
    }

    private fun queryShippingId(url: String): String {
        if (url.isBlank()) return ""
        val m = URL_SHIPPING_ID_RE.find(url) ?: return ""
        return cleanShippingId(m.groupValues[1])
    }

    private fun queryTrackingNo(url: String): String {
        if (url.isBlank()) return ""
        val m = URL_TRACKING_RE.find(url) ?: return ""
        return ParcelFields.tracking(m.groupValues[1])
    }

    /**
     * Extracts shipping_id, tracking_number and express_hint logistics metadata from all 4 real
     * PDD `OrderItem` locations (top-level, `extra_info.order_hint`, `express_hint`, `order_buttons`).
     */
    internal fun extractOrderShippingMeta(o: JSONObject): OrderShippingMeta {
        val extraInfo = o.optJSONObject("extra_info")
        val orderHint = extraInfo?.optJSONObject("order_hint")
        val expressHint = o.optJSONObject("express_hint")
        val hintExtra = expressHint?.optJSONObject("extra_map")
        val hintExtend = expressHint?.optJSONObject("extend_map")
        val hintUrl = expressHint?.optString("url").orEmpty()
        val hintMsg = expressHint?.optString("message").orEmpty().trim()
            .takeIf { it.isNotEmpty() && !it.equals("null", true) }.orEmpty()

        var sid = cleanShippingId(o.optString("shipping_id"))
            .ifEmpty { cleanShippingId(orderHint?.optString("ershipping_id")) }
            .ifEmpty { cleanShippingId(orderHint?.optString("shipping_id")) }
            .ifEmpty { cleanShippingId(extraInfo?.optString("ershipping_id")) }
            .ifEmpty { cleanShippingId(expressHint?.optString("shipping_id")) }
            .ifEmpty { cleanShippingId(hintExtra?.optString("shipping_id")) }
            .ifEmpty { cleanShippingId(hintExtra?.optString("ershipping_id")) }
            .ifEmpty { cleanShippingId(hintExtend?.optString("shipping_id")) }
            .ifEmpty { queryShippingId(hintUrl) }

        var tn = ParcelFields.trackingFrom(o)
            .ifEmpty { ParcelFields.trackingFrom(orderHint) }
            .ifEmpty { ParcelFields.trackingFrom(extraInfo) }
            .ifEmpty { ParcelFields.trackingFrom(expressHint) }
            .ifEmpty { ParcelFields.trackingFrom(hintExtra) }
            .ifEmpty { ParcelFields.trackingFrom(hintExtend) }
            .ifEmpty { queryTrackingNo(hintUrl) }

        if (sid.isEmpty() || tn.isEmpty()) {
            val buttons = o.optJSONArray("order_buttons")
            if (buttons != null) {
                for (i in 0 until minOf(12, buttons.length())) {
                    val btn = buttons.optJSONObject(i) ?: continue
                    val tv = btn.opt("type_value")
                    when (tv) {
                        is JSONObject -> {
                            if (sid.isEmpty()) {
                                sid = cleanShippingId(tv.optString("shipping_id"))
                                    .ifEmpty { cleanShippingId(tv.optString("ershipping_id")) }
                            }
                            if (tn.isEmpty()) tn = ParcelFields.trackingFrom(tv)
                            for (k in listOf("url", "param", "path")) {
                                val u = tv.optString(k)
                                if (sid.isEmpty()) sid = queryShippingId(u)
                                if (tn.isEmpty()) tn = queryTrackingNo(u)
                            }
                        }
                        is String -> {
                            if (sid.isEmpty()) sid = queryShippingId(tv)
                            if (tn.isEmpty()) tn = queryTrackingNo(tv)
                        }
                    }
                    if (sid.isNotEmpty() && tn.isNotEmpty()) break
                }
            }
        }
        return OrderShippingMeta(
            shippingId = sid,
            trackingNo = tn,
            expressHintMsg = hintMsg,
            hintCarrier = if (hintMsg.isNotEmpty()) JsonScan.extractCarrierFromHint(hintMsg) else "",
            hintStatus = if (hintMsg.isNotEmpty()) JsonScan.extractStatusFromHint(hintMsg) else "",
            hintPickupCode = if (hintMsg.isNotEmpty()) ParcelFields.extractPickupFromText(hintMsg) else "",
        )
    }

    /**
     * Collects orders from top-level `orders`, `result.orders`, `express_tab.tab_list[].orders`,
     * and nested split sub-orders `o.orders`, plus any Lego pickup-code cards in `express_tab.tab_list[].items`.
     */
    internal fun extractOrdersFromResponse(root: JSONObject, fromUnreceived: Boolean = false): ExtractedOrders {
        val bySn = LinkedHashMap<String, OrderEntry>()
        val noSn = ArrayList<OrderEntry>()
        val legoParcels = ArrayList<Parcel>()

        fun orderScore(o: JSONObject): Int {
            var s = 0
            if (o.optJSONObject("express_hint") != null) s += 4
            if (o.optJSONObject("extra_info")?.optJSONObject("order_hint") != null) s += 3
            if (ParcelFields.trackingFrom(o).isNotEmpty()) s += 2
            if (cleanShippingId(o.optString("shipping_id")).isNotEmpty()) s += 2
            return s
        }

        fun addOrder(o: JSONObject, unreceived: Boolean) {
            val sn = o.optString("order_sn").trim()
            val entry = OrderEntry(o, unreceived)
            if (sn.isEmpty()) {
                noSn.add(entry)
            } else {
                val prev = bySn[sn]
                if (prev == null) {
                    bySn[sn] = entry
                } else {
                    val bestJson = if (orderScore(o) > orderScore(prev.json)) o else prev.json
                    bySn[sn] = OrderEntry(bestJson, prev.fromUnreceived || unreceived,
                        prev.purchase.fill(entry.purchase))
                }
            }
            // Also flatten nested split sub-orders (`OrderItem.p` inside `orders`).
            val subOrders = o.optJSONArray("orders")
            if (subOrders != null) {
                for (si in 0 until subOrders.length()) {
                    val sub = subOrders.optJSONObject(si) ?: continue
                    val subSn = sub.optString("order_sn").trim()
                    if (subSn.isEmpty() || subSn == sn) continue
                    val merged = JSONObject(sub.toString())
                    for (inherit in listOf("express_hint", "extra_info", "shipping_status", "order_time", "shipping_time", "receive_time", "order_status_prompt")) {
                        if (!merged.has(inherit) && o.has(inherit)) merged.put(inherit, o.opt(inherit))
                    }
                    addOrder(merged, unreceived)
                }
            }
        }

        fun addArray(arr: JSONArray?, unreceived: Boolean) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { addOrder(it, unreceived) }
            }
        }

        addArray(root.optJSONArray("orders"), fromUnreceived)
        addArray(root.optJSONObject("result")?.optJSONArray("orders"), fromUnreceived)
        val tabList = root.optJSONObject("express_tab")?.optJSONArray("tab_list")
            ?: root.optJSONObject("result")?.optJSONObject("express_tab")?.optJSONArray("tab_list")
        if (tabList != null) {
            for (ti in 0 until tabList.length()) {
                val tab = tabList.optJSONObject(ti) ?: continue
                addArray(tab.optJSONArray("orders"), unreceived = true)
                val items = tab.opt("items")
                if (items is JSONArray || items is JSONObject) {
                    runCatching {
                        legoParcels += JsonScan.scan(APP, items.toString()).parcels
                    }
                }
            }
        }
        return ExtractedOrders(
            orders = bySn.values.toList() + noSn,
            legoParcels = ParcelFields.combine(legoParcels),
        )
    }

    private data class OrdersResult(
        val orders: List<OrderEntry>?,
        val legoParcels: List<Parcel> = emptyList(),
        val error: String = "",
        val denied: Boolean = false,
    )

    private fun fetchOrdersTab(
        ctx: Context?,
        tabType: String,
        session: Session,
        etag: String,
        antiToken: String,
        appEnv: AppHeaderEnv,
    ): OrdersResult {
        val body = JSONObject().apply {
            put("size", "20")
            put("offset", "0")
            put("type", tabType)
            put("key_word", "")
            put("page_from", 0)
            put("front_env", 3)
            put("pay_extend_map", JSONObject())
            put("lego_cached_template", JSONObject())
            put("enabled_dark_mode", "2")
        }
        val preferH5 = session.source.startsWith("h5", ignoreCase = true)
        val resp = request(
            method = "POST",
            path = "/api/aristotle/order_list_v4?type=$tabType",
            token = session.accessToken,
            etag = etag,
            antiToken = antiToken,
            body = body,
            uid = session.uid,
            preferH5Proxy = preferH5,
            appEnv = appEnv,
            ctx = ctx,
        )
        val root = resp.json
        val errCode = root?.optInt("error_code", 0) ?: 0
        if (resp.code == 401 || resp.code == 403 || resp.code == 424 || resp.code == 429 || errCode == 40001) {
            Log.w("PddStandalone", "order_list tab=$tabType denied http=${resp.code} errCode=$errCode")
            val message = if (resp.code == 429) "请求过于频繁，请稍后再试" else "请在拼多多 App 中确认登录状态"
            return OrdersResult(null, error = message, denied = true)
        }
        if (resp.code !in 200..399 || root == null) {
            Log.w("PddStandalone", "order_list tab=$tabType failed http=${resp.code} errCode=$errCode")
            return OrdersResult(null, error = "订单列表暂不可用（HTTP ${resp.code}）")
        }
        val hasOrdersContainer = root.has("orders") ||
            root.optJSONObject("result")?.has("orders") == true ||
            root.optJSONObject("express_tab")?.has("tab_list") == true
        if (!hasOrdersContainer) {
            Log.w("PddStandalone", "order_list tab=$tabType missing orders key http=${resp.code} errCode=$errCode")
            return OrdersResult(null, error = "未返回订单列表，请在拼多多 App 中确认登录状态")
        }
        val extracted = extractOrdersFromResponse(root, fromUnreceived = tabType == "unreceived")
        Log.i(
            "PddStandalone",
            "order_list tab=$tabType http=${resp.code} errCode=$errCode orders=${extracted.orders.size} lego=${extracted.legoParcels.size}",
        )
        return OrdersResult(extracted.orders, extracted.legoParcels, "")
    }

    /**
     * 优先拉取「待收货」(type="unreceived") 并补拉「全部」(type="all")，按 order_sn 去重合并。
     * 待收货订单排在前面，确保近期所有在途/待取件包裹（含先用后付）都被优先同步。
     */
    private fun fetchOrders(
        ctx: Context?,
        session: Session,
        etag: String,
        antiToken: String,
        appEnv: AppHeaderEnv = AppHeaderEnv(),
    ): OrdersResult {
        val unreceived = fetchOrdersTab(ctx, "unreceived", session, etag, antiToken, appEnv)
        val all = fetchOrdersTab(ctx, "all", session, etag, antiToken, appEnv)
        if (unreceived.orders == null && all.orders == null) {
            return if (unreceived.denied || all.denied) {
                OrdersResult(null, error = unreceived.error.ifEmpty { all.error }, denied = true)
            } else {
                OrdersResult(null, error = unreceived.error.ifEmpty { all.error })
            }
        }
        val merged = LinkedHashMap<String, OrderEntry>()
        val noSn = ArrayList<OrderEntry>()
        fun addAll(list: List<OrderEntry>?) {
            if (list == null) return
            for (e in list) {
                val sn = e.json.optString("order_sn").trim()
                if (sn.isEmpty()) {
                    noSn.add(e)
                } else {
                    val prev = merged[sn]
                    if (prev == null) {
                        merged[sn] = e
                    } else {
                        val preferred = if (!prev.fromUnreceived && e.fromUnreceived) e else prev
                        merged[sn] = preferred.copy(purchase = prev.purchase.fill(e.purchase))
                    }
                }
            }
        }
        addAll(unreceived.orders)
        addAll(all.orders)
        val lego = ParcelFields.combine(unreceived.legoParcels + all.legoParcels)
        return OrdersResult(merged.values.toList() + noSn, lego, "")
    }

    private fun looksUnshippedPrompt(prompt: String): Boolean =
        prompt.contains("待付款") || prompt.contains("待成团") || prompt.contains("待分享") ||
            prompt.contains("已取消") || prompt.contains("退款成功") || prompt.contains("交易关闭")

    private fun looksShippedPrompt(prompt: String): Boolean =
        prompt.contains("待收货") || prompt.contains("待取件") || prompt.contains("已发货") ||
            prompt.contains("运输中") || prompt.contains("派送中") || prompt.contains("已签收")

    private fun unwrapShippingObject(json: JSONObject?): JSONObject? {
        if (json == null) return null
        json.optJSONObject("shipping")?.let { return it }
        json.optJSONObject("result")?.optJSONObject("shipping")?.let { return it }
        if (json.has("tracking_number") || json.has("traces") || json.has("cabinet_info") || json.has("shipping_name")) {
            return json
        }
        return null
    }

    private const val PDD_BROKER_ACTION = "io.github.ldxm666.parceldock.action.PDD_LOGIN_REQ"
    private const val PDD_SYNC_RESULT_KEY = "pdd_sync_result"

    /**
     * Last-resort fallback when direct HTTP from ParcelDock is rejected: asks the live PDD main
     * process (if running) to execute the sync with PDD's own installed SecureNative library.
     */
    private fun triggerInProcessSyncBroker(ctx: Context, timeoutMs: Long = 4_500L): Boolean {
        return try {
            val db = PickupDb.get(ctx)
            val reqId = "sync_${System.currentTimeMillis()}"
            val intent = Intent(PDD_BROKER_ACTION).apply {
                setPackage(PKG)
                putExtra("kind", "api_sync")
                putExtra("id", reqId)
            }
            ctx.sendBroadcast(intent, "${ctx.packageName}.permission.MODULE_REQUEST")
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val res = db.getConfig(PDD_SYNC_RESULT_KEY)
                if (res.startsWith("$reqId|")) {
                    val body = res.removePrefix("$reqId|")
                    Log.i("PddStandalone", "in-process broker sync result: $body")
                    return body.startsWith("ok")
                }
                Thread.sleep(250L)
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun effectiveEtag(ctx: Context): String {
        val captured = runCatching { PickupDb.get(ctx).getConfig("pdd_etag").trim() }.getOrDefault("")
        return captured.ifEmpty { androidId(ctx) }
    }

    /**
     * 拉取单个账号的订单+物流，解析 verify_code / pick_code / cabinet_info / traces 取件码。
     * 兼容 OrderItem 嵌套字段（extra_info.order_hint / express_hint / order_buttons）及
     * `/order/{order_sn}/shipping` 兜底接口，无需用户手动点进物流详情页即可全自动获取。
     */
    private fun fetchAccount(ctx: Context, session: Session, label: String): Pair<AccountFetch, List<Parcel>> {
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val appEnv = loadAppHeaderEnv(ctx)
        val preferH5 = session.source.startsWith("h5", ignoreCase = true)
        val ordersRes = fetchOrders(ctx, session, etag, anti, appEnv)
        val db = PickupDb.get(ctx)
        if (ordersRes.denied || ordersRes.orders == null) {
            if (isHookAppKind(session.source) && triggerInProcessSyncBroker(ctx)) {
                val dbParcels = db.parcels(session.uid).filter { it.app == APP }
                return AccountFetch(
                    uid = session.uid,
                    label = label,
                    orders = dbParcels.size,
                    shipped = dbParcels.size,
                    parcels = dbParcels.size,
                    withCode = dbParcels.count { it.pickupCode.isNotEmpty() },
                    error = "",
                ) to emptyList()
            }
            return AccountFetch(session.uid, label, 0, 0, 0, 0, ordersRes.error) to emptyList()
        }
        val orders = ordersRes.orders.orEmpty()
        val now = System.currentTimeMillis()
        val parcels = ArrayList<Parcel>()
        for (lp in ordersRes.legoParcels) {
            parcels.add(lp.copy(accountUid = session.uid, accountLabel = label))
        }
        var shipped = 0
        var usedOrderShipping = 0
        var trackFailed = 0
        var lastTrackError = ""
        val maxDetailQueries = 25

        for (entry in orders) {
            if (shipped >= maxDetailQueries) break
            val o = entry.json
            val sn = o.optString("order_sn").trim()
            if (sn.isEmpty()) continue
            val meta = extractOrderShippingMeta(o)
            val statusPrompt = o.optString("order_status_prompt").trim()
            val shipStatusInt = o.optInt("shipping_status", 0)
            val hasShippingSignal = entry.fromUnreceived ||
                meta.trackingNo.isNotEmpty() ||
                meta.shippingId.isNotEmpty() ||
                meta.expressHintMsg.isNotEmpty() ||
                shipStatusInt >= 1 ||
                looksShippedPrompt(statusPrompt)
            if (!hasShippingSignal) continue
            if (!entry.fromUnreceived && meta.trackingNo.isEmpty() && meta.expressHintMsg.isEmpty() && looksUnshippedPrompt(statusPrompt)) {
                continue
            }

            val hintActive = meta.hintStatus in setOf("待取件", "派送中", "运输中", "已发货")
            val orderCompleted = !hintActive && (
                o.optInt("status", -1) == 4 ||
                    o.optInt("combined_order_status", -1) == 4 ||
                    shipStatusInt == 2 ||
                    meta.hintStatus == "已签收"
                )
            val orderTsMs = maxOf(
                o.optLong("receive_time", 0L).let { if (it > 1_000_000_000_000L) it else it * 1000L },
                o.optLong("shipping_time", 0L).let { if (it > 1_000_000_000_000L) it else it * 1000L },
                o.optLong("order_time", 0L).let { if (it > 1_000_000_000_000L) it else it * 1000L },
            )
            // Skip orders older than 30 days (except active awaiting-pickup) and completed orders >3 days / dismissed.
            if (meta.hintStatus != "待取件" && orderTsMs > 0L && ParcelTime.isOlderThan(orderTsMs, ParcelTime.MAX_AGE_MS, now)) continue
            if (orderCompleted && orderTsMs > 0L && ParcelTime.isOlderThan(orderTsMs, ParcelTime.PICKED_RETENTION_MS, now)) continue
            if (orderCompleted && db.isDismissed("pdd:$sn", APP, meta.trackingNo)) continue

            shipped++
            var shipping: JSONObject? = null
            var lastCode = 0
            if (meta.shippingId.isNotEmpty() && meta.trackingNo.isNotEmpty()) {
                val path = "/api/express/shipping/track?shipping_id=" + encode(meta.shippingId) +
                    "&tracking_number=" + encode(meta.trackingNo) +
                    "&query_type=1&entry_source=18&order_sn=" + encode(sn) +
                    "&refer_scene=1"
                val resp = request("GET", path, session.accessToken, etag, anti, null, session.uid, preferH5, appEnv, ctx)
                lastCode = resp.code
                if (resp.code in 200..399) {
                    shipping = unwrapShippingObject(resp.json)
                }
            }
            // Fallback to PDD's official order-sn-only logistics endpoint (`ya1.a.b`) whenever
            // order_list_v4 omitted shipping_id/tracking_number or shipping/track returned empty.
            if (shipping == null) {
                usedOrderShipping++
                val uidQuery = session.uid.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                    ?.let { "&pdduid=${encode(it)}" }.orEmpty()
                val orderShipPath = "/order/${encode(sn)}/shipping?query_type=1$uidQuery"
                val resp = request("GET", orderShipPath, session.accessToken, etag, anti, null, session.uid, preferH5, appEnv, ctx)
                lastCode = resp.code
                if (resp.code in 200..399) {
                    shipping = unwrapShippingObject(resp.json)
                }
            }

            var tn = ParcelFields.trackingFrom(shipping).ifEmpty { meta.trackingNo }
            val tracesArr = shipping?.optJSONArray("traces")
            val latestEvent = PddFacts.latest(tracesArr)
            val latest = latestEvent?.row
            val rawStatus = latest?.optString("statusTag")?.takeIf { it.isNotEmpty() && it != "null" }
                ?: shipping?.optString("shipping_status").orEmpty()
            val latestInfo = latest?.optString("info").orEmpty()
            val latestTimeMs = latestEvent?.time ?: 0L
            val eventTs = when {
                latestTimeMs > 0L -> latestTimeMs
                orderTsMs > 0L -> orderTsMs
                else -> now
            }
            val status = when {
                latestEvent != null && latestEvent.status.isNotEmpty() -> latestEvent.status
                ParcelFields.awaitingPickup(latestInfo) -> "待取件"
                rawStatus.isNotEmpty() && !rawStatus.all { it.isDigit() } -> rawStatus
                meta.hintStatus.isNotEmpty() && shipping == null -> meta.hintStatus
                ParcelFields.collected(latestInfo) -> "已签收"
                meta.hintStatus.isNotEmpty() -> meta.hintStatus
                orderCompleted -> "已签收"
                latestInfo.contains("暂无物流") -> "已发货"
                entry.fromUnreceived -> "运输中"
                else -> ""
            }
            val isPicked = ParcelFields.collected(status)
            if (isPicked && ParcelTime.isOlderThan(eventTs, ParcelTime.PICKED_RETENTION_MS, now)) continue
            if (isPicked && db.isDismissed("pdd:$sn", APP, tn)) continue

            val cabinet = shipping?.optJSONObject("cabinet_info") ?: shipping?.optJSONObject("cabinetInfo")
            val signCodeInfo = shipping?.optJSONObject("sign_code_info")
            var pick = ParcelFields.pickupFrom(shipping)
                .ifEmpty { ParcelFields.pickupFrom(cabinet) }
                .ifEmpty { ParcelFields.pickupFrom(cabinet, listOf("verify_code", "verifyCode", "code")) }
                .ifEmpty { ParcelFields.pickupFrom(signCodeInfo, listOf("sign_code", "signCode")) }
                .ifEmpty { extractPickupFromTraces(tracesArr) }
                .ifEmpty { meta.hintPickupCode }
            var station = cabinet?.let { c ->
                listOf("cabinet_name", "name", "station_name", "title", "company_name", "cabinet_address", "vn_cabinet_address")
                    .firstNotNullOfOrNull { k ->
                        c.optString(k).takeIf { it.isNotEmpty() && it != "null" }
                    }
            } ?: ""
            if (station.isEmpty() && tracesArr != null) {
                for (ti in 0 until minOf(3, tracesArr.length())) {
                    val info = tracesArr.optJSONObject(ti)?.optString("info").orEmpty()
                    val foundStn = ParcelFields.extractStationFromText(info)
                    if (foundStn.isNotEmpty()) {
                        station = foundStn
                        break
                    }
                }
            }
            // Only take station/cabinet address, never shipping.address (buyer's home delivery address).
            var address = cabinet?.let { c ->
                listOf("cabinet_address", "vn_cabinet_address", "address")
                    .firstNotNullOfOrNull { k ->
                        c.optString(k).takeIf { it.isNotEmpty() && it != "null" }
                    }
            }.orEmpty()
            if (address == station) address = ""
            val shelf = cabinet?.optString("shelf").orEmpty()
            var phone = shipping?.optString("phone").orEmpty()
            var scanCode = shipping?.optJSONObject("scan_code_info")
                ?.let { it.optString("scan_code_display").ifEmpty { it.optString("scan_code") } }
                ?.takeIf { it.isNotEmpty() && it != "null" }
                ?: ""

            // Enrich with /api/express/cabinet/{order_sn}: returns station name, real pickup code
            // and scanCodeInfo even when shipping/track leaves pick_code/cabinet_info null.
            if (pick.isEmpty() || station.isEmpty()) {
                val cabResp = request("GET", "/api/express/cabinet/${encode(sn)}?enabled_dark_mode=2", session.accessToken, etag, anti, null, session.uid, preferH5, appEnv, ctx)
                val cabRes = cabResp.json?.optJSONObject("result")
                if (cabResp.code in 200..399 && cabRes != null) {
                    val cabCode = ParcelFields.pickupFrom(cabRes)
                        .ifEmpty { ParcelFields.pickupFrom(cabRes, listOf("verify_code", "verifyCode", "code")) }
                        .ifEmpty { ParcelFields.extractPickupFromText(cabRes.optString("pickupCodeTip")) }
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
                    if (tn.isEmpty()) tn = ParcelFields.trackingFrom(cabRes)
                }
            }

            if (shipping == null && tn.isEmpty() && pick.isEmpty() && station.isEmpty()) {
                trackFailed++
                lastTrackError = "物流详情暂不可用（HTTP $lastCode）"
                continue
            }

            val carrier = shipping?.optString("shipping_name").orEmpty()
                .takeIf { it.isNotEmpty() && !it.equals("null", true) }
                ?: meta.hintCarrier
            val raw = (shipping ?: o).toString()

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
                    carrier = carrier,
                    trackingNo = tn,
                    phoneTail = com.crola.pickup.core.PhoneTail.tail(phone),
                    shelf = shelf,
                    status = status,
                    updatedAt = eventTs,
                    raw = raw.take(8000),
                    purchase = entry.purchase,
                )
            )
        }
        // Pull waiting-pickup & recent station packages across ALL bound phone numbers.
        parcels += fetchTrackboxWaiting(ctx, session, label, etag, anti, appEnv)
        parcels += fetchTrackboxStationPackages(ctx, db, session, label, etag, anti, now, appEnv)
        val combined = ParcelFields.combine(parcels)
        val err = ordersRes.error.ifBlank {
            if (trackFailed > 0 && combined.isEmpty()) "$trackFailed 单未更新（$lastTrackError）" else ""
        }
        Log.i(
            "PddStandalone",
            "fetchAccount uidTail=${session.uid.takeLast(4)} src=${session.source} orders=${orders.size} shipped=$shipped " +
                "orderShipping=$usedOrderShipping parcels=${combined.size} withCode=${combined.count { it.pickupCode.isNotEmpty() }} " +
                "trackFailed=$trackFailed antiLen=${anti.length} hasUa=${appEnv.ua.isNotEmpty()} err=$err",
        )
        val res = AccountFetch(
            uid = session.uid,
            label = label,
            orders = orders.size,
            shipped = shipped,
            parcels = combined.size,
            withCode = combined.count { it.pickupCode.isNotEmpty() },
            error = err,
        )
        return res to combined
    }

    internal fun extractPickupFromTraces(traces: org.json.JSONArray?): String {
        if (traces == null) return ""
        for (i in 0 until minOf(5, traces.length())) {
            val info = traces.optJSONObject(i)?.optString("info").orEmpty()
            val found = ParcelFields.extractPickupFromText(info)
            if (found.isNotEmpty()) return found
        }
        return ""
    }

    /**
     * 安全合并写库：新结果 pick_code 为空时保留 DB 里已有的非空取件码；
     * 不删任何已有行，不覆盖其他账号。
     */
    private fun storeMerged(db: PickupDb, uid: String, label: String, list: List<Parcel>) {
        val oldList = db.parcels(uid).filter { it.app == APP }
        val oldByKey = oldList.associateBy { it.key }
        val oldByTrack = oldList.filter { it.trackingNo.isNotEmpty() }.associateBy { it.trackingNo }
        val merged = ArrayList<Parcel>(list.size)
        for (p in list) {
            val prev = p.trackingNo.takeIf { it.isNotEmpty() }?.let { oldByTrack[it] }
                ?: oldByKey[p.key]?.takeIf { ParcelFields.compatible(it, p) }
            if (prev == null) {
                merged.add(p)
                continue
            }
            val keepCode = p.pickupCode.isEmpty() && prev.pickupCode.isNotEmpty()
            merged.add(
                p.copy(
                    accountLabel = label.ifEmpty { prev.accountLabel },
                    pickupCode = if (keepCode) prev.pickupCode else p.pickupCode,
                    status = if (keepCode && com.crola.pickup.core.StationMatch.tentative(p) &&
                        ParcelFields.awaitingPickup(prev.status)) prev.status else p.status,
                    barcode = p.barcode.ifEmpty { prev.barcode },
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
     * TTL ~10 min) via POST /api/express_trackbox/generate_identification_code.
     * Hook-first priority: live App AccessToken (`pdd_access_token` / Hook credential) is ALWAYS
     * tried before any H5 fallback token so stale/kicked H5 rows never shadow the real App session.
     */
    fun fetchIdentityCode(ctx: Context): IdentityCodeResult {
        val db = PickupDb.get(ctx)
        val hookTok = db.getConfig("pdd_access_token").trim()
        val creds = db.credentials(APP)
            .filter { it.token.isNotEmpty() }
            .sortedBy { kindPriority(it.kind) }
        val tokens = ArrayList<Triple<String, String, Boolean>>() // (uid, token, preferH5)
        val seen = HashSet<String>()
        for (c in creds) {
            if (isHookAppKind(c.kind) && seen.add(c.token)) {
                tokens.add(Triple(c.uid, c.token, false))
            }
        }
        if (hookTok.isNotEmpty() && seen.add(hookTok)) {
            val uid = creds.singleOrNull { it.token == hookTok }?.uid.orEmpty()
            tokens.add(Triple(uid, hookTok, false))
        }
        for (c in creds) {
            if (seen.add(c.token)) {
                tokens.add(Triple(c.uid, c.token, c.kind.startsWith("h5", ignoreCase = true)))
            }
        }
        if (tokens.isEmpty()) {
            return IdentityCodeResult(ok = false, error = "请先在拼多多 App 登录（通过 Hook 自动同步）")
        }
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val appEnv = loadAppHeaderEnv(ctx)
        val body = JSONObject().put("entry_source", "APP")
        var lastErr = "获取失败"
        for ((uid, tok, preferH5) in tokens) {
            val resp = request(
                "POST",
                "/api/express_trackbox/generate_identification_code",
                tok,
                etag,
                anti,
                body,
                uid,
                preferH5,
                appEnv,
                ctx,
            )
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

    internal fun kindPriority(kind: String): Int = when {
        isHookAppKind(kind) -> 0
        kind.equals("manual", ignoreCase = true) -> 1
        kind.startsWith("h5", ignoreCase = true) -> 2
        else -> 3
    }

    /** Pulls currently waiting-pickup packages from PDD's trackbox cabinet summary endpoint. */
    private fun fetchTrackboxWaiting(
        ctx: Context?,
        session: Session,
        label: String,
        etag: String,
        anti: String,
        appEnv: AppHeaderEnv = AppHeaderEnv(),
    ): List<Parcel> {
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
                appEnv,
                ctx,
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
                    val code = ParcelFields.pickupFrom(item)
                        .ifEmpty { ParcelFields.pickupFrom(item, listOf("verify_code", "verifyCode", "code")) }
                    val tn = ParcelFields.trackingFrom(item)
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
                            purchase = com.crola.pickup.model.Purchase.from(item),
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
        ctx: Context?,
        db: PickupDb,
        session: Session,
        label: String,
        etag: String,
        anti: String,
        now: Long,
        appEnv: AppHeaderEnv = AppHeaderEnv(),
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
                appEnv,
                ctx,
            )
            val result = resp.json?.optJSONObject("result") ?: return out
            // 1. Waiting-pickup packages across all known list array keys
            for (waitingArr in listOfNotNull(
                result.optJSONArray("package_list"),
                result.optJSONArray("waiting_list"),
                result.optJSONArray("package_in_list"),
                result.optJSONArray("wait_pickup_list"),
                result.optJSONArray("in_station_list"),
            )) {
                for (i in 0 until waitingArr.length()) {
                    val item = waitingArr.optJSONObject(i) ?: continue
                    val code = ParcelFields.pickupFrom(item)
                        .ifEmpty { ParcelFields.pickupFrom(item, listOf("verify_code", "verifyCode", "code")) }
                    val tn = ParcelFields.trackingFrom(item)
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
                            purchase = com.crola.pickup.model.Purchase.from(item),
                        )
                    )
                }
            }
            // 2. Recently picked-up station packages across bound phones (only within 3-day retention & not dismissed)
            val outArr = result.optJSONArray("package_out_list")
            if (outArr != null) {
                for (i in 0 until outArr.length()) {
                    val item = outArr.optJSONObject(i) ?: continue
                    val tn = ParcelFields.trackingFrom(item)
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
                            purchase = com.crola.pickup.model.Purchase.from(item),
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
        val creds = db.credentials(APP).filter { it.token.isNotEmpty() }.sortedBy { kindPriority(it.kind) }
        val hookCred = creds.firstOrNull { isHookAppKind(it.kind) }?.token.orEmpty()
        if (hookCred.isNotEmpty()) return hookCred
        val hookConfig = db.getConfig("pdd_access_token").trim()
        if (hookConfig.isNotEmpty()) return hookConfig
        return creds.firstOrNull()?.token.orEmpty()
    }

    /** Lists all phone numbers currently bound to the user's PDD pickup box (max 8). */
    fun fetchBoundMobiles(ctx: Context): BoundMobileListResult {
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return BoundMobileListResult(false, error = "请先在拼多多 App 登录（通过 Hook 同步）")
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val appEnv = loadAppHeaderEnv(ctx)
        val resp = request("POST", "/api/apoc/express/detail", tok, etag, anti, JSONObject(), appEnv = appEnv)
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
        if (tok.isEmpty()) return SmsSendResult(false, error = "请先在拼多多 App 登录（通过 Hook 同步）")
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val appEnv = loadAppHeaderEnv(ctx)
        val body = JSONObject().apply {
            put("mobile", digits)
            put("mobile_type", 1)
            put("digits", 6)
            put("scene", "1000123")
        }
        val resp = request("POST", "/api/francis/mobile/code/auth/query", tok, etag, anti, body, appEnv = appEnv)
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
        if (tok.isEmpty()) return SimpleResult(false, "请先在拼多多 App 登录（通过 Hook 同步）")
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val appEnv = loadAppHeaderEnv(ctx)
        val verifyBody = JSONObject().apply {
            put("mobile_id", mobileId)
            put("code", code)
            put("scene", "1000123")
        }
        val vResp = request("POST", "/api/francis/mobile/code/auth/verify", tok, etag, anti, verifyBody, appEnv = appEnv)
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
        val bResp = request("POST", "/api/apoc/binding/mobile/dsd/new/express/mobile", tok, etag, anti, bindBody, appEnv = appEnv)
        val bRoot = bResp.json
        if (bResp.code !in 200..399 || bRoot?.optBoolean("success", false) != true) {
            return SimpleResult(false, bRoot?.optString("error_msg").orEmpty().ifEmpty { "绑定失败（HTTP ${bResp.code}）" })
        }
        // Trigger server-side station package linking for the newly bound mobile.
        runCatching {
            request("POST", "/api/express_trackbox/bind/mobile/station/package", tok, etag, anti, JSONObject(), appEnv = appEnv)
        }
        return SimpleResult(true, "绑定成功")
    }

    /** Updates the remark/alias (up to 5 chars) of a bound PDD pickup mobile. */
    fun updateBoundMobileAlias(ctx: Context, mobileId: String, scene: Int, alias: String): SimpleResult {
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return SimpleResult(false, "请先在拼多多 App 登录（通过 Hook 同步）")
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val appEnv = loadAppHeaderEnv(ctx)
        val body = JSONObject().apply {
            put("mobile_id", mobileId)
            put("alias", alias.trim().take(5))
            put("anti_content", anti)
            put("mobile_id_scene", scene)
        }
        val resp = request("POST", "/api/apoc/express/mobile/alias", tok, etag, anti, body, appEnv = appEnv)
        val root = resp.json
        val ok = resp.code in 200..399 && root?.optBoolean("success", false) == true
        return if (ok) SimpleResult(true, "备注已更新")
        else SimpleResult(false, root?.optString("error_msg").orEmpty().ifEmpty { "备注修改失败" })
    }

    /** Marks a bound mobile as the commonly-used primary mobile for outbound identity code & pickup. */
    fun setCommonUsedMobile(ctx: Context, mobileId: String, scene: Int): SimpleResult {
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return SimpleResult(false, "请先在拼多多 App 登录（通过 Hook 同步）")
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val appEnv = loadAppHeaderEnv(ctx)
        val body = JSONObject().apply {
            put("mobile_id_scene", scene)
            put("mobile_id", mobileId)
        }
        val resp = request("POST", "/api/apoc/binding/mobile/dsd/commonly/used", tok, etag, anti, body, appEnv = appEnv)
        val root = resp.json
        val ok = resp.code in 200..399 && root?.optBoolean("success", false) == true
        return if (ok) SimpleResult(true, "已设为常用号码")
        else SimpleResult(false, root?.optString("error_msg").orEmpty().ifEmpty { "设置失败" })
    }

    /** Unbinds a mobile from the user's PDD pickup box. */
    fun unbindMobile(ctx: Context, mobileId: String, scene: Int): SimpleResult {
        val tok = primaryToken(ctx)
        if (tok.isEmpty()) return SimpleResult(false, "请先在拼多多 App 登录（通过 Hook 同步）")
        val etag = effectiveEtag(ctx)
        val anti = makeAntiToken(ctx, etag)
        val appEnv = loadAppHeaderEnv(ctx)
        val body = JSONObject().apply {
            put("mobile", mobileId)
            put("box_popup_service", "express_assistant")
            put("anti_content", anti)
            put("mobile_id_scene", scene)
        }
        val resp = request("POST", "/api/lobit/express/mobile/unbind", tok, etag, anti, body, appEnv = appEnv)
        val root = resp.json
        val ok = resp.code in 200..399 && root?.optBoolean("success", false) == true
        return if (ok) SimpleResult(true, "该手机号已解绑")
        else SimpleResult(false, root?.optString("error_msg").orEmpty().ifEmpty { "解绑失败" })
    }

    /**
     * 遍历 credentials("pdd") 的所有账号，优先使用 Hook 采集的原生 App AccessToken（同会话不顶号）。
     * 不同账号分别同步，未明确归属的会话不可覆盖其他账号。
     */
    fun fetchAndStoreAll(ctx: Context, onlyUid: String? = null): List<AccountFetch> {
        val db = PickupDb.get(ctx)
        val hookTok = db.getConfig("pdd_access_token").trim()
        val creds = db.credentials(APP)
            .filter { onlyUid == null || it.uid == onlyUid }
            .sortedBy { kindPriority(it.kind) }
            .toMutableList()
        if (creds.isEmpty() && onlyUid == null && hookTok.isNotEmpty()) {
            if (db.accounts().count { it.app == APP } > 1) return emptyList()
            val fallbackUid = "hook_default"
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
        val out = ArrayList<AccountFetch>(creds.size)
        for (c in creds) {
            val label = c.label.ifEmpty { c.uid.take(8) }
            if (c.token.isEmpty()) {
                out.add(AccountFetch(c.uid, label, 0, 0, 0, 0, "token 为空"))
                continue
            }
            try {
                val session = Session(c.token, c.uid, "", c.kind)
                // Never retry one user's order query with a different, unbound device session.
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
                        "同步失败（${t.javaClass.simpleName}）",
                    )
                )
            }
        }
        if (out.any { it.parcels > 0 }) IngestHandler.notifyDataChanged(ctx)
        val cfg = db.config()
        if (onlyUid == null && cfg.pddOutboundCode.isBlank() && cfg.pddIdentityExpireAt <= System.currentTimeMillis() + 60_000L) {
            runCatching { fetchIdentityCode(ctx) }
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

    /**
     * Drops the PDD H5 login state: clears the dedicated WebView profile's cookie jar and the
     * hook-captured fallback token when it matches [token]. Deleting the credential row alone
     * is not enough — the cookie jar keeps PDDAccessToken, so opening the login page would
     * immediately re-capture the old session and save it back.
     */
    fun clearH5Session(ctx: Context, token: String = "") {
        // ProfileStore / CookieManager must be touched on the main thread, and removeAllCookies
        // delivers its callback on the calling thread's Looper. Resolve the PDD profile manager and
        // clear inside one main-thread post; falling back to the shared jar here would wipe the
        // other providers' cookies instead of PDD's.
        val done = java.util.concurrent.CountDownLatch(1)
        val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        val before = java.util.concurrent.atomic.AtomicInteger(0)
        val after = java.util.concurrent.atomic.AtomicInteger(0)
        val viaProfile = java.util.concurrent.atomic.AtomicBoolean(false)
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        main.post {
            val prof = WebProfiles.cookieManager(WebProfiles.PDD)
            viaProfile.set(prof != null)
            val cm = prof ?: CookieManager.getInstance()
            before.set(runCatching { cm.getCookie("https://mobile.yangkeduo.com/") }.getOrNull().orEmpty().length)
            runCatching {
                cm.removeAllCookies { r ->
                    ok.set(r == true)
                    after.set(runCatching { cm.getCookie("https://mobile.yangkeduo.com/") }.getOrNull().orEmpty().length)
                    runCatching { cm.flush() }
                    done.countDown()
                }
            }.onFailure { done.countDown() }
        }
        val finished = runCatching { done.await(3, java.util.concurrent.TimeUnit.SECONDS) }.getOrDefault(false)
        android.util.Log.i(
            "PddH5Login",
            "clearH5Session finished=$finished ok=${ok.get()} profile=${viaProfile.get()} " +
                "before=${before.get()} after=${after.get()}",
        )
        if (token.isNotBlank()) {
            val db = PickupDb.get(ctx)
            if (db.getConfig("pdd_access_token").trim() == token.trim()) {
                db.setConfig("pdd_access_token", "")
            }
        }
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
