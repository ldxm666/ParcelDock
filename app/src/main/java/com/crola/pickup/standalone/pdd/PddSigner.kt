package com.crola.pickup.standalone.pdd

import android.content.Context
import android.os.SystemClock
import com.xunmeng.pinduoduo.secure.SecureNative
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/**
 * PDD request signing for the standalone module.
 *
 * Mirrors mb2.h.O / mb2.x0:
 *   - anti-token = SecureNative.o(ctx, ts, deviceId) (short) or
 *     SecureNative.E(ctx, ts) (long; used by login/code-request endpoints in
 *     PDD's anti_token_list_new).
 *   - sdr map: f=20, ul=URI.getPath(), bd=body bytes, st=timestamp string,
 *     et=ETag/androidId, ac=null, ck=null.
 *   - x-p-t = "t=<elapsed ms>" + every x-p*-t map entry as "&key=value".
 *     With the current sdr result this is "t=<elapsed>&x-p1-t=0".
 *   - x-p1 = map["x-p1"] when code==0 and x-p1-error==0.
 *
 * All methods are blocking (network/native); call them from a background thread.
 */
object PddSigner {
    const val API = "https://api.pinduoduo.com"
    const val UA = "Pinduoduo/8.28.0"

    data class SignedHeaders(
        val antiToken: String,
        val xpt: String,
        val xp1: String,
        val code: Int,
        val elapsedMs: Long,
        val error: String = "",
        val ts: Long = 0L,
    )

    data class HttpResult(
        val code: Int,
        val json: JSONObject?,
        val text: String,
        val signCode: Int = 0,
        val signError: String = "",
    )

    fun androidId(ctx: Context): String = PddStandalone.androidId(ctx)

    /** PDD's own device ETag captured from the app's request headers (falls back to androidId). */
    fun deviceEtag(ctx: Context): String {
        return try {
            com.crola.pickup.store.PickupDb.get(ctx).config().pddEtag.ifEmpty { androidId(ctx) }
        } catch (_: Throwable) {
            androidId(ctx)
        }
    }

