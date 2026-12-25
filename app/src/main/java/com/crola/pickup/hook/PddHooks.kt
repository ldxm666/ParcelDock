package com.crola.pickup.hook

import android.util.Log
import com.crola.pickup.PickupModule
import com.crola.pickup.core.Capture
import com.crola.pickup.core.StoreClient
import com.crola.pickup.model.AccountInfo
import com.xunmeng.pinduoduo.secure.SecureNative
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import org.json.JSONArray
import org.json.JSONObject

/**
 * Hook installer for 拼多多 (com.xunmeng.pinduoduo, v8.28.0).
 *
 * Hook points (see recon/pdd.md):
 *  - CommonCallback.parseResponseString / parseResponseStringWrapper (all HttpCall JSON bodies)
 *  - com.google.gson.Gson.fromJson(String, Type) fallback (catch-all for overridden callbacks)
 *  - NewShipping$CabinetSendInfo / CabinetInfo$Result no-arg ctors (typed pickup-code models)
 *  - qx1.o.i2(JSONArray) order-page pickup-code Lego card
 *  - q1.e.X() / q1.e.j(...) current pdduid (account attribution + switch detection)
 *
 * Obfuscated names (q1.e, qx1.o) are pinned to v8.28.0; every hook is installed
 * independently and a missing class only logs a warning.
 */
object PddHooks {
    private const val TAG = PickupModule.TAG
    private const val APP = "pdd"

    private const val CB_CLASS = "com.xunmeng.pinduoduo.basekit.http.callback.CommonCallback"
    private const val NEW_SHIPPING = "com.xunmeng.pinduoduo.express.entry.NewShipping"
    private const val SEND_INFO = "com.xunmeng.pinduoduo.express.entry.NewShipping\$CabinetSendInfo"
    private const val CABINET_RESULT = "com.xunmeng.pinduoduo.express.entry.CabinetInfo\$Result"
    private const val CARD_HOLDER = "qx1.o"
    private const val PDD_USER = "q1.e"

    @Volatile private var userXMethod: java.lang.reflect.Method? = null
    @Volatile private var userDMethod: java.lang.reflect.Method? = null
    @Volatile private var userRMethod: java.lang.reflect.Method? = null
    @Volatile private var cachedUid: String = ""
    @Volatile private var cachedToken: String = ""
    @Volatile private var cachedNick: String = ""

    private val inSessionRead = object : ThreadLocal<Boolean>() {
        override fun initialValue(): Boolean = false
    }

