package com.crola.pickup.standalone.pdd

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Resources
import android.content.ContentResolver
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.xunmeng.pinduoduo.secure.SE
import com.xunmeng.pinduoduo.secure.SecureNative
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

/**
 * Standalone probe: load PDD's libpdd_secure.so inside com.crola.pickup and call the
 * native signer (o / E / sdr), then compare login API responses with/without headers.
 * Not an Xposed entry point.
 */
class PddProbeActivity : Activity() {

    private lateinit var output: TextView
    private val sb = StringBuilder()

    private class FakePkgContext(base: Context) : ContextWrapper(base) {
        override fun getPackageName(): String = "com.xunmeng.pinduoduo"
        override fun getOpPackageName(): String = "com.xunmeng.pinduoduo"
        override fun getApplicationContext(): Context = this
    }

    private inner class LoggingContext(base: Context) : ContextWrapper(base) {
        private fun t(name: String) {
            log("  CTX.$name")
        }

        override fun getPackageName(): String {
            t("getPackageName")
            return "com.xunmeng.pinduoduo"
        }

        override fun getOpPackageName(): String {
            t("getOpPackageName")
            return "com.xunmeng.pinduoduo"
        }

        override fun getApplicationContext(): Context {
            t("getApplicationContext")
            return this
        }

        override fun getFilesDir(): File {
            t("getFilesDir")
            return super.getFilesDir()
        }

        override fun getCacheDir(): File {
            t("getCacheDir")
            return super.getCacheDir()
        }

        override fun getPackageManager(): PackageManager {
            t("getPackageManager")
            return super.getPackageManager()
        }

        override fun getApplicationInfo(): ApplicationInfo {
            t("getApplicationInfo")
            return super.getApplicationInfo()
        }

        override fun getContentResolver(): ContentResolver {
            t("getContentResolver")
            return super.getContentResolver()
        }

        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            t("getSharedPreferences($name)")
            return super.getSharedPreferences(name, mode)
        }

        override fun getSystemService(name: String): Any? {
            t("getSystemService($name)")
            return super.getSystemService(name)
        }

        override fun getResources(): Resources {
            t("getResources")
            return super.getResources()
        }

        override fun getAssets(): AssetManager {
            t("getAssets")
            return super.getAssets()
        }

        override fun getClassLoader(): ClassLoader {
            t("getClassLoader")
            return super.getClassLoader()
        }

        override fun getPackageCodePath(): String {
            t("getPackageCodePath")
            return super.getPackageCodePath()
        }

        override fun getPackageResourcePath(): String {
            t("getPackageResourcePath")
            return super.getPackageResourcePath()
        }