    /** PDD's own `lat` header (captured); falls back to a millisecond timestamp. */
    fun deviceLat(ctx: Context): String {
        return try {
            com.crola.pickup.store.PickupDb.get(ctx).config().pddLat
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Reads an arbitrary module config key. ModuleConfig currently exposes only
     * guardPhone/autoFetch/pddEtag/pddLat, so the new hook-captured keys are read
     * directly from the config table without touching model/store.
     */
    fun configValue(ctx: Context, key: String): String {
        return try {
            com.crola.pickup.store.PickupDb.get(ctx).readableDatabase.rawQuery(
                "SELECT v FROM config WHERE k = ?", arrayOf(key),
            ).use { c ->
                if (c.moveToFirst()) c.getString(0) else ""
            }
        } catch (_: Throwable) {
            ""
        }
    }

    /** Full Cookie header captured from PDD's real request (empty if not captured yet). */
    fun deviceCookie(ctx: Context): String = configValue(ctx, "pdd_cookie")

    /** MD5(gc2.c.D(ctx, "com.xunmeng.pinduoduo.login.mvp.LoginPresenter")) captured from PDD. */
    fun deviceId(ctx: Context): String = configValue(ctx, "pdd_device_id")

    /** mb2.x0$a.b(URL) stores URI.getPath() in ul; strip scheme/host/query. */
    private fun signPath(pathOrUrl: String): String {
        return try {
            val uri = URI(pathOrUrl)
            uri.path?.takeIf { it.isNotEmpty() } ?: pathOrUrl.substringBefore('?')
        } catch (_: Throwable) {
            pathOrUrl.substringBefore('?')
        }
    }

    /**
     * Synthetic sp1.q.F0() "touchevent": gzip(JSON of input timings) then SecureNative.h().
     * The real app always attaches it when non-empty; the server's risk check likely
     * requires it (54011 without it).
     */
    fun touchEvent(): String {
        return try {
            val now = System.currentTimeMillis()
            val j = JSONObject()
            j.put("mobileInputEditStartTime", now - 4300)
            j.put("mobileInputEditFinishTime", now - 900)
            j.put("mobileInputKeyboardEvent", "119|94|131||105-88-97-121-76-90-110-84-99-102-91-87-96")
            j.put("sendSmsButtonTouchPoint", "817,1354")
            j.put("sendSmsButtonClickTime", now - 150)
            j.put("smsInputEditStartTime", 0)
            j.put("smsInputEditFinishTime", 0)
            j.put("smsInputKeyboardEvent", "|||")
            j.put("loginButtonTouchPoint", "")
            j.put("loginButtonClickTime", 0)
            val gz = gzip(j.toString().toByteArray(Charsets.UTF_8))
            SecureNative.h(gz).orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun gzip(b: ByteArray): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        java.util.zip.GZIPOutputStream(bos).use { it.write(b) }
        return bos.toByteArray()
    }

    fun sign(
        ctx: Context,
        pathOrUrl: String,
        body: ByteArray,
        etag: String = deviceEtag(ctx),
        ts: Long = System.currentTimeMillis(),
        longAntiToken: Boolean = false,
    ): SignedHeaders {
        // The probe verified that f=20 does not need SE init, but w() is the
        // real app's lazy init and is harmless/idempotent in the stub.
        try {
            SecureNative.w()
        } catch (_: Throwable) {
        }
        val anti = try {
            if (longAntiToken) {
                SecureNative.E(ctx, java.lang.Long.valueOf(ts))
            } else {
                SecureNative.o(ctx, java.lang.Long.valueOf(ts), etag)
            }
        } catch (_: Throwable) {
            ""
        }

        val map = HashMap<String, Any?>()
        map["f"] = java.lang.Integer.valueOf(20)
        map["ul"] = signPath(pathOrUrl)
        map["bd"] = body
        map["st"] = ts.toString()
        map["et"] = etag
        map["ac"] = null
        map["ck"] = null

        val t0 = SystemClock.elapsedRealtime()
        val result: Map<*, *>? = try {
            SecureNative.sdr(ctx, map) as? Map<*, *>
        } catch (t: Throwable) {
            val elapsed = SystemClock.elapsedRealtime() - t0
            return SignedHeaders(
                anti, "", "", -1, elapsed,
                "sdr exception: ${t.javaClass.simpleName}: ${t.message}", ts,
            )
        }
        val elapsed = SystemClock.elapsedRealtime() - t0
        if (result == null) {
            return SignedHeaders(anti, "", "", -1, elapsed, "sdr returned null", ts)
        }

        val code = (result["code"] as? Number)?.toInt() ?: -1
        val p1Error = (result["x-p1-error"] as? Number)?.toInt() ?: 0
        val xp1 = if (code == 0 && p1Error == 0) {
            result["x-p1"]?.toString().orEmpty()
        } else {
            ""
        }
        val xpt = buildString {
            append("t=").append(elapsed)
            for (k in result.keys) {
                val key = k?.toString() ?: continue
                if (key.startsWith("x-p") && key.endsWith("-t")) {
                    append("&").append(key).append("=").append(result[k]?.toString() ?: "")
                }
            }
        }
        val error = when {
            code != 0 -> "sdr code=$code"
            p1Error != 0 -> "x-p1-error=$p1Error"
            xp1.isEmpty() -> "x-p1 empty"
            else -> ""
        }
        return SignedHeaders(anti, xpt, xp1, code, elapsed, error, ts)
    }

    fun headers(
        ctx: Context,
        pathOrUrl: String,
        body: ByteArray,
        accessToken: String = "",
        etag: String = deviceEtag(ctx),
        longAntiToken: Boolean = false,
    ): Map<String, String> {
        val signed = sign(ctx, pathOrUrl, body, etag, System.currentTimeMillis(), longAntiToken)
        return buildHeaders(ctx, accessToken, etag, signed)
    }

    private fun buildHeaders(
        ctx: Context,
        accessToken: String,
        etag: String,
        signed: SignedHeaders,
    ): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Content-Type"] = "application/json;charset=UTF-8"
        h["Referer"] = "Android"
        // tv1.d.e(true) sends PDD's own `lat` token (captured from the app); the
        // millisecond timestamp fallback is only used when no capture exists.
        val storedLat = deviceLat(ctx)
        h["lat"] = storedLat.ifEmpty { (if (signed.ts > 0L) signed.ts else System.currentTimeMillis()).toString() }
        if (etag.isNotEmpty()) h["ETag"] = etag
        h["x-pdd-info"] = configValue(ctx, "pdd_x_pdd_info").ifEmpty { "bold_free=&bold_product=&front=0&tz=&ccy=" }
        h["x-app-ui"] = configValue(ctx, "pdd_x_app_ui").ifEmpty { "dm=light&zm=1" }
        h["User-Agent"] = configValue(ctx, "pdd_ua").ifEmpty { UA }
        if (accessToken.isNotEmpty()) h["AccessToken"] = accessToken
        val cookie = deviceCookie(ctx)
        if (cookie.isNotEmpty()) h["Cookie"] = cookie
        if (signed.antiToken.isNotEmpty()) h["anti-token"] = signed.antiToken
        if (signed.xpt.isNotEmpty()) h["x-p-t"] = signed.xpt
        if (signed.xp1.isNotEmpty()) h["x-p1"] = signed.xp1
        // Extra static headers captured verbatim from PDD's own requests (X-PDD-QUERIES,
        // accept-language, x-client-language/region, p-proc, p-appname, p-mediainfo ...).
        try {
            val raw = configValue(ctx, "pdd_headers")
            if (raw.isNotEmpty()) {
                val extra = JSONObject(raw)
                val have = HashSet<String>()
                for (hk in h.keys) have.add(hk.lowercase())
                for (k in extra.keys()) {
                    val low = k.lowercase()
                    if (low in have || low == "cookie" || low == "accesstoken" ||
                        low == "anti-token" || low == "x-p-t" || low == "x-p1" ||
                        low == "etag" || low == "lat" || low == "content-type"
                    ) continue
                    val v = extra.optString(k)
                    if (v.isNotEmpty()) {
                        h[k] = v
                        have.add(low)
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return h
    }

    fun postJson(
        ctx: Context,
        path: String,
        body: JSONObject,
        accessToken: String = "",
        etag: String = deviceEtag(ctx),
        longAntiToken: Boolean = false,
    ): HttpResult {
        val bodyBytes = body.toString().toByteArray(Charsets.UTF_8)
        val signed = sign(ctx, path, bodyBytes, etag, System.currentTimeMillis(), longAntiToken)
        val h = buildHeaders(ctx, accessToken, etag, signed)
        return postRaw(path, bodyBytes, h, signed.code, signed.error)
    }

    /** POST with an explicit header map (probe / variant testing). */
    fun postRaw(
        path: String,
        bodyBytes: ByteArray,
        headers: Map<String, String>,
        signCode: Int = 0,
        signError: String = "",
    ): HttpResult {
        val h = headers
        val conn = (URL(API + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 20_000
            doOutput = true
        }
        try {
            h.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.outputStream.use { it.write(bodyBytes) }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val json = try {
                if (text.isEmpty()) null else JSONObject(text)
            } catch (_: Throwable) {
                null
            }
            return HttpResult(code, json, text, signCode, signError)
        } catch (t: Throwable) {
            return HttpResult(-1, null, t.message ?: t.javaClass.simpleName, signCode, signError)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Same POST through OkHttp (HTTP/2 when the server negotiates it) — transport experiment
     * for the 54011 vs 54001 gap: the app's own stack is HttpCall → QuickCall → OkHttp/titan.
     */
    fun postOkHttp(path: String, bodyBytes: ByteArray, headers: Map<String, String>): HttpResult {
        return try {
            val client = OkHttpClient.Builder()
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            val builder = Request.Builder().url(API + path)
            for ((k, v) in headers) {
                if (k.equals("Content-Type", true)) continue
                try {
                    builder.header(k, v)
                } catch (_: Throwable) {
                }
            }
            val req = builder
                .post(bodyBytes.toRequestBody("application/json;charset=UTF-8".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                val json = try {
                    if (text.isEmpty()) null else JSONObject(text)
                } catch (_: Throwable) {
                    null
                }
                HttpResult(resp.code, json, text, 0, "")
            }
        } catch (t: Throwable) {
            HttpResult(-1, null, t.message ?: t.javaClass.simpleName, 0, "")
        }
    }
}
