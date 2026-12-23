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
    private const val SEND_INFO = "com.xunmeng.pinduoduo.express.entry.NewShipping\$CabinetSendInfo"
    private const val CABINET_RESULT = "com.xunmeng.pinduoduo.express.entry.CabinetInfo\$Result"
    private const val CARD_HOLDER = "qx1.o"
    private const val PDD_USER = "q1.e"

    fun install(module: XposedModule, cl: ClassLoader) {
        val done = ArrayList<String>()
        done += hookCallbacks(module, cl)
        done += hookGson(module, cl)
        done += hookJsonObject(module, cl)
        done += hookCard(module, cl)
        done += hookAccount(module, cl)
        done += hookDebugHeaders(module, cl)
        done += hookDeviceEnv(module, cl)
        done += hookRealHeaders(module, cl)
        done += hookHttpParams(module, cl)
        done += hookSignInputs(module, cl)
        done += hookSignMap(module, cl)
        ensureBroker(module, cl)
        module.log(Log.INFO, TAG, "PddHooks installed: $done")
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
                if (r is Map<*, *>) {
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
                        val ua = known["User-Agent"].orEmpty()
                        val info = known["x-pdd-info"].orEmpty()
                        val ui = known["x-app-ui"].orEmpty()
                        if (info.isNotEmpty() || ui.isNotEmpty()) {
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
                        // Static header blob for the standalone signer.
                        val stat = org.json.JSONObject()
                        for (k in STATIC_HEADERS) {
                            val v = known[k] ?: continue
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
                        val at = known["AccessToken"].orEmpty()
                        if (at.isNotEmpty() && accessTokenRef.getAndSet(at) != at) {
                            StoreClient.ingest(
                                com.crola.pickup.model.IngestPayload(app = APP, uid = "", accessToken = at)
                            )
                            module.log(Log.INFO, TAG, "AccessToken captured len=${at.length}")
                            // Also bind AccessToken to the active account UID from pinUserFile so
                            // ParcelDock immediately gets a full PDD credential even without manual login.
                            readPinUserFile()?.let { (fileUid, fileTok) ->
                                val effTok = fileTok.ifEmpty { at }
                                if (fileUid.isNotEmpty() && effTok.isNotEmpty()) {
                                    Capture.onAccount(APP, fileUid, logger = { msg -> module.log(Log.INFO, TAG, msg) })
                                    Capture.onCredential(APP, fileUid, effTok, "pdd_access_token") { msg ->
                                        module.log(Log.INFO, TAG, msg)
                                    }
                                }
                            }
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
                    if (chain.getArg(0) == "User-Agent") {
                        val v = chain.getArg(1)?.toString().orEmpty()
                        if (v.isNotEmpty() && uaRef.getAndSet(v) != v) {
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
    private val brokerStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var appCl: ClassLoader? = null

    /**
     * Experimental login broker: the module app broadcasts a code/login request and this
     * PDD-process receiver performs it with PDD's own Context + native SecureNative
     * (anti-token/sdr generated in the real PDD process instead of com.crola.pickup).
     * Result is written to config pdd_login_result as "<requestId>|http=... body=...".
     */
    private fun ensureBroker(module: XposedModule, cl: ClassLoader) {
        appCl = cl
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
                    module.log(Log.INFO, TAG, "broker recv id=$reqId kind=$kind mobile=$mobile rawLen=${rawBody.length} clean=$clean")
                    Thread {
                        val result = try {
                            brokerLogin(ctx, kind, mobile, code, rawBody, clean)
                        } catch (t: Throwable) {
                            "error=${t.javaClass.simpleName}:${t.message}"
                        }
                        module.log(Log.INFO, TAG, "broker result id=$reqId $result")
                        StoreClient.pushConfigValue(BROKER_RESULT_KEY, "$reqId|$result")
                    }.start()
                }
            }
            try {
                val m = android.content.Context::class.java.getMethod(
                    "registerReceiver",
                    android.content.BroadcastReceiver::class.java,
                    android.content.IntentFilter::class.java,
                    Int::class.javaPrimitiveType,
                )
                m.invoke(ctx, receiver, filter, 2) // RECEIVER_EXPORTED
            } catch (t: Throwable) {
                ctx.registerReceiver(receiver, filter)
            }
            module.log(Log.INFO, TAG, "login broker registered")
        } catch (t: Throwable) {
            brokerStarted.set(false)
            module.log(Log.WARN, TAG, "login broker skipped: $t")
        }
    }

    /**
     * Calls the PDD app's own SecureNative (app class loader) from inside the PDD process.
     * The module's stub copy is a different Class with the same name; its native calls return
     * a 475-char anti-token while the app's own returns 495 — so the app class must be used
     * wherever the process has it (broker path).
     */
    private fun appSecureCall(method: String, ctx: android.content.Context, arg: Any?): Any? {
        val cl = appCl ?: return null
        return try {
            val c = Class.forName("com.xunmeng.pinduoduo.secure.SecureNative", false, cl)
            when (method) {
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
        "x-client-language", "x-client-region", "p-proc", "p-appname", "p-mediainfo",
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
        if (text.contains("identification_code")) {
            capturePassiveIdentityCode(module, text)
        }
        Capture.onJson(APP, source, text) { msg -> module.log(Log.INFO, TAG, msg) }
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
            s.contains("\"pickupCodeTip\"") ||
            s.contains("\"combine_track_list\"") ||
            s.contains("\"package_list\"") ||
            s.contains("\"package_out_list\"") ||
            s.contains("\"cabinet_info\"") ||
            s.contains("\"identification_code\"") ||
            (s.contains("\"tracking_number\"") && s.contains("\"traces\""))

    /** Inspects deserialized PDD cabinet POJOs AFTER Gson finishes populating their fields. */
    private fun inspectModelResult(module: XposedModule, obj: Any?) {
        if (obj == null) return
        val name = obj.javaClass.name
        if (name != SEND_INFO && name != CABINET_RESULT) return
        try {
            if (name == SEND_INFO) {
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
        val rMethod = try {
            userCls?.getDeclaredMethod("R")
        } catch (_: Throwable) {
            null
        }
        if (userCls != null) {
            try {
                val x = userCls.getDeclaredMethod("X")
                xMethod = x
                module.hook(x).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept { chain ->
                    val r = chain.proceed()
                    val uid = r as? String
                    if (!uid.isNullOrEmpty()) {
                        Capture.onAccount(APP, uid, logger = logger)
                        readPinUserFile()?.let { (fileUid, token) ->
                            val effUid = fileUid.ifEmpty { uid }
                            if (token.isNotEmpty()) Capture.onCredential(APP, effUid, token, "pdd_access_token", logger)
                        }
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
                    val uidArg = chain.getArg(1) as? String
                    val uinArg = chain.getArg(2) as? String
                    var uid = uidArg ?: ""
                    if (uid.isEmpty()) {
                        uid = try {
                            (xMethod?.invoke(null) as? String) ?: ""
                        } catch (_: Throwable) {
                            ""
                        }
                    }
                    if (uid.isEmpty()) uid = uinArg ?: ""
                    if (uid.isNotEmpty()) {
                        Capture.onAccount(APP, uid, logger = logger)
                        // access_token is arg 0 of j(access_token, uid, uin, login_time, z).
                        val token = chain.getArg(0) as? String
                        if (!token.isNullOrEmpty()) {
                            Capture.onCredential(APP, uid, token, "pdd_access_token", logger)
                        }
                    }
                    r
                }
                out.add("q1.e.j(login)")
            } catch (t: Throwable) {
                module.log(Log.WARN, TAG, "q1.e.j hook skipped: $t")
            }
        }
        // Account supplier: read uid/nickname lazily whenever a response is captured,
        // falling back to plaintext pinUserFile when q1.e.X() is unavailable or changes.
        Capture.accountSupplier = {
            try {
                val pinData = readPinUserFile()
                val uid = ((xMethod?.invoke(null) as? String).orEmpty()).ifEmpty { pinData?.first.orEmpty() }
                val nick = try {
                    (rMethod?.invoke(null) as? String) ?: ""
                } catch (_: Throwable) {
                    ""
                }
                if (pinData != null) {
                    val (fileUid, token) = pinData
                    val effUid = fileUid.ifEmpty { uid }
                    if (effUid.isNotEmpty() && token.isNotEmpty()) {
                        Capture.onCredential(APP, effUid, token, "pdd_access_token", logger)
                    }
                }
                if (uid.isEmpty()) null else AccountInfo(APP, uid, nick, "")
            } catch (_: Throwable) {
                null
            }
        }
        // Proactive startup sync: as soon as PDD's Application context is ready, push the logged-in
        // account + pinUserFile AccessToken to ParcelDock immediately so Hook-only users get full
        // parcel sync even without manually logging into PDD inside ParcelDock.
        StoreClient.addAppReadyListener {
            Thread {
                try {
                    Thread.sleep(1200L)
                    val pinData = readPinUserFile()
                    val uidFromMethod = try {
                        (xMethod?.invoke(null) as? String).orEmpty()
                    } catch (_: Throwable) {
                        ""
                    }
                    val nick = try {
                        (rMethod?.invoke(null) as? String).orEmpty()
                    } catch (_: Throwable) {
                        ""
                    }
                    val uid = uidFromMethod.ifEmpty { pinData?.first.orEmpty() }
                    val token = pinData?.second.orEmpty()
                    if (uid.isNotEmpty()) {
                        Capture.onAccount(APP, uid, nick, "", logger)
                        if (token.isNotEmpty()) {
                            Capture.onCredential(APP, uid, token, "pdd_access_token", logger)
                        }
                    }
                } catch (_: Throwable) {
                }
            }.start()
        }
        out.add("pinUserFile.proactive")
        return out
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

    private fun field(obj: Any, name: String): String {
        var c: Class<*>? = obj.javaClass
        while (c != null) {
            try {
                val f = c.getDeclaredField(name)
                f.isAccessible = true
                return f.get(obj)?.toString() ?: ""
            } catch (_: NoSuchFieldException) {
                c = c.superclass
            }
        }
        return ""
    }
}