    private val pddWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "pickup-pdd").apply { isDaemon = true }
    }

    /** Only the main PDD process carries real app headers; helper processes like :titan emit okhttp/titan headers. */
    private fun isMainProcess(): Boolean {
        val proc = try {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentProcessName").invoke(null) as? String
        } catch (_: Throwable) {
            ""
        }.orEmpty().trim()
        return proc.isEmpty() || proc == "com.xunmeng.pinduoduo"
    }

    private fun isUsableAppUa(ua: String): Boolean {
        val t = ua.trim()
        if (t.isEmpty() || t.equals("android/okhttp", ignoreCase = true)) return false
        return t.contains("Pinduoduo", true) || t.contains("phh_android", true) || t.contains("Mozilla", true)
    }

    fun install(module: XposedModule, cl: ClassLoader) {
        val done = ArrayList<String>()
        done += hookDeviceProfile(module, cl)
        done += hookCallbacks(module, cl)
        done += hookGson(module, cl)
        done += hookJsonObject(module, cl)
        done += hookCard(module, cl)
        done += hookAccount(module, cl)
        done += hookDebugHeaders(module, cl)
        done += hookDeviceEnv(module, cl)
        done += hookRealHeaders(module, cl)
        ensureBroker(module, cl)
        module.log(Log.INFO, TAG, "PddHooks installed: $done")
    }

    /**
     * 平板设备画像伪装（SpoofMyDevice 风格）——只换「设备类别」，不换「设备身份」。
     *
     * 为什么改 Build 静态字段、而不是 hook SystemProperties：
     *   PDD 读机型走的是 Java 层 `sget-object Landroid/os/Build;.MODEL`（classes6.dex 实测：
     *   com.xunmeng.pinduoduo.user_agent.c.c() 拼 WebView UA =
     *   "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + "; " + Build.MODEL +
     *   " Build/" + Build.ID + "; wv)"；PDDUserAgentConfig 拿 RELEASE/MODEL/ID/DISPLAY/FINGERPRINT
     *   去匹配 Network.special_webview_ua_list 等机型名单；kv2.d0 取屏幕尺寸），
     *   不是 SystemProperties.get（那是 native 方法，Xposed 挂不上，且改它还会波及 native 侧读取）。
     *   Build 的字段是 static final，字段读取本身无法 hook，只能反射直接改值。
     *
     * 调用方分支验证：受影响的两处调用方都只是字符串拼接 / TextUtils.equals 比较，写进去的都是
     *   非空 String，不改变返回类型与 null 语义，不会引入 NPE 或分支变化。
     *
     * 屏幕尺寸只填调用方传进来的 out 参数（Display.getRealSize / getRealMetrics），
     *   不动 Resources.getDisplayMetrics() 的实时 metrics，也不 hook Display.getMetrics ——
     *   后两者参与 PDD 的界面排版，改了会把 1080px 真机按 2560px 排版。
     *
     * 未做（风险大于收益，详见 DeviceProfile 注释）：
     *   - ANDROID_ID / TelephonyManager：PDD 的 device_id 由 gc2.c.D() 派生，改了等于换设备 → 54011；
     *   - Build.VERSION.RELEASE / SDK_INT：SDK_INT 会被内联，硬改 RELEASE 只会造出矛盾组合；
     *   - Configuration.smallestScreenWidthDp：参与布局分档，改了会切到平板布局。
     */
    private fun hookDeviceProfile(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        if (!DeviceProfile.SPOOF_ENABLED) {
            module.log(Log.INFO, TAG, "device profile spoof disabled")
            return out
        }
        // 1) Build 静态字段：必须在 PDD 业务类读它们之前完成（onPackageLoaded 早于 Application.onCreate）
        try {
            val fields = DeviceProfile.applyBuildFields()
            if (fields.isNotEmpty()) {
                out.add("Build(${fields.joinToString("/")})")
                module.log(Log.INFO, TAG, "device profile build fields: ${fields.joinToString(",")} err=${DeviceProfile.lastError} why=${DeviceProfile.lastWriteError}")
            } else {
                module.log(Log.WARN, TAG, "device profile: Build fields not rewritten")
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "device profile build spoof skipped: $t")
        }
        // 2) 屏幕尺寸：out 参数回填
        try {
            val m = android.view.Display::class.java.getDeclaredMethod(
                "getRealSize", android.graphics.Point::class.java,
            )
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val r = chain.proceed()
                try {
                    val p = chain.getArg(0) as? android.graphics.Point
                    val d = chain.getThisObject() as? android.view.Display
                    if (p != null) DeviceProfile.fillSize(p, d?.rotation ?: 0)
                } catch (_: Throwable) {
                }
                r
            }
            out.add("Display.getRealSize")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Display.getRealSize hook skipped: $t")
        }
        try {
            val m = android.view.Display::class.java.getDeclaredMethod(
                "getRealMetrics", android.util.DisplayMetrics::class.java,
            )
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val r = chain.proceed()
                try {
                    val dm = chain.getArg(0) as? android.util.DisplayMetrics
                    val d = chain.getThisObject() as? android.view.Display
                    if (dm != null) DeviceProfile.fillMetrics(dm, d?.rotation ?: 0)
                } catch (_: Throwable) {
                }
                r
            }
            out.add("Display.getRealMetrics")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Display.getRealMetrics hook skipped: $t")
        }
        return out
    }

    /**
     * Captures PDD's own standard request headers (ETag + lat) via tv1.d.e(true) and stores
     * them in the module config. The standalone signer needs the real ETag/lat, otherwise
     * login risk control rejects requests with 54011.
     */
    private fun hookDebugHeaders(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val cls = Class.forName("tv1.d", false, cl)
            val m = cls.getDeclaredMethod("e", Boolean::class.javaPrimitiveType)
            val last = java.util.concurrent.atomic.AtomicReference("")
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val r = chain.proceed()
                if (r is Map<*, *> && isMainProcess()) {
                    val etag = r["ETag"]?.toString().orEmpty()
                    val lat = r["lat"]?.toString().orEmpty()
                    if (etag.isNotEmpty() || lat.isNotEmpty()) {
                        val sig = "$etag|$lat"
                        if (last.getAndSet(sig) != sig) {
                            StoreClient.ingest(
                                com.crola.pickup.model.IngestPayload(app = APP, uid = "", etag = etag, lat = lat)
                            )
                        }
                        ensureDeviceId(module, cl)
                        ensureBroker(module, cl)
                    }
                }
                r
            }
            out.add("tv1.d.e(device)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "tv1.d.e hook skipped: $t")
        }
        return out
    }

    /**
     * Captures the full final header set PDD's own requests carry (User-Agent,
     * x-pdd-info, x-app-ui, anti-token, x-p-t/x-p1, Cookie ...) by hooking the
     * header-filling interceptor and reading the built Request. The standalone
     * signer reuses UA / x-pdd-info / x-app-ui verbatim.
     */
    private fun hookRealHeaders(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val interceptor = Class.forName("com.aimi.android.common.http.unity.internal.interceptor.e", false, cl)
            val arg0 = Class.forName("ov1.f", false, cl)
            val arg2 = Class.forName("okhttp3.d0\$a", false, cl)
            val m = interceptor.getDeclaredMethod("l", arg0, String::class.java, arg2)
            val last = java.util.concurrent.atomic.AtomicReference("")
            val known = java.util.concurrent.ConcurrentHashMap<String, String>()
            val dumped = java.util.concurrent.atomic.AtomicBoolean(false)
            val headersJsonRef = java.util.concurrent.atomic.AtomicReference("")
            val accessTokenRef = java.util.concurrent.atomic.AtomicReference("")
            val loginLogged = java.util.concurrent.atomic.AtomicBoolean(false)
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val r = chain.proceed()
                try {
                    val builder = chain.getArg(2)
                    val req = builder?.javaClass?.getMethod("b")?.invoke(builder)
                    val headers = req?.javaClass?.getMethod("e")?.invoke(req)
                    val text = headers?.toString().orEmpty()
                    if (text.isNotEmpty()) {
                        if (dumped.compareAndSet(false, true)) {
                            module.log(Log.INFO, TAG, "real headers dump: " + text.replace("\n", " | ").take(900))
                        }
                        for (line in text.split('\n')) {
                            val i = line.indexOf(':')
                            if (i <= 0) continue
                            val name = line.substring(0, i).trim()
                            val value = line.substring(i + 1).trim()
                            if (name in REAL_HEADERS && value.isNotEmpty()) known[name] = value
                        }
                        // One-shot dump of the app's own login/code-request headers for comparison
                        // with the standalone signer (54011 vs 54001 finding).
                        try {
                            val reqText = req?.toString().orEmpty()
                            if (reqText.contains("login", true) || reqText.contains("code/request", true) ||
                                reqText.contains("mobile/code", true) || reqText.contains("sigerus", true)
                            ) {
                                if (loginLogged.compareAndSet(false, true)) {
                                    module.log(Log.INFO, TAG, "login request: " + reqText.take(300))
                                    module.log(Log.INFO, TAG, "login headers: " + text.replace("\n", " | ").take(1600))
                                }
                            }
                        } catch (_: Throwable) {
                        }
                        val mainProc = isMainProcess()
                        val rawUa = known["User-Agent"].orEmpty()
                        val ua = if (isUsableAppUa(rawUa)) rawUa else ""
                        val info = known["x-pdd-info"].orEmpty()
                        val ui = known["x-app-ui"].orEmpty()
                        if (mainProc && (ua.isNotEmpty() || info.isNotEmpty() || ui.isNotEmpty())) {
                            val sig = "$ua|$info|$ui"
                            if (last.getAndSet(sig) != sig) {
                                StoreClient.ingest(
                                    com.crola.pickup.model.IngestPayload(
                                        app = APP, uid = "", ua = ua, xPddInfo = info, xAppUi = ui,
                                    )
                                )
                                module.log(Log.INFO, TAG, "headers captured ua=${ua.take(80)} info=${info.take(80)} ui=$ui")
                            }
                        }
                        // Static header blob for the standalone signer (main process only; never :titan).
                        if (mainProc) {
                            val stat = org.json.JSONObject()
                            for (k in STATIC_HEADERS) {
                                val v = known[k] ?: continue
                                if (k.equals("User-Agent", true) && !isUsableAppUa(v)) continue
                                if (v.isNotEmpty()) stat.put(k, v)
                            }
                            if (stat.length() >= 3) {
                                val js = stat.toString()
                                if (headersJsonRef.getAndSet(js) != js) {
                                    StoreClient.ingest(
                                        com.crola.pickup.model.IngestPayload(app = APP, uid = "", headersJson = js)
                                    )
                                }
                            }
                        }
                        val at = known["AccessToken"].orEmpty()
                        if (at.isNotEmpty() && accessTokenRef.getAndSet(at) != at) {
                            cachedToken = at
                            StoreClient.ingest(
                                com.crola.pickup.model.IngestPayload(app = APP, uid = "", accessToken = at)
                            )
                            module.log(Log.INFO, TAG, "AccessToken captured len=${at.length}")
                            // Bind AccessToken to the active account UID asynchronously on pddWorker
                            // so OkHttp interceptor threads never recurse into q1.e.X() or touch disk.
                            scheduleSessionSync(module, cachedUid, explicitToken = at)
                        }
                    }
                } catch (t: Throwable) {
                    module.log(Log.WARN, TAG, "header read failed: $t")
                }
                r
            }
            out.add("interceptor.e.l(headers)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "real headers hook skipped: $t")
        }
        // User-Agent is not present in the okhttp builder at the point above; capture it
        // whenever any code calls Request.Builder.header("User-Agent", value).
        try {
            val builderCls = Class.forName("okhttp3.d0\$a", false, cl)
            val setHeader = builderCls.getDeclaredMethod("f", String::class.java, String::class.java)
            val uaRef = java.util.concurrent.atomic.AtomicReference("")
            module.hook(setHeader).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val r = chain.proceed()
                try {
                    if (isMainProcess() && chain.getArg(0) == "User-Agent") {
                        val v = chain.getArg(1)?.toString().orEmpty()
                        if (isUsableAppUa(v) && uaRef.getAndSet(v) != v) {
                            StoreClient.ingest(
                                com.crola.pickup.model.IngestPayload(app = APP, uid = "", ua = v)
                            )
                            module.log(Log.INFO, TAG, "User-Agent captured: ${v.take(120)}")
                        }
                    }
                } catch (_: Throwable) {
                }
                r
            }
            out.add("d0.a.f(User-Agent)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "UA builder hook skipped: $t")
        }
        return out
    }

    private const val BROKER_ACTION = "io.github.ldxm666.parceldock.action.PDD_LOGIN_REQ"
    private const val BROKER_RESULT_KEY = "pdd_login_result"
    private const val SYNC_BROKER_RESULT_KEY = "pdd_sync_result"
    private val brokerStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var appCl: ClassLoader? = null

    /**
     * In-process PDD broker (main process only):
     *  - kind="api_sync": uses the user's own installed PDD process + SecureNative + live App
     *    AccessToken to pull unreceived/all orders, /order/{sn}/shipping, /api/express/cabinet/{sn}
     *    and trackbox packages automatically when standalone direct HTTP cannot reach PDD.
     *  - kind="sms"/"login": experimental login broker.
     */
    private fun ensureBroker(module: XposedModule, cl: ClassLoader) {
        appCl = cl
        if (!isMainProcess()) return
        if (!brokerStarted.compareAndSet(false, true)) return
        try {
            val ctx = StoreClient.context() ?: throw IllegalStateException("no context")
            val filter = android.content.IntentFilter(BROKER_ACTION)
            val receiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: android.content.Context, intent: android.content.Intent) {
                    val kind = intent.getStringExtra("kind") ?: "sms"
                    val mobile = intent.getStringExtra("mobile") ?: ""
                    val code = intent.getStringExtra("code") ?: ""
                    val reqId = intent.getStringExtra("id") ?: ""
                    val rawBody = intent.getStringExtra("body") ?: ""
                    val clean = intent.getBooleanExtra("clean", false)
                    module.log(Log.INFO, TAG, "broker request received kind=$kind")
                    Thread {
                        if (kind == "api_sync") {
                            val result = try {
                                brokerApiSync(module, ctx)
                            } catch (t: Throwable) {
                                "error=${t.javaClass.simpleName}:${t.message}"
                            }
                            module.log(Log.INFO, TAG, "broker api_sync finished: $result")
                            StoreClient.pushConfigValue(SYNC_BROKER_RESULT_KEY, "$reqId|$result")
                        } else {
                            val result = try {
                                brokerLogin(ctx, kind, mobile, code, rawBody, clean)
                            } catch (t: Throwable) {
                                "error=${t.javaClass.simpleName}:${t.message}"
                            }
                            module.log(Log.INFO, TAG, "broker request finished")
                            StoreClient.pushConfigValue(BROKER_RESULT_KEY, "$reqId|$result")
                        }
                    }.start()
                }
            }
            StoreClient.registerModuleReceiver(ctx, receiver, filter)
            module.log(Log.INFO, TAG, "login/sync broker registered")
        } catch (t: Throwable) {
            brokerStarted.set(false)
            module.log(Log.WARN, TAG, "login broker skipped: $t")
        }
    }

    /**
     * Calls the PDD app's own SecureNative (app class loader) from inside the PDD process.
     * Using the host app's own native library avoids version skew against newer PDD releases.
     */
    private fun appSecureCall(method: String, ctx: android.content.Context, arg: Any?, arg2: Any? = null): Any? {
        val cl = appCl ?: return null
        return try {
            val c = Class.forName("com.xunmeng.pinduoduo.secure.SecureNative", false, cl)
            when (method) {
                "o" -> c.getMethod("o", android.content.Context::class.java, java.lang.Long::class.java, String::class.java)
                    .invoke(null, ctx, arg, arg2)
                "b" -> c.getMethod("b", android.content.Context::class.java, java.lang.Long::class.java)
                    .invoke(null, ctx, arg)
                "sdr" -> c.getMethod("sdr", android.content.Context::class.java, java.util.Map::class.java)
                    .invoke(null, ctx, arg)
                else -> null
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun brokerApiSync(module: XposedModule, ctx: android.content.Context): String {
        val (uidRead, tokRead, _) = readAppSession(fallbackUid = cachedUid, allowInvokeX = true)
        val uid = uidRead.ifEmpty { cachedUid }
        val tok = tokRead.ifEmpty { cachedToken }.ifEmpty { StoreClient.remoteValue("pdd_access_token").trim() }
        if (tok.isEmpty()) return "no_token"
        val etag = StoreClient.remoteValue("pdd_etag").trim()
        val ts = pddRealTime()
        val anti = try {
            (appSecureCall("o", ctx, java.lang.Long.valueOf(ts), etag.ifEmpty { "dummy" }) as? String)
                ?.takeIf { it.isNotEmpty() }
                ?: (appSecureCall("b", ctx, java.lang.Long.valueOf(ts)) as? String)
                ?.takeIf { it.isNotEmpty() }
                ?: SecureNative.o(ctx, java.lang.Long.valueOf(ts), etag.ifEmpty { "dummy" })
        } catch (_: Throwable) {
            ""
        }
        val baseHeaders = LinkedHashMap<String, String>()
        baseHeaders["Content-Type"] = "application/json;charset=UTF-8"
        baseHeaders["Referer"] = "Android"
        baseHeaders["AccessToken"] = tok
        if (etag.isNotEmpty()) baseHeaders["ETag"] = etag
        StoreClient.remoteValue("pdd_lat").trim().takeIf { it.isNotEmpty() }?.let { baseHeaders["lat"] = it }
        val storedUa = StoreClient.remoteValue("pdd_ua").trim()
        baseHeaders["User-Agent"] = if (isUsableAppUa(storedUa)) storedUa else "Pinduoduo/8.28.0"
        baseHeaders["x-pdd-info"] = StoreClient.remoteValue("pdd_x_pdd_info").trim()
            .ifEmpty { "bold_free=&bold_product=&front=0&tz=&ccy=" }
        baseHeaders["x-app-ui"] = StoreClient.remoteValue("pdd_x_app_ui").trim().ifEmpty { "dm=light&zm=1" }
        if (anti.isNotEmpty()) baseHeaders["anti-token"] = anti

        fun httpCall(method: String, path: String, body: JSONObject?): Pair<Int, String> {
            val conn = (java.net.URL("https://api.pinduoduo.com" + path).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 10_000
                readTimeout = 15_000
                doOutput = body != null
            }
            return try {
                baseHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (body != null) {
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..399) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                code to text
            } catch (t: Throwable) {
                -1 to (t.message ?: t.javaClass.simpleName)
            } finally {
                conn.disconnect()
            }
        }

        val orderSns = LinkedHashSet<String>()
        var orderCount = 0
        for (tab in listOf("unreceived", "all")) {
            val body = JSONObject().apply {
                put("size", "20")
                put("offset", "0")
                put("type", tab)
                put("key_word", "")
                put("page_from", 0)
                put("front_env", 3)
                put("pay_extend_map", JSONObject())
                put("lego_cached_template", JSONObject())
                put("enabled_dark_mode", "2")
            }
            val (code, text) = httpCall("POST", "/api/aristotle/order_list_v4?type=$tab", body)
            if (code in 200..399 && text.startsWith("{")) {
                handle(module, "broker.orders.$tab", text)
                runCatching {
                    val root = JSONObject(text)
                    fun collectArr(arr: JSONArray?) {
                        if (arr == null) return
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            orderCount++
                            val sn = o.optString("order_sn").trim()
                            val completed = o.optInt("status", -1) == 4 || o.optInt("combined_order_status", -1) == 4
                            val hasHint = o.optJSONObject("express_hint")?.optString("message").orEmpty().isNotBlank()
                            if (sn.isNotEmpty() && (tab == "unreceived" || !completed || hasHint)) {
                                orderSns.add(sn)
                            }
                        }
                    }
                    collectArr(root.optJSONArray("orders"))
                    collectArr(root.optJSONObject("result")?.optJSONArray("orders"))
                    val tabs = root.optJSONObject("express_tab")?.optJSONArray("tab_list")
                    if (tabs != null) {
                        for (ti in 0 until tabs.length()) {
                            collectArr(tabs.optJSONObject(ti)?.optJSONArray("orders"))
                        }
                    }
                }
            }
        }
        var detailCount = 0
        for (sn in orderSns.take(15)) {
            val encSn = java.net.URLEncoder.encode(sn, "UTF-8")
            val encUid = java.net.URLEncoder.encode(uid, "UTF-8")
            val (sc, st) = httpCall("GET", "/order/$encSn/shipping?query_type=1&pdduid=$encUid", null)
            if (sc in 200..399 && st.startsWith("{")) {
                detailCount++
                handle(module, "broker.shipping", st)
            }
            val (cc, ct) = httpCall("GET", "/api/express/cabinet/$encSn?enabled_dark_mode=2", null)
            if (cc in 200..399 && ct.startsWith("{")) {
                handle(module, "broker.cabinet", ct)
            }
        }
        val (tc, tt) = httpCall("POST", "/api/express_trackbox/list/cabinet/package", JSONObject().put("entry_source", 1))
        if (tc in 200..399 && tt.startsWith("{")) handle(module, "broker.trackbox", tt)
        val (stc, stt) = httpCall(
            "POST",
            "/api/express_trackbox/station/package",
            JSONObject().put("entry_source", "APP").put("page", 1).put("size", 20),
        )
        if (stc in 200..399 && stt.startsWith("{")) handle(module, "broker.station", stt)
        return "ok orders=$orderCount active=${orderSns.size} details=$detailCount"
    }

    /** PDD's TimeStamp.getRealLocalTimeV2(): device time minus NTP compensation. */
    private fun pddRealTime(): Long {
        return try {
            val cl = appCl ?: return System.currentTimeMillis()
            val c = Class.forName("com.xunmeng.pinduoduo.basekit.util.TimeStamp", false, cl)
            (c.getMethod("getRealLocalTimeV2").invoke(null) as Number).toLong()
        } catch (_: Throwable) {
            System.currentTimeMillis()
        }
    }

    private fun brokerLogin(
        ctx: android.content.Context, kind: String, mobile: String, code: String,
        rawBody: String = "", clean: Boolean = false,
    ): String {
        val path: String
        val body: org.json.JSONObject
        if (kind == "login") {
            path = "/api/sigerus/login_mobile"
            body = org.json.JSONObject().apply {
                put("mobile", mobile)
                put("code", code)
                put("login_app_id", 5)
                put("is_force_login_slave_account", false)
                put("support_enhance_type", 3)
            }
        } else {
            path = "/api/sigerus/mobile/code/request"
            // Exact shape the app itself posts (captured 20:34 from PDD 8.28.0):
            // request_times, send_voice_code, mobile, touchevent, country_id, tel_code.
            body = org.json.JSONObject().apply {
                put("request_times", 1)
                put("send_voice_code", false)
                put("mobile", mobile)
                val te = com.crola.pickup.standalone.pdd.PddSigner.touchEvent()
                if (te.isNotEmpty()) put("touchevent", te)
                put("country_id", "1")
                put("tel_code", "86")
            }
        }
        val bodyBytes = if (rawBody.isNotEmpty()) rawBody.toByteArray(Charsets.UTF_8)
            else body.toString().toByteArray(Charsets.UTF_8)
        // PDD signs with TimeStamp.getRealLocalTimeV2() (NTP compensation), not raw device time.
        val ts = pddRealTime()
        val etag = StoreClient.remoteValue("pdd_etag")
        val anti = try {
            appSecureCall("b", ctx, java.lang.Long.valueOf(ts)) as? String
                ?: SecureNative.b(ctx, java.lang.Long.valueOf(ts))
        } catch (_: Throwable) {
            ""
        }
        val map = HashMap<String, Any?>()
        map["f"] = java.lang.Integer.valueOf(20)
        map["ul"] = path
        map["bd"] = bodyBytes
        map["st"] = ts.toString()
        map["et"] = etag
        map["ac"] = null
        map["ck"] = null
        val sdr: Map<*, *>? = try {
            (appSecureCall("sdr", ctx, map) as? Map<*, *>) ?: SecureNative.sdr(ctx, map)
        } catch (_: Throwable) {
            null
        }
        val h = LinkedHashMap<String, String>()
        h["Content-Type"] = "application/json;charset=UTF-8"
        h["Referer"] = "Android"
        StoreClient.remoteValue("pdd_lat").takeIf { it.isNotEmpty() }?.let { h["lat"] = it }
        etag.takeIf { it.isNotEmpty() }?.let { h["ETag"] = it }
        StoreClient.remoteValue("pdd_x_pdd_info").takeIf { it.isNotEmpty() }?.let { h["x-pdd-info"] = it }
        StoreClient.remoteValue("pdd_x_app_ui").takeIf { it.isNotEmpty() }?.let { h["x-app-ui"] = it }
        StoreClient.remoteValue("pdd_ua").takeIf { it.isNotEmpty() }?.let { h["User-Agent"] = it }
        if (!clean) {
            StoreClient.remoteValue("pdd_cookie").takeIf { it.isNotEmpty() }?.let { h["Cookie"] = it }
            StoreClient.remoteValue("pdd_access_token").takeIf { it.isNotEmpty() }?.let { h["AccessToken"] = it }
        }
        if (anti.isNotEmpty()) h["anti-token"] = anti
        if (sdr != null) {
            val sdrCode = (sdr["code"] as? Number)?.toInt() ?: -1
            val xp1 = if (sdrCode == 0) sdr["x-p1"]?.toString().orEmpty() else ""
            if (xp1.isNotEmpty()) h["x-p1"] = xp1
            val xpt = buildString {
                append("t=0")
                for (k in sdr.keys) {
                    val key = k?.toString() ?: continue
                    if (key.startsWith("x-p") && key.endsWith("-t")) {
                        append("&").append(key).append("=").append(sdr[k]?.toString() ?: "")
                    }
                }
            }
            h["x-p-t"] = xpt
        }
        try {
            val raw = StoreClient.remoteValue("pdd_headers")
            if (raw.isNotEmpty()) {
                val extra = org.json.JSONObject(raw)
                for (k in extra.keys()) {
                    if (k in h || k.equals("Cookie", true) || k.equals("AccessToken", true) ||
                        k.equals("anti-token", true) || k.equals("x-p-t", true) || k.equals("x-p1", true) ||
                        k.equals("ETag", true) || k.equals("lat", true)
                    ) continue
                    val v = extra.optString(k)
                    if (v.isNotEmpty()) h[k] = v
                }
            }
        } catch (_: Throwable) {
        }
        val r = com.crola.pickup.standalone.pdd.PddSigner.postRaw(path, bodyBytes, h)
        return "http=${r.code} antiLen=${anti.length} sdr=${sdr?.get("code")} body=${r.text.take(400)}"
    }

    /**
     * Captures the JSON body the app posts for login/code requests (HttpCall.Builder.params).
     * Needed to compare with the standalone body (the app also sends touchevent and maybe
     * request_times / ticket fields we did not reproduce).
     */
    private fun hookHttpParams(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val cls = Class.forName("com.aimi.android.common.http.HttpCall\$Builder", false, cl)
            val m = cls.getDeclaredMethod("params", String::class.java)
            val seen = java.util.concurrent.atomic.AtomicInteger(0)
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val r = chain.proceed()
                try {
                    val self = chain.getThisObject()
                    val url = self?.javaClass?.getField("url")?.get(self)?.toString().orEmpty()
                    if (url.contains("sigerus") || url.contains("login")) {
                        val body = chain.getArg(0)?.toString().orEmpty()
                        if (seen.incrementAndGet() <= 6) {
                            module.log(Log.INFO, TAG, "http params url=${url.take(120)} len=${body.length} body=${body.take(900)}")
                        }
                    }
                } catch (_: Throwable) {
                }
                r
            }
            out.add("HttpCall.Builder.params")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "http params hook skipped: $t")
        }
        return out
    }

    /**
     * Dumps the exact sdr input map the app passes for login/code requests
     * (f / ul / st / et / ac / ck) so the standalone signer can be matched field-by-field.
     */
    private fun hookSignInputs(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val cls = Class.forName("com.xunmeng.pinduoduo.secure.SecureNative", false, cl)
            val m = cls.getDeclaredMethod("sdr", android.content.Context::class.java, java.util.Map::class.java)
            val n = java.util.concurrent.atomic.AtomicInteger(0)
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                try {
                    val map = chain.getArg(1) as? Map<*, *>
                    val ul = map?.get("ul")?.toString().orEmpty()
                    val interesting = ul.contains("sigerus") || ul.contains("login")
                    if (n.incrementAndGet() <= 30 && interesting) {
                        val parts = ArrayList<String>()
                        for ((k, v) in map ?: emptyMap<String, Any?>()) {
                            val vs = when (v) {
                                null -> "null"
                                is ByteArray -> "bytes(${v.size})"
                                else -> v.toString().take(60)
                            }
                            parts.add("$k=$vs")
                        }
                        module.log(Log.INFO, TAG, "sdr input: " + parts.joinToString(" | ").take(700))
                        val bd = map?.get("bd") as? ByteArray
                        if (bd != null && bd.isNotEmpty()) {
                            module.log(Log.INFO, TAG, "sdr bd text: " + String(bd, Charsets.UTF_8).take(4000))
                        }
                    }
                } catch (_: Throwable) {
                }
                val ret = chain.proceed()
                try {
                    val outMap = ret as? Map<*, *>
                    if (outMap != null) {
                        val ul = outMap.entries.firstOrNull { it.key?.toString() == "x-p1" }
                        // Result map is small; log keys and short values (never the full x-p1).
                        val parts = outMap.entries.take(12).map {
                            "${it.key}=${it.value?.toString()?.take(40) ?: "null"}"
                        }
                        if (ul != null || outMap.isNotEmpty()) {
                            module.log(Log.INFO, TAG, "sdr output: " + parts.joinToString(" | ").take(400))
                        }
                    }
                } catch (_: Throwable) {
                }
                ret
            }
            out.add("SecureNative.sdr(inputs)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "sdr input hook skipped: $t")
        }
        return out
    }

    /**
     * Dumps the header map argument of mb2.h.O (the signing entry) before and after the
     * call, for login requests. Reveals the names of headers added before signing
     * (anti-token / x-p? / ...) so the standalone header set can be compared to the app.
     */
    private fun hookSignMap(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val cls = Class.forName("mb2.h", false, cl)
            val m = cls.getDeclaredMethod(
                "O", String::class.java, ByteArray::class.java, java.util.Map::class.java,
            )
            val n = java.util.concurrent.atomic.AtomicInteger(0)
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val url = chain.getArg(0) as? String ?: ""
                val map = chain.getArg(2) as? Map<*, *>
                val interesting = url.contains("sigerus") || url.contains("login")
                val before = if (interesting && n.incrementAndGet() <= 3) summarize(map) else null
                val captured = if (before != null) captureSignHeaders(map) else null
                val r = chain.proceed()
                try {
                    if (before != null) {
                        module.log(Log.INFO, TAG, "sign map before: $before")
                        module.log(Log.INFO, TAG, "sign map after: " + summarize(map))
                    }
                } catch (_: Throwable) {
                }
                if (captured != null && interesting) {
                    val (ua, headers) = captured
                    StoreClient.ingest(
                        com.crola.pickup.model.IngestPayload(
                            app = APP, uid = "", ua = ua, headersJson = headers,
                        )
                    )
                    module.log(
                        Log.INFO, TAG,
                        "sign headers ingested uaLen=${ua.length} headersLen=${headers.length}",
                    )
                }
                r
            }
            out.add("mb2.h.O(map)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "sign map hook skipped: $t")
        }
        return out
    }

    /** Real UA + the app's signing-time header set (minus per-request signature headers). */
    private fun captureSignHeaders(map: Map<*, *>?): Pair<String, String>? {
        if (map == null) return null
        val ua = map.entries.firstOrNull {
            it.key?.toString()?.equals("user-agent", true) == true
        }?.value?.toString().orEmpty()
        val json = JSONObject()
        for ((k, v) in map) {
            val name = k?.toString() ?: continue
            val low = name.lowercase()
            if (low == "anti-token" || low == "x-p-t" || low == "x-p1" || low == "x-p-t ") continue
            if (v is String && v.isNotEmpty() && name.length < 40) json.put(name, v)
        }
        val headers = if (json.length() >= 3) json.toString() else ""
        if (ua.isEmpty() && headers.isEmpty()) return null
        return ua to headers
    }

    private fun summarize(map: Map<*, *>?): String {
        if (map == null) return "null"
        return map.entries.joinToString(" | ") { e ->
            val v = e.value
            val vs = when (v) {
                null -> "null"
                is String -> if (v.length > 80) "str(${v.length})=${v.take(120)}" else v
                else -> v.javaClass.simpleName
            }
            "${e.key}=$vs"
        }.take(2600)
    }

    private val STATIC_HEADERS = listOf(
        "User-Agent", "x-pdd-info", "x-app-ui", "X-PDD-QUERIES", "accept-language",
        "x-client-language", "x-client-region", "p-appname", "p-mediainfo",
    )

    private val REAL_HEADERS = setOf(
        "User-Agent", "x-pdd-info", "x-app-ui", "anti-token", "x-p-t", "x-p1", "Cookie",
        "lat", "ETag", "AccessToken", "Accept-Language", "x-app-lang", "p-proc",
        "X-PDD-QUERIES", "accept-language", "x-client-language", "x-client-region",
        "p-appname", "p-mediainfo", "x-yak-llt", "p-proc-time",
    )

    /**
     * Captures the login-environment values the real PDD app sends, for the standalone
     * SMS login (which otherwise gets 54011 from risk control):
     *  - device_id = MD5Utils.digest(gc2.c.D(ctx, "com.xunmeng.pinduoduo.login.mvp.LoginPresenter"))
     *  - Cookie header from PDD's cookie jar (api_uid / acid / JSESSIONID ...)
     *  - ETag / lat from tv1.d.e(true) (done in hookDebugHeaders)
     */
    private fun hookDeviceEnv(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val httpUrlCls = Class.forName("okhttp3.HttpUrl", false, cl)
            val storeCls = Class.forName("hn0.a", false, cl)
            val m = storeCls.getDeclaredMethod("m", httpUrlCls)
            val last = java.util.concurrent.atomic.AtomicReference("")
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val r = chain.proceed()
                if (r is List<*>) {
                    val url = chain.getArg(0)?.toString().orEmpty()
                    if (url.contains("pinduoduo.com") || url.contains("yangkeduo.com")) {
                        // The jar returns a per-domain subset; merge names so a later
                        // partial list (e.g. api_uid only) never drops acid/JSESSIONID.
                        mergeCookies(r)
                        val cookie = buildCookieHeader()
                        if (cookie.isNotEmpty() && last.getAndSet(cookie) != cookie) {
                            StoreClient.ingest(
                                com.crola.pickup.model.IngestPayload(app = APP, uid = "", cookie = cookie)
                            )
                            module.log(Log.INFO, TAG, "cookie captured names=${cookie.split("; ").map { it.substringBefore("=") }}")
                        }
                    }
                }
                r
            }
            out.add("cookie.store")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "cookie store hook skipped: $t")
        }
        return out
    }

    private val deviceIdAttempts = java.util.concurrent.atomic.AtomicInteger(0)

    /** Runs after app init (first request); retries a few times while PDD is still booting. */
    private fun ensureDeviceId(module: XposedModule, cl: ClassLoader) {
        if (deviceIdAttempts.get() >= 5) return
        val id = captureDeviceId(module, cl)
        if (id != null) {
            if (deviceIdAttempts.getAndSet(5) < 5) {
                StoreClient.ingest(
                    com.crola.pickup.model.IngestPayload(app = APP, uid = "", deviceId = id)
                )
                module.log(Log.INFO, TAG, "device_id captured len=${id.length}")
            }
        } else {
            deviceIdAttempts.incrementAndGet()
        }
    }

    /** Computes the real PDD device_id inside the PDD process (returns null when unavailable). */
    private fun captureDeviceId(module: XposedModule, cl: ClassLoader): String? {
        return try {
            val ctx = StoreClient.context() ?: return null
            val gc = Class.forName("gc2.c", false, cl)
            val d = gc.getDeclaredMethod("D", android.content.Context::class.java, String::class.java)
            val raw = d.invoke(null, ctx, "com.xunmeng.pinduoduo.login.mvp.LoginPresenter") as? String
            if (raw.isNullOrEmpty()) return null
            val md5 = Class.forName("com.xunmeng.pinduoduo.basekit.commonutil.MD5Utils", false, cl)
            val digest = md5.getDeclaredMethod("digest", String::class.java)
            (digest.invoke(null, raw) as? String)?.takeIf { it.isNotEmpty() }
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "device_id capture failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /** Non-sensitive cookies only; tokens/uid cookies stay out of module config. */
    private val COOKIE_ALLOW = setOf(
        "api_uid", "acid", "JSESSIONID", "pdd_vds", "language", "currency", "region",
    )

    private val cookieMap = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun mergeCookies(list: List<*>) {
        for (c in list) {
            if (c == null) continue
            val name = field(c, "a")
            val value = field(c, "b")
            if (name.isEmpty() || value.isEmpty() || name !in COOKIE_ALLOW) continue
            cookieMap[name] = value
        }
    }

    private fun buildCookieHeader(): String {
        val sb = StringBuilder()
        for (name in COOKIE_ALLOW) {
            val value = cookieMap[name] ?: continue
            if (sb.isNotEmpty()) sb.append("; ")
            sb.append(name).append('=').append(value)
        }
        return sb.toString()
    }

    private val lastPddIdentityRef = java.util.concurrent.atomic.AtomicReference("")

    private fun handle(module: XposedModule, source: String, text: String) {
        val hasIdentity = text.contains("identification_code")
        if (!hasIdentity && !com.crola.pickup.core.JsonScan.looksInteresting(text)) return
        val run = {
            if (hasIdentity) capturePassiveIdentityCode(module, text)
            Capture.onJson(APP, source, text) { msg -> module.log(Log.INFO, TAG, msg) }
        }
        val onMain = try {
            android.os.Looper.getMainLooper().isCurrentThread
        } catch (_: Throwable) {
            false
        }
        if (onMain) {
            pddWorker.execute {
                try {
                    run()
                } catch (_: Throwable) {
                }
            }
        } else {
            run()
        }
    }

    /** Passively captures PDD's outbound identity barcode from trackbox responses (never logs code). */
    private fun capturePassiveIdentityCode(module: XposedModule, text: String) {
        try {
            val root = JSONObject(text)
            val res = root.optJSONObject("result") ?: root
            val code = res.optString("identification_code", "").trim()
            if (code.length in 10..64 && lastPddIdentityRef.getAndSet(code) != code) {
                val expireMills = res.optLong("expire_mills", 600_000L).coerceIn(60_000L, 3_600_000L)
                val meta = JSONObject()
                    .put("identificationCode", code)
                    .put("expireMills", expireMills)
                    .toString()
                StoreClient.ingest(
                    com.crola.pickup.model.IngestPayload(app = APP, uid = "", pddIdentityJson = meta)
                )
                module.log(Log.INFO, TAG, "pdd identity code captured passively len=${code.length}")
            }
        } catch (_: Throwable) {
        }
    }

    private fun hookCallbacks(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        val cls = try {
            Class.forName(CB_CLASS, false, cl)
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "CommonCallback missing: $t")
            return out
        }
        val seen = java.util.concurrent.atomic.AtomicInteger(0)
        for (name in arrayOf("parseResponseString", "parseResponseStringWrapper")) {
            try {
                val m = cls.getDeclaredMethod(name, String::class.java)
                module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val s = chain.getArg(0) as? String
                    if (s != null) {
                        if (seen.incrementAndGet() <= 4) {
                            module.log(Log.INFO, TAG, "cb.$name seen len=${s.length} head=${s.take(100).replace('\n', ' ')}")
                        }
                        handle(module, "callback.$name", s)
                    }
                    chain.proceed()
                }
                out.add("cb.$name")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "hook CommonCallback.$name skipped: $t")
            }
        }
        return out
    }

    private fun hookGson(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val g = Class.forName("com.google.gson.Gson", false, cl)
            try {
                val mType = g.getDeclaredMethod("fromJson", String::class.java, java.lang.reflect.Type::class.java)
                module.hook(mType).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val s = chain.getArg(0) as? String
                    if (s != null && s.length < 1_500_000) handle(module, "gson.fromJson(T)", s)
                    val ret = chain.proceed()
                    inspectModelResult(module, ret)
                    ret
                }
                out.add("gson.fromJson(String,Type)")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "Gson(String,Type) hook skipped: $t")
            }
            try {
                val mClass = g.getDeclaredMethod("fromJson", String::class.java, Class::class.java)
                module.hook(mClass).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val s = chain.getArg(0) as? String
                    if (s != null && s.length < 1_500_000) handle(module, "gson.fromJson(C)", s)
                    val ret = chain.proceed()
                    inspectModelResult(module, ret)
                    ret
                }
                out.add("gson.fromJson(String,Class)")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "Gson(String,Class) hook skipped: $t")
            }
            // Also catch Reader-based Gson deserialization AFTER Gson populates POJO fields (never consumes Reader).
            try {
                val mReader = g.getDeclaredMethod("fromJson", java.io.Reader::class.java, java.lang.reflect.Type::class.java)
                module.hook(mReader).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val ret = chain.proceed()
                    inspectModelResult(module, ret)
                    ret
                }
                out.add("gson.fromJson(Reader,Type)")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "Gson(Reader,Type) hook skipped: $t")
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "Gson hook skipped: $t")
        }
        return out
    }

    private val inJsonHook = object : ThreadLocal<Boolean>() {
        override fun initialValue(): Boolean = false
    }

    /**
     * Ultra-cheap selective JSONObject(String) hook for PDD endpoints that bypass CommonCallback/Gson
     * (e.g. Lego / trackbox / express_trackbox H5 bridges). Only parses when logistics keywords appear,
     * with a ThreadLocal guard to prevent recursion when JsonScan constructs JSONObject.
     */
    private fun hookJsonObject(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val ctor = JSONObject::class.java.getDeclaredConstructor(String::class.java)
            module.hook(ctor).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                if (inJsonHook.get() != true) {
                    val s = chain.getArg(0) as? String
                    if (s != null && s.length in 32..1_500_000 && looksLikePddLogisticsJson(s)) {
                        inJsonHook.set(true)
                        try {
                            handle(module, "json.ctor", s)
                        } finally {
                            inJsonHook.set(false)
                        }
                    }
                }
                chain.proceed()
            }
            out.add("JSONObject(String)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "JSONObject hook skipped: $t")
        }
        return out
    }

    private fun looksLikePddLogisticsJson(s: String): Boolean =
        s.contains("\"pick_code\"") ||
            s.contains("\"verify_code\"") ||
            s.contains("\"sign_code\"") ||
            s.contains("\"pickupCodeTip\"") ||
            s.contains("\"combine_track_list\"") ||
            s.contains("\"package_list\"") ||
            s.contains("\"package_out_list\"") ||
            s.contains("\"cabinet_info\"") ||
            s.contains("\"identification_code\"") ||
            s.contains("\"express_hint\"") ||
            s.contains("\"ertracking_number\"") ||
            (s.contains("\"tracking_number\"") && (s.contains("\"traces\"") || s.contains("\"shipping_name\"") || s.contains("\"station")))

    /** Inspects deserialized PDD express POJOs AFTER Gson finishes populating their fields. */
    private fun inspectModelResult(module: XposedModule, obj: Any?) {
        if (obj == null) return
        val name = obj.javaClass.name
        if (name != SEND_INFO && name != CABINET_RESULT && name != NEW_SHIPPING) return
        try {
            if (name == NEW_SHIPPING) {
                val tn = field(obj, "trackingNumber")
                val cab = rawField(obj, "cabinetInfo")
                val cabCode = if (cab != null) field(cab, "code") else ""
                if (tn.isEmpty() && cabCode.isEmpty()) return
                val o = JSONObject()
                if (tn.isNotEmpty()) o.put("tracking_number", tn)
                val carrier = field(obj, "shippingName")
                if (carrier.isNotEmpty()) o.put("shipping_name", carrier)
                val orderSn = field(obj, "orderSn")
                if (orderSn.isNotEmpty()) o.put("order_sn", orderSn)
                val phone = field(obj, "phone")
                if (phone.isNotEmpty()) o.put("phone", phone)
                if (cab != null) {
                    val co = JSONObject()
                    if (cabCode.isNotEmpty()) co.put("verify_code", cabCode)
                    val addr = field(cab, "address")
                    if (addr.isNotEmpty()) co.put("cabinet_address", addr)
                    val vnAddr = field(cab, "vnCabinetAddress")
                    if (vnAddr.isNotEmpty()) co.put("vn_cabinet_address", vnAddr)
                    val vn = field(cab, "virtualNumber")
                    if (vn.isNotEmpty()) co.put("virtual_number", vn)
                    if (co.length() > 0) o.put("cabinet_info", co)
                }
                val signInfo = rawField(obj, "signCodeInfo")
                if (signInfo != null) {
                    val sc = field(signInfo, "f31630a").ifEmpty { field(signInfo, "signCode") }
                    if (sc.isNotEmpty()) o.put("sign_code_info", JSONObject().put("sign_code", sc))
                }
                val tracesObj = rawField(obj, "traces") as? List<*>
                if (!tracesObj.isNullOrEmpty()) {
                    val arr = JSONArray()
                    for (tr in tracesObj.take(3)) {
                        if (tr == null) continue
                        val to = JSONObject()
                        val tag = field(tr, "statusTag").ifEmpty { field(tr, "status") }
                        val info = field(tr, "info")
                        val time = field(tr, "time")
                        if (tag.isNotEmpty()) to.put("statusTag", tag)
                        if (info.isNotEmpty()) to.put("info", info)
                        if (time.isNotEmpty()) to.put("time", time)
                        if (to.length() > 0) arr.put(to)
                    }
                    if (arr.length() > 0) o.put("traces", arr)
                }
                handle(module, "model.NewShipping", JSONObject().put("shipping", o).toString())
            } else if (name == SEND_INFO) {
                val code = field(obj, "code")
                if (code.isNotEmpty()) {
                    val o = JSONObject()
                    o.put("verify_code", code)
                    val vn = field(obj, "virtualNumber")
                    if (vn.isNotEmpty()) o.put("virtual_number", vn)
                    val vnAddr = field(obj, "vnCabinetAddress")
                    if (vnAddr.isNotEmpty()) o.put("vn_cabinet_address", vnAddr)
                    val addr = field(obj, "address")
                    if (addr.isNotEmpty()) o.put("cabinet_address", addr)
                    handle(module, "model.CabinetSendInfo", JSONObject().put("cabinet_info", o).toString())
                }
            } else {
                val code = field(obj, "code")
                if (code.isNotEmpty()) {
                    val o = JSONObject()
                    o.put("code", code)
                    val addr = field(obj, "address")
                    if (addr.isNotEmpty()) o.put("address", addr)
                    val company = field(obj, "companyName")
                    if (company.isNotEmpty()) o.put("companyName", company)
                    val tip = field(obj, "pickupCodeTip")
                    if (tip.isNotEmpty()) o.put("pickupCodeTip", tip)
                    val contact = field(obj, "contactPhone")
                    if (contact.isNotEmpty()) o.put("contactPhone", contact)
                    val st = field(obj, "status")
                    if (st.isNotEmpty()) o.put("status", st)
                    handle(module, "model.CabinetInfo.Result", JSONObject().put("result", o).toString())
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun hookCard(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        try {
            val cls = Class.forName(CARD_HOLDER, false, cl)
            val m = cls.getDeclaredMethod("i2", JSONArray::class.java)
            module.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                val arr = chain.getArg(0) as? JSONArray
                if (arr != null) handle(module, "card.i2", arr.toString())
                chain.proceed()
            }
            out.add("card.i2(JSONArray)")
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "pickup card hook skipped: $t")
        }
        return out
    }

    private fun hookAccount(module: XposedModule, cl: ClassLoader): List<String> {
        val out = ArrayList<String>()
        val logger: (String) -> Unit = { msg -> module.log(Log.INFO, TAG, msg) }
        val userCls = try {
            Class.forName(PDD_USER, false, cl)
        } catch (t: Throwable) {
            module.log(Log.WARN, TAG, "PDD user class missing: $t")
            null
        }
        var xMethod: java.lang.reflect.Method? = null
        val dMethod = try {
            userCls?.getDeclaredMethod("D")
        } catch (_: Throwable) {
            null
        }
        val rMethod = try {
            userCls?.getDeclaredMethod("R")
        } catch (_: Throwable) {
            null
        }
        userDMethod = dMethod
        userRMethod = rMethod
        if (userCls != null) {
            try {
                val x = userCls.getDeclaredMethod("X")
                xMethod = x
                userXMethod = x
                // HOT PATH (called thousands of times/sec on PDD's main thread after login):
                // NEVER call userXMethod / readPinUserFile / IPC synchronously here! Only
                // observe uid changes in O(1) memory and hand off session sync to pddWorker.
                module.hook(x).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val r = chain.proceed()
                    val uid = r as? String
                    if (!uid.isNullOrEmpty() && uid != cachedUid && inSessionRead.get() != true) {
                        cachedUid = uid
                        scheduleSessionSync(module, uid)
                    }
                    r
                }
                out.add("q1.e.X()")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "q1.e.X hook skipped: $t")
            }
            try {
                val j = userCls.getDeclaredMethod(
                    "j",
                    String::class.java, String::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
                )
                module.hook(j).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val r = chain.proceed()
                    // (access_token, uid, uin, login_time, bool) — never log access_token.
                    val tokenArg = (chain.getArg(0) as? String).orEmpty().trim()
                    val uidArg = (chain.getArg(1) as? String).orEmpty().trim()
                    val uinArg = (chain.getArg(2) as? String).orEmpty().trim()
                    val uid = uidArg.ifEmpty { cachedUid }.ifEmpty { uinArg }
                    if (uid.isNotEmpty()) cachedUid = uid
                    if (tokenArg.isNotEmpty()) cachedToken = tokenArg
                    if (uid.isNotEmpty() || tokenArg.isNotEmpty()) {
                        scheduleSessionSync(module, uid, explicitToken = tokenArg)
                    }
                    r
                }
                out.add("q1.e.j(login)")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "q1.e.j hook skipped: $t")
            }
        }
        // Account supplier: pure lock-free in-memory read (never recurses into q1.e.X() or does
        // disk I/O on caller threads).
        Capture.accountSupplier = {
            val uid = cachedUid
            if (uid.isEmpty()) null else AccountInfo(APP, uid, cachedNick, "")
        }
        // Proactive startup sync: after PDD finishes boot, read the logged-in account + live App
        // AccessToken on pddWorker and push to ParcelDock (zero kickout, zero main-thread work).
        StoreClient.addAppReadyListener {
            pddWorker.execute {
                try {
                    Thread.sleep(1500L)
                    syncSessionNow(module, fallbackUid = cachedUid, explicitToken = cachedToken, allowInvokeX = true)
                } catch (_: Throwable) {
                }
            }
        }
        out.add("pddSession.proactive")
        return out
    }

    private fun scheduleSessionSync(module: XposedModule, fallbackUid: String, explicitToken: String = "") {
        pddWorker.execute {
            try {
                syncSessionNow(
                    module = module,
                    fallbackUid = fallbackUid,
                    explicitToken = explicitToken,
                    allowInvokeX = fallbackUid.isEmpty() && cachedUid.isEmpty(),
                )
            } catch (_: Throwable) {
            }
        }
    }

    private fun syncSessionNow(
        module: XposedModule,
        fallbackUid: String,
        explicitToken: String = "",
        allowInvokeX: Boolean = false,
    ) {
        val logger: (String) -> Unit = { msg -> module.log(Log.INFO, TAG, msg) }
        val (uid, tokRead, nick) = readAppSession(fallbackUid = fallbackUid, allowInvokeX = allowInvokeX)
        val effUid = uid.ifEmpty { fallbackUid }.ifEmpty { cachedUid }
        val effTok = explicitToken.ifEmpty { tokRead }.ifEmpty { cachedToken }
        if (effUid.isNotEmpty()) cachedUid = effUid
        if (effTok.isNotEmpty()) cachedToken = effTok
        if (nick.isNotEmpty()) cachedNick = nick
        if (effUid.isNotEmpty()) {
            Capture.onAccount(APP, effUid, cachedNick, "", logger = logger)
            if (effTok.isNotEmpty()) {
                Capture.onCredential(APP, effUid, effTok, "pdd_access_token", logger)
            }
        }
    }

    /**
     * Reads `(uid, accessToken, nickname)` from PDD's in-memory `q1.e` (`D()` / `R()`, and `X()`
     * ONLY when [allowInvokeX] is true and guarded against re-entrancy), falling back to
     * plaintext `pinUserFile` only when memory lacks uid or token.
     */
    private fun readAppSession(
        fallbackUid: String = "",
        allowInvokeX: Boolean = false,
    ): Triple<String, String, String> {
        if (inSessionRead.get() == true) {
            return Triple(fallbackUid.ifEmpty { cachedUid }, cachedToken, cachedNick)
        }
        inSessionRead.set(true)
        return try {
            var uid = fallbackUid.ifEmpty { cachedUid }
            if (uid.isEmpty() && allowInvokeX) {
                uid = try {
                    (userXMethod?.invoke(null) as? String).orEmpty().trim()
                } catch (_: Throwable) {
                    ""
                }
            }
            var tok = try {
                (userDMethod?.invoke(null) as? String).orEmpty().trim()
            } catch (_: Throwable) {
                ""
            }
            val nick = try {
                (userRMethod?.invoke(null) as? String).orEmpty().trim()
            } catch (_: Throwable) {
                ""
            }
            if (uid.isEmpty() || tok.isEmpty()) {
                val pinData = readPinUserFile()
                if (uid.isEmpty()) uid = pinData?.first.orEmpty()
                if (tok.isEmpty()) tok = pinData?.second.orEmpty()
            }
            Triple(uid, tok, nick)
        } finally {
            inSessionRead.set(false)
        }
    }

    /** Reads PDD's plaintext pinUserFile ({access_token, uid, uin}) from inside the app process. */
    private fun readPinUserFile(): Pair<String, String>? {
        return try {
            val ctx = StoreClient.context() ?: return null
            val f = java.io.File(ctx.filesDir, "pinUserFile")
            if (!f.exists() || f.length() > 4096) return null
            val o = org.json.JSONObject(f.readText())
            val token = o.optString("access_token")
            val uid = o.optString("uid")
            if (token.isEmpty()) null else (uid to token)
        } catch (_: Throwable) {
            null
        }
    }

    private fun rawField(obj: Any, name: String): Any? {
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return null
    }

    private fun field(obj: Any, name: String): String = rawField(obj, name)?.toString() ?: ""
}
