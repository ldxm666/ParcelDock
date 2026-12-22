package com.crola.pickup.standalone.cainiao

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale
import java.util.TreeMap

/**
 * Minimal MTOP H5 client. Speaks the same protocol the Taobao H5 pages use:
 *   GET https://h5api.m.taobao.com/h5/<api>/<version>/?appKey=&t=&sign=&data=/...
 *   sign = md5(token & t & appKey & data), token = _m_h5_tk before the first '_'.
 *
 * Only used by StandaloneActivity; never loaded by PickupModule/hook code.
 * Cookie values are never logged.
 */
class MtopClient(cookieHeader: String, private val appKey: String = H5_APP_KEY) {

    private val jar = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER)

    init {
        parseCookieHeader(cookieHeader)
    }

    fun cookie(name: String): String? = jar[name]?.takeIf { it.isNotEmpty() }

    fun cookieNames(): List<String> = jar.keys.toList()

    private fun cookieHeader(): String =
        jar.entries.joinToString("; ") { "${it.key}=${it.value}" }

    private fun parseCookieHeader(raw: String) {
        if (raw.isEmpty()) return
        raw.split(';').forEach { segment ->
            val idx = segment.indexOf('=')
            if (idx <= 0) return@forEach
            val name = segment.substring(0, idx).trim()
            val value = segment.substring(idx + 1).trim()
            if (name.isNotEmpty()) jar[name] = value
        }
    }

    /**
     * Calls one MTOP API. If the gateway answers FAIL_SYS_TOKEN_EMPTY (or hands out a fresh
     * _m_h5_tk in Set-Cookie) we re-sign once with that token and try again.
     */
    fun call(api: String, version: String, data: JSONObject, maxAttempts: Int = 2): MtopResult {
        var token = jar["_m_h5_tk"]?.substringBefore('_') ?: ""
        var last: MtopResult? = null
        var attempt = 0
        while (attempt < maxAttempts) {
            attempt++
            val t = System.currentTimeMillis().toString()
            val dataStr = data.toString()
            val sign = md5("$token&$t&$appKey&$dataStr")
            val url = buildUrl(api, version, t, sign, dataStr)
            val http = get(url)

            var tokenIssued = false
            http.setCookies.forEach { line ->
                val head = line.substringBefore(';')
                val idx = head.indexOf('=')
                if (idx > 0) {
                    val name = head.substring(0, idx).trim()
                    val value = head.substring(idx + 1).trim()
                    if (name.equals("_m_h5_tk", ignoreCase = true) && value.isNotEmpty()) {
                        tokenIssued = true
                    }
                    if (name.isNotEmpty()) jar[name] = value
                }
            }

            val json = try {
                if (http.body.isEmpty()) null else JSONObject(http.body)
            } catch (_: Throwable) {
                null
            }
            val ret = json?.optJSONArray("ret")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotEmpty() }
            } ?: emptyList()
            val retCode = ret.firstOrNull()?.substringBefore("::")?.trim()?.uppercase(Locale.ROOT) ?: ""
            last = MtopResult(
                api = api,
                version = version,
                httpCode = http.code,
                ret = ret,
                retCode = retCode,
                body = http.body,
                json = json,
                tokenIssued = tokenIssued,
                error = http.error,
            )
            Log.d(
                TAG,
                "mtop call api=$api v=$version attempt=$attempt http=${http.code} ret=${last.retText()} " +
                    "tokenIssued=$tokenIssued cookieNames=${jar.keys.joinToString(",")}",
            )

            val tokenFailure = retCode == "FAIL_SYS_TOKEN_EMPTY" ||
                retCode == "FAIL_SYS_TOKEN_ILLEGAL" ||
                retCode == "FAIL_SYS_TOKEN_EXOIRED" ||
                retCode == "FAIL_SYS_TOKEN_EXPIRED"
            if (tokenFailure && attempt < maxAttempts) {
                token = jar["_m_h5_tk"]?.substringBefore('_') ?: token
                continue
            }
            break
        }
        return last ?: MtopResult(api, version, 0, emptyList(), "", "", null, false, "no attempt")
    }

    private fun buildUrl(api: String, version: String, t: String, sign: String, data: String): String {
        fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8.name())
        val query = buildString {
            append("appKey=").append(enc(appKey))
            append("&t=").append(enc(t))
            append("&sign=").append(enc(sign))
            append("&data=").append(enc(data))
            append("&api=").append(enc(api))
            append("&v=").append(enc(version))
            append("&type=originaljson&dataType=json")
        }
        return "https://h5api.m.taobao.com/h5/$api/$version/?$query"
    }

    private data class HttpOutcome(
        val code: Int,
        val body: String,
        val setCookies: List<String>,
        val error: String?,
    )

    private fun get(url: String): HttpOutcome {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 20_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", UA)
                setRequestProperty("Accept", "application/json, text/plain, */*")
                setRequestProperty("Referer", "https://h5.m.taobao.com/")
                setRequestProperty("Origin", "https://h5.m.taobao.com")
                if (jar.isNotEmpty()) setRequestProperty("Cookie", cookieHeader())
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            val setCookies = conn.headerFields?.entries
                ?.filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                ?.flatMap { it.value ?: emptyList() }
                ?: emptyList()
            HttpOutcome(code, body, setCookies, null)
        } catch (t: Throwable) {
            HttpOutcome(0, "", emptyList(), t.message ?: t.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        private const val TAG = "PickupStandalone"
        const val H5_APP_KEY = "12574478"
        private const val UA =
            "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Mobile Safari/537.36"

        fun md5(s: String): String {
            val digest = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            digest.forEach { b -> sb.append(String.format(Locale.ROOT, "%02x", b)) }
            return sb.toString()
        }
    }
}

data class MtopResult(
    val api: String,
    val version: String,
    val httpCode: Int,
    val ret: List<String>,
    val retCode: String,
    val body: String,
    val json: JSONObject?,
    val tokenIssued: Boolean,
    val error: String?,
) {
    val ok: Boolean get() = retCode == "SUCCESS"

    fun retText(): String = when {
        ret.isNotEmpty() -> ret.joinToString(" | ")
        error != null -> "ERROR: $error"
        httpCode != 0 -> "HTTP $httpCode"
        else -> "(no ret)"
    }
}