        override fun checkPermission(perm: String, pid: Int, uid: Int): Int {
            t("checkPermission($perm)")
            return super.checkPermission(perm, pid, uid)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val rerun = Button(this).apply { text = "重新探测 / Re-run" }
        output = TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(24, 24, 24, 24)
        }
        root.addView(rerun)
        root.addView(ScrollView(this).apply { addView(output) })
        setContentView(root)
        rerun.setOnClickListener {
            sb.setLength(0)
            output.text = ""
            Thread { runProbe() }.start()
        }
        if (intent?.getBooleanExtra("cnprobe", false) == true) {
            Thread { runCainiaoProbe() }.start()
            return
        }
        Thread { runProbe() }.start()
    }

    /** Module-app -> Cainiao in-app MTOP broker end-to-end check (`--ez cnprobe true`). */
    private fun runCainiaoProbe() {
        log("=== cnprobe start ===")
        val r = try {
            com.crola.pickup.standalone.cainiao.CainiaoMtopBridge.fetchIdentityCode(applicationContext)
        } catch (t: Throwable) {
            log("cnprobe exception ${t.javaClass.simpleName}: ${t.message}")
            return
        }
        if (r == null) {
            log("cnprobe timeout (Cainiao app not alive? broadcast receiver not registered)")
        } else {
            val code = com.crola.pickup.store.PickupDb.get(applicationContext)
                .getConfig("cainiao_identity_code")
            log("cnprobe ret=${r.ret} via=${r.via} idcodeLen=${code.length} raw=${r.raw.take(300)}")
        }
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        runOnUiThread {
            sb.append(line).append('\n')
            output.text = sb.toString()
        }
    }

    private fun preview(s: String?): String {
        if (s == null) return "null"
        val head = s.take(120).replace("\n", "\\n").replace("\r", "\\r")
        return "len=${s.length} val=$head"
    }

    private fun previewAny(v: Any?): String = when (v) {
        null -> "null"
        is ByteArray -> "byte[${v.size}] " + preview(String(v, Charsets.ISO_8859_1))
        is String -> preview(v)
        is Map<*, *> -> "map[" + v.entries.joinToString(", ") { "${it.key}=${previewAny(it.value)}" } + "]"
        else -> "${v.javaClass.name} $v"
    }

    private fun timed(label: String, block: () -> Any?): Any? {
        val t0 = System.nanoTime()
        return try {
            val r = block()
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            log("$label ok ${"%.1f".format(ms)}ms ${previewAny(r)}")
            r
        } catch (t: Throwable) {
            val ms = (System.nanoTime() - t0) / 1_000_000.0
            log("$label EX ${"%.1f".format(ms)}ms ${t.javaClass.name}: ${t.message}")
            Log.e(TAG, "$label stack", t)
            null
        }
    }

    private fun charsetOf(s: String): String {
        val chars = s.toSet()
        val ascii = chars.all { it.code in 0x20..0x7e }
        val hex = s.isNotEmpty() && s.all { it in "0123456789abcdefABCDEF" }
        val b64 = s.isNotEmpty() && s.all { it.isLetterOrDigit() || it in "+/=_-" }
        return "ascii=$ascii hex=$hex b64like=$b64 charset=${chars.size}"
    }

    private fun runProbe() {
        log("=== PddProbe start ${System.currentTimeMillis()} ===")
        val ctx: Context = applicationContext
        val accessToken = intent?.getStringExtra("access_token") ?: ""
        val focus = intent?.getBooleanExtra("focus", false) == true
        log("accessToken supplied=${accessToken.isNotEmpty()}")
        log("app=${ctx.packageName} pkg=${ctx.applicationInfo.nativeLibraryDir}")

        // 1) load libraries
        for (name in listOf("c++_shared", "pdd_secure")) {
            try {
                System.loadLibrary(name)
                log("loadLibrary($name) OK")
            } catch (t: Throwable) {
                log("loadLibrary($name) FAIL ${t.javaClass.name}: ${t.message}")
                Log.e(TAG, "loadLibrary $name", t)
            }
        }
        try {
            Class.forName("com.xunmeng.pinduoduo.secure.SecureNative")
            log("SecureNative class init OK")
        } catch (t: Throwable) {
            log("SecureNative class init FAIL ${t.javaClass.name}: ${t.message}")
            Log.e(TAG, "clinit", t)
            return
        }

        // 2) inputs
        val androidId = Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: ""
        val uuid = UUID.randomUUID().toString()
        val ts = System.currentTimeMillis()
        log("ts=$ts androidId=$androidId uuid=$uuid")

        // 3) short anti-token (o), twice, two device ids
        val o1 = timed("o(androidId)#1") { SecureNative.o(ctx, ts, androidId) }
        val o2 = timed("o(androidId)#2") { SecureNative.o(ctx, ts, androidId) }
        if (o1 is String && o2 is String) {
            log("o same=${o1 == o2} ${charsetOf(o1)}")
        }
        val o3 = timed("o(uuid)") { SecureNative.o(ctx, ts, uuid) }
        val o4 = timed("o(empty)") { SecureNative.o(ctx, ts, "") }

        // 4) long anti-token (E -> b -> DeviceNative.info2), twice
        val e1 = timed("E#1") { SecureNative.E(ctx, ts) }
        val e2 = timed("E#2") { SecureNative.E(ctx, ts) }
        if (e1 is String && e2 is String) {
            log("E same=${e1 == e2} ${charsetOf(e1)}")
        }
        val e3 = timed("E(ts+1000)") { SecureNative.E(ctx, ts + 1000) }

        // 5) sdr(ctx, map): map is mb2.x0.d(): f=20, ul=path, bd=body, st=ts, et=etag
        // PDD calls SecureNative.w() (SE.it) lazily from a()/n()/i()/j() before signing.
        timed("SecureNative.w()") { SecureNative.w(); "void" }
        val path = "/api/sigerus/login_mobile"
        val body = "{}".toByteArray(Charsets.UTF_8)
        fun sdrMap(etag: String): HashMap<String, Any?> = hashMapOf(
            "f" to 20,
            "ul" to path,
            "bd" to body,
            "st" to ts.toString(),
            "et" to etag,
            "ac" to null,
            "ck" to null,
        )
        val s1 = timed("sdr#1") { SecureNative.sdr(ctx, sdrMap(androidId)) }
        val s2 = timed("sdr#2") { SecureNative.sdr(ctx, sdrMap(androidId)) }
        val s3 = timed("sdr(uuid etag)") { SecureNative.sdr(ctx, sdrMap(uuid)) }
        val s4 = timed("sdr(empty etag)") { SecureNative.sdr(ctx, sdrMap("")) }
        val s5 = timed("sdr(no ac/ck)") {
            SecureNative.sdr(ctx, hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts.toString(), "et" to androidId))
        }
        val s6 = timed("sdr(empty ac/ck)") {
            SecureNative.sdr(ctx, hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts.toString(), "et" to androidId, "ac" to "", "ck" to ""))
        }
        timed("SE.us()") { SE.us() }
        timed("SE.wtp()") { SE.wtp() }
        timed("SecureNative.itst()") { SecureNative.itst(); "void" }
        timed("SecureNative.itst2()") { SecureNative.itst2(); "void" }
        timed("SE.it(self pkg)") { SE.it(packageName); "void" }
        timed("SE.us() after self it") { SE.us() }
        timed("SE.wtp() after self it") { SE.wtp() }
        timed("SecureNative.rs()") { SecureNative.rs() }
        timed("SecureNative.gvv()") { SecureNative.gvv() }
        timed("SecureNative.s(0)") { SecureNative.s(0) }
        fun codeOf(label: String, m: Map<String, Any?>, c: Context = ctx) {
            timed(label) {
                val r = SecureNative.sdr(c, HashMap(m))
                val code = (r as? Map<*, *>)?.get("code")
                "code=$code keys=${(r as? Map<*, *>)?.keys}"
            }
        }
        if (!focus) {
            codeOf("sdr(et=dummy)", hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts.toString(), "et" to "dummy"))
            codeOf("sdr(st=Long)", hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts, "et" to androidId))
            timed("sdr(logging map)") {
                val lm = LoggingMap(
                    hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts.toString(), "et" to androidId, "ac" to null, "ck" to null),
                )
                SecureNative.sdr(ctx, lm)
            }
            codeOf("sdr(ac/ck values)", hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts.toString(), "et" to androidId, "ac" to "ac-value", "ck" to "ck-value"))
            codeOf("sdr(no et)", hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts.toString()))
            codeOf("sdr(full url)", hashMapOf("f" to 20, "ul" to "https://api.pinduoduo.com$path", "bd" to body, "st" to ts.toString(), "et" to androidId))
            codeOf(
                "sdr(fake pkg)",
                hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts.toString(), "et" to androidId),
                FakePkgContext(ctx),
            )
            codeOf(
                "sdr(logging ctx)",
                hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts.toString(), "et" to androidId),
                LoggingContext(ctx),
            )
            codeOf("sdr(after self it)", hashMapOf("f" to 20, "ul" to path, "bd" to body, "st" to ts.toString(), "et" to androidId))
            for (fv in intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 12, 13, 15, 16, 20, 21, 22, 23)) {
                codeOf("sdr(f=$fv)", hashMapOf("f" to fv, "ul" to path, "bd" to body, "st" to ts.toString(), "et" to androidId))
            }
            if (s1 is Map<*, *> && s2 is Map<*, *>) {
                log("sdr same=${s1 == s2} keys=${s1.keys}")
            }
        }
        val sdrResult = s1 as? Map<*, *>
        val sdrHeaders = sdrResult?.entries?.associate { it.key.toString() to (it.value?.toString() ?: "") } ?: emptyMap()
        // Real header construction per mb2.x0.c / mb2.x0.e:
        //   x-p-t = "t=<sdr elapsed ms>" + "&" + every x-p*-t map entry
        //   x-p1  = map["x-p1"] (only when x-p1-error == 0)
        val sdrRealStart = android.os.SystemClock.elapsedRealtime()
        val sdrRealMap = SecureNative.sdr(ctx, sdrMap(androidId)) as? Map<*, *>
        val sdrRealElapsed = android.os.SystemClock.elapsedRealtime() - sdrRealStart
        val xpT = buildString {
            append("t=").append(sdrRealElapsed)
            sdrRealMap?.forEach { (k, v) ->
                val key = k?.toString() ?: ""
                if (key.startsWith("x-p") && key.endsWith("-t")) {
                    append("&").append(key).append("=").append(v?.toString() ?: "")
                }
            }
        }
        val xp1 = sdrRealMap?.get("x-p1")?.toString() ?: ""
        val sdrRealCode = sdrRealMap?.get("code")?.toString() ?: "null"
        log("sdr real code=$sdrRealCode xp1Len=${xp1.length} xpT=$xpT")

        // 6) HTTP comparison: same body, different headers
        val antiShort = o1 as? String ?: ""
        val antiLong = e1 as? String ?: ""
        val baseHeaders = linkedMapOf(
            "Content-Type" to "application/json;charset=UTF-8",
            "Referer" to "Android",
            "ETag" to androidId,
            "x-pdd-info" to "bold_free=&bold_product=&front=0&tz=&ccy=",
            "x-app-ui" to "dm=light&zm=1",
            "Accept-Language" to "zh-CN",
            "User-Agent" to "Pinduoduo/8.28.0",
        )
        fun httpCall(label: String, method: String, callPath: String, bodyText: String, extra: Map<String, String>) {
            val url = URL("https://api.pinduoduo.com$callPath")
            val conn = url.openConnection() as HttpURLConnection
            try {
                conn.requestMethod = method
                conn.connectTimeout = 15000
                conn.readTimeout = 15000
                conn.doOutput = method != "GET"
                baseHeaders.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (accessToken.isNotEmpty()) conn.setRequestProperty("AccessToken", accessToken)
                extra.forEach { (k, v) -> if (v.isNotEmpty()) conn.setRequestProperty(k, v) }
                if (method != "GET") conn.outputStream.use { it.write(bodyText.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val text = (if (code in 200..399) conn.inputStream else conn.errorStream)
                    ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                log("HTTP $label status=$code body=${text.take(1000)}")
            } catch (t: Throwable) {
                log("HTTP $label EX ${t.javaClass.name}: ${t.message}")
                Log.e(TAG, "http $label", t)
            } finally {
                conn.disconnect()
            }
        }

        fun http(label: String, extra: Map<String, String>) {
            httpCall(label, "POST", path, "{}", extra)
        }

        http("baseline", emptyMap())
        if (antiShort.isNotEmpty()) http("anti-short", mapOf("anti-token" to antiShort))
        if (antiLong.isNotEmpty()) http("anti-long", mapOf("anti-token" to antiLong))
        if (antiShort.isNotEmpty()) {
            val signed = linkedMapOf("anti-token" to antiShort)
            signed.putAll(sdrHeaders.filterKeys { it.startsWith("x-p") })
            http("anti-short+sdr", signed)
        }
        if (antiLong.isNotEmpty()) {
            val signed = linkedMapOf("anti-token" to antiLong)
            signed.putAll(sdrHeaders.filterKeys { it.startsWith("x-p") })
            http("anti-long+sdr", signed)
        }
        if (xp1.isNotEmpty()) {
            http("sdr-real", mapOf("x-p-t" to xpT, "x-p1" to xp1))
            if (antiShort.isNotEmpty()) {
                http(
                    "anti-short+sdr-real",
                    mapOf("anti-token" to antiShort, "x-p-t" to xpT, "x-p1" to xp1),
                )
            }
            if (antiLong.isNotEmpty()) {
                http(
                    "anti-long+sdr-real",
                    mapOf("anti-token" to antiLong, "x-p-t" to xpT, "x-p1" to xp1),
                )
            }
            http("x-p1-only", mapOf("x-p1" to xp1))
            http("x-p-t-only", mapOf("x-p-t" to xpT))
        } else {
            log("sdr real produced no x-p1 (code=$sdrRealCode)")
        }

        if (focus) {
            // 8) Login protocol with signed headers. Placeholder test phone/code only.
            val fakePhone = "13800138000"
            log("touchevent len=${PddSigner.touchEvent().length}")
            val fakeCode = "123456"
            val smsBody = "{\"mobile\":\"$fakePhone\"}".toByteArray(Charsets.UTF_8)
            val smsSigned = PddSigner.sign(
                ctx, "/api/sigerus/mobile/code/request", smsBody, longAntiToken = true,
            )
            log(
                "login-sign sms code=${smsSigned.code} elapsed=${smsSigned.elapsedMs} " +
                    "xpt=${smsSigned.xpt} xp1Len=${smsSigned.xp1.length} " +
                    "antiLen=${smsSigned.antiToken.length} " +
                    "cookieLen=${PddSigner.deviceCookie(ctx).length} " +
                    "deviceIdLen=${PddSigner.deviceId(ctx).length} err=${smsSigned.error}"
            )
            val smsHeaders = PddSigner.headers(
                ctx, "/api/sigerus/mobile/code/request", smsBody, longAntiToken = true,
            )
            log(
                "login-headers sms keys=${smsHeaders.keys} xpt=${smsHeaders["x-p-t"]} " +
                    "xp1Len=${smsHeaders["x-p1"]?.length ?: 0} " +
                    "antiLen=${smsHeaders["anti-token"]?.length ?: 0} " +
                    "cookieLen=${smsHeaders["Cookie"]?.length ?: 0} " +
                    "latLen=${smsHeaders["lat"]?.length ?: 0} etag=${smsHeaders["ETag"]}"
            )
            val sms = PddLogin.requestSmsCode(ctx, fakePhone)
            log(
                "login sms fake=$fakePhone ok=${sms.ok} http=${sms.httpCode} ret=${sms.ret} " +
                    "msg=${sms.msg} mobileId=${sms.mobileId} verify=${sms.verifyAuthToken?.take(16)} " +
                    "raw=${sms.raw.take(500)}"
            )
            // 8b) Variant matrix: isolate which header/body piece the server rejects.
            val vBody = JSONObject().apply {
                put("mobile", fakePhone)
                put("device_id", PddSigner.deviceId(ctx).ifEmpty { "0" })
                put("fuzzy_mobile", "138****8000")
            }.toString().toByteArray(Charsets.UTF_8)
            val vh = PddSigner.headers(ctx, "/api/sigerus/mobile/code/request", vBody, longAntiToken = true)
            val variants = linkedMapOf(
                "full" to vh,
                "no-anti" to (vh - "anti-token"),
                "no-xp1" to (vh - "x-p1"),
                "no-xp" to (vh - "x-p1" - "x-p-t"),
                "no-cookie" to (vh - "Cookie"),
                "no-anti-no-xp" to (vh - "anti-token" - "x-p1" - "x-p-t"),
            )
            for ((name, hdrs) in variants) {
                val r = PddSigner.postRaw("/api/sigerus/mobile/code/request", vBody, hdrs)
                log("variant $name http=${r.code} body=${r.text.take(160)}")
            }
            // Variant "app-min": exactly the headers the real app sends on its own
            // code/request (captured 20:31 from PDD 8.28.0): no anti-token, no x-p-t/x-p1,
            // no Cookie, no AccessToken, no User-Agent.
            val appMin = linkedMapOf(
                "ETag" to (vh["ETag"] ?: ""),
                "Referer" to "Android",
                "lat" to (vh["lat"] ?: ""),
                "Content-Type" to "application/json;charset=UTF-8",
                "p-appname" to "pinduoduo",
                "p-proc-time" to "30673",
                "x-pdd-info" to (vh["x-pdd-info"] ?: ""),
                "X-PDD-QUERIES" to (vh["X-PDD-QUERIES"] ?: ""),
                "accept-language" to "zh-CN",
                "x-app-ui" to (vh["x-app-ui"] ?: ""),
                "x-client-language" to "zh",
                "x-client-region" to "1",
                "p-proc" to "main",
                "p-mediainfo" to "player=2.1.0&rtc=1.0.0&av1=1",
                "x-b3-ptracer" to "hctrue2f4b79614bb14313bbdb72cf04",
            )
            val appMinR = PddSigner.postRaw("/api/sigerus/mobile/code/request?pdduid=", vBody, appMin)
            log("variant app-min http=${appMinR.code} body=${appMinR.text.take(160)}")
            val te = PddSigner.touchEvent()
            val teBody = JSONObject().apply {
                put("mobile", fakePhone)
                put("device_id", PddSigner.deviceId(ctx).ifEmpty { "0" })
                put("fuzzy_mobile", "138****8000")
                if (te.isNotEmpty()) put("touchevent", te)
            }.toString().toByteArray(Charsets.UTF_8)
            val appMinTeR = PddSigner.postRaw("/api/sigerus/mobile/code/request?pdduid=", teBody, appMin)
            log("variant app-min-te http=${appMinTeR.code} body=${appMinTeR.text.take(160)}")
            // Exact body captured from the app's own 立即登录 (20:34):
            // request_times, send_voice_code, mobile, touchevent, country_id, tel_code.
            // No device_id / fuzzy_mobile in the app's actual request.
            val appBody = JSONObject().apply {
                put("request_times", 1)
                put("send_voice_code", false)
                put("mobile", fakePhone)
                put("touchevent", PddSigner.touchEvent())
                put("country_id", "1")
                put("tel_code", "86")
            }.toString().toByteArray(Charsets.UTF_8)
            val appBodyH = PddSigner.headers(ctx, "/api/sigerus/mobile/code/request", appBody, longAntiToken = true)
            val appBodyR = PddSigner.postRaw("/api/sigerus/mobile/code/request?pdduid=", appBody, appBodyH)
            log("variant app-body http=${appBodyR.code} body=${appBodyR.text.take(160)}")
            val appBodyMinR = PddSigner.postRaw("/api/sigerus/mobile/code/request?pdduid=", appBody, appMin)
            log("variant app-body-min http=${appBodyMinR.code} body=${appBodyMinR.text.take(160)}")
            // Short anti-token (SecureNative.o) instead of long (E/b): login may be in
            // anti_token_list2_new (nv1.d.j) which uses the short form.
            val shortH = PddSigner.headers(
                ctx, "/api/sigerus/mobile/code/request", appBody, longAntiToken = false,
            )
            val shortR = PddSigner.postRaw("/api/sigerus/mobile/code/request?pdduid=", appBody, shortH)
            log("variant short-anti http=${shortR.code} antiLen=${shortH["anti-token"]?.length ?: 0} body=${shortR.text.take(160)}")
            // Transport experiment: same body/headers through OkHttp (HTTP/2 capable).
            val okR = PddSigner.postOkHttp("/api/sigerus/mobile/code/request?pdduid=", appBody, appBodyH)
            log("variant okhttp http=${okR.code} body=${okR.text.take(160)}")
            val okMinR = PddSigner.postOkHttp("/api/sigerus/mobile/code/request?pdduid=", appBody, appMin)
            log("variant okhttp-appmin http=${okMinR.code} body=${okMinR.text.take(160)}")
            // The app's signed body also carries a "fingerprint" field (SecureNative key/data blob),
            // added by the HTTP layer after HttpCall.Builder.params (captured via SecureNative.sdr).
            // Probe takes it from the intent extra "fp" (raw JSON string) for comparison.
            val fp = intent?.getStringExtra("fp").orEmpty()
            if (fp.isNotEmpty()) {
                val fpBody = JSONObject().apply {
                    put("request_times", 1)
                    put("send_voice_code", false)
                    put("mobile", fakePhone)
                    put("touchevent", PddSigner.touchEvent())
                    put("country_id", "1")
                    put("tel_code", "86")
                    put("fingerprint", fp)
                    put("app_version", "8.28.0")
                    put("channel", "xm")
                    put("platform", "2")
                }.toString().toByteArray(Charsets.UTF_8)
                val fpH = PddSigner.headers(ctx, "/api/sigerus/mobile/code/request", fpBody, longAntiToken = true)
                val fpR = PddSigner.postRaw("/api/sigerus/mobile/code/request?pdduid=", fpBody, fpH)
                log("variant fingerprint http=${fpR.code} body=${fpR.text.take(160)}")
                val fpMinR = PddSigner.postRaw("/api/sigerus/mobile/code/request?pdduid=", fpBody, appMin)
                log("variant fingerprint-min http=${fpMinR.code} body=${fpMinR.text.take(160)}")
            }
            // Replay the app's exact signed body bytes (touchevent+fingerprint+app_version...).
            val rawBody = intent?.getStringExtra("body").orEmpty()
            if (rawBody.isNotEmpty()) {
                val bytes = rawBody.toByteArray(Charsets.UTF_8)
                val rawH = PddSigner.headers(
                    ctx, "/api/sigerus/mobile/code/request", bytes, longAntiToken = true,
                )
                val rawR = PddSigner.postRaw("/api/sigerus/mobile/code/request?pdduid=", bytes, rawH)
                log("variant rawbody http=${rawR.code} body=${rawR.text.take(160)}")
            }
            // App's signing-time header set (pdd_headers) + fresh signature, but WITHOUT the
            // Cookie / AccessToken extras that the app's login request never sends.
            val noCkH = vh - "Cookie" - "AccessToken"
            val noCkR = PddSigner.postRaw("/api/sigerus/mobile/code/request?pdduid=", appBody, noCkH)
            log("variant final-nocookie http=${noCkR.code} body=${noCkR.text.take(160)}")
            val badBody = JSONObject().apply {
                put("mobile", "123"); put("device_id", PddSigner.deviceId(ctx)); put("fuzzy_mobile", "123")
            }.toString().toByteArray(Charsets.UTF_8)
            val badH = PddSigner.headers(ctx, "/api/sigerus/mobile/code/request", badBody, longAntiToken = true)
            val bad = PddSigner.postRaw("/api/sigerus/mobile/code/request", badBody, badH)
            log("variant bad-mobile http=${bad.code} body=${bad.text.take(160)}")
            // body with request_times/send_voice_code, like sp1.q with this.D=true
            val voiceBody = JSONObject().apply {
                put("mobile", fakePhone); put("device_id", PddSigner.deviceId(ctx))
                put("fuzzy_mobile", "138****8000"); put("request_times", 1); put("send_voice_code", false)
            }.toString().toByteArray(Charsets.UTF_8)
            val voiceH = PddSigner.headers(ctx, "/api/sigerus/mobile/code/request", voiceBody, longAntiToken = true)
            val voice = PddSigner.postRaw("/api/sigerus/mobile/code/request", voiceBody, voiceH)
            log("variant voice-body http=${voice.code} body=${voice.text.take(160)}")

            val loginBody = "{\"mobile\":\"$fakePhone\",\"code\":\"$fakeCode\"}".toByteArray(Charsets.UTF_8)
            val loginSigned = PddSigner.sign(
                ctx, "/api/sigerus/login_mobile", loginBody, longAntiToken = true,
            )
            log(
                "login-sign login code=${loginSigned.code} elapsed=${loginSigned.elapsedMs} " +
                    "xpt=${loginSigned.xpt} xp1Len=${loginSigned.xp1.length} " +
                    "antiLen=${loginSigned.antiToken.length} " +
                    "cookieLen=${PddSigner.deviceCookie(ctx).length} " +
                    "deviceIdLen=${PddSigner.deviceId(ctx).length} err=${loginSigned.error}"
            )
            val loginHeaders = PddSigner.headers(
                ctx, "/api/sigerus/login_mobile", loginBody, longAntiToken = true,
            )
            log(
                "login-headers login keys=${loginHeaders.keys} xpt=${loginHeaders["x-p-t"]} " +
                    "xp1Len=${loginHeaders["x-p1"]?.length ?: 0} " +
                    "antiLen=${loginHeaders["anti-token"]?.length ?: 0} " +
                    "cookieLen=${loginHeaders["Cookie"]?.length ?: 0} " +
                    "latLen=${loginHeaders["lat"]?.length ?: 0} etag=${loginHeaders["ETag"]}"
            )
            val login = PddLogin.login(ctx, fakePhone, fakeCode)
            log(
                "login login fake=$fakePhone code=$fakeCode ok=${login.ok} http=${login.httpCode} " +
                    "ret=${login.ret} msg=${login.msg} uid=${login.uid} " +
                    "tokenLen=${login.accessToken?.length ?: 0} verify=${login.verifyAuthToken?.take(16)} " +
                    "raw=${login.raw.take(500)}"
            )
            log("=== PddProbe focus done ===")
            return
        }

        // 7) express endpoints with the real PDD AccessToken (read from pinUserFile, read-only).
        //    Login-path sdr failed, so these carry anti-token only.
        if (accessToken.isNotEmpty()) {
            httpCall("express-list baseline", "POST", "/api/express/ship_info/list/all", "{\"source\":\"CHAT\"}", emptyMap())
            if (antiShort.isNotEmpty()) {
                httpCall("express-list anti-short", "POST", "/api/express/ship_info/list/all", "{\"source\":\"CHAT\"}", mapOf("anti-token" to antiShort))
            }
            if (antiLong.isNotEmpty()) {
                httpCall("express-list anti-long", "POST", "/api/express/ship_info/list/all", "{\"source\":\"CHAT\"}", mapOf("anti-token" to antiLong))
            }
            httpCall("cabinet baseline", "GET", "/api/express/cabinet/1", "", emptyMap())
            if (antiShort.isNotEmpty()) {
                httpCall("cabinet anti-short", "GET", "/api/express/cabinet/1", "", mapOf("anti-token" to antiShort))
            }
            httpCall("track baseline", "GET", "/api/express/track/latest", "", emptyMap())
            if (antiShort.isNotEmpty()) {
                httpCall("track anti-short", "GET", "/api/express/track/latest", "", mapOf("anti-token" to antiShort))
            }
        }
        log("=== PddProbe done ===")
    }

    companion object {
        private const val TAG = "PddProbe"
    }
}
