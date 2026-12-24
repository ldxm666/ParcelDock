package com.crola.pickup.standalone.jd

import android.webkit.CookieManager
import java.net.URLDecoder

/** JD / JD Express account identity derived from the WebView cookie jar. Secrets are never logged. */
data class JdAuth(
    val cookies: Map<String, String>,
    val cookieHeader: String,
    val uid: String,
    val label: String,
    val hasLogin: Boolean,
) {
    companion object {
        fun from(cookies: Map<String, String>): JdAuth {
            val ptKey = cookies["pt_key"].orEmpty()
            val ptPin = cookies["pt_pin"].orEmpty()
            val wqSkey = cookies["wq_skey"].orEmpty()
            val wqUin = cookies["wq_uin"].orEmpty()
            val thor = cookies["thor"].orEmpty()
            val pin = cookies["pin"].orEmpty()

            val hasPtLogin = ptKey.isNotEmpty() && ptPin.isNotEmpty()
            val hasWqLogin = wqSkey.isNotEmpty() && wqUin.isNotEmpty()
            val hasThorLogin = thor.isNotEmpty() && (ptPin.isNotEmpty() || pin.isNotEmpty())
            val hasLogin = hasPtLogin || hasWqLogin || hasThorLogin

            val rawPin = ptPin.ifEmpty { pin }.ifEmpty { wqUin }
            val decodedPin = decode(rawPin)
            val uid = decodedPin.ifEmpty { "jd_web" }
            val label = when {
                decodedPin.isNotEmpty() -> decodedPin
                else -> "京东账号"
            }
            val header = cookies.entries.mapNotNull { (rawK, rawV) ->
                val k = rawK.trim()
                val v = rawV.trim()
                if (k.isEmpty() || v.isEmpty()) return@mapNotNull null
                if (!k.all { it in '\u0021'..'\u007e' && it != ';' && it != '=' }) return@mapNotNull null
                if (!v.all { it in '\u0020'..'\u007e' && it != ';' }) return@mapNotNull null
                "$k=$v"
            }.joinToString("; ")
            return JdAuth(cookies, header, uid, label, hasLogin)
        }

        private fun decode(raw: String?): String {
            if (raw.isNullOrEmpty()) return ""
            return try {
                URLDecoder.decode(raw, "UTF-8").trim()
            } catch (_: Throwable) {
                raw.trim()
            }
        }
    }
}

/** Reads the WebView cookie jar across JD & JD Express H5 hosts. Only cookie names are ever displayed. */
object JdCookies {

    private val SESSION_KEYS = listOf("pt_key", "pt_pin", "pwdt_id", "wq_skey", "wq_uin", "sid", "guid")

    val COOKIE_URLS = listOf(
        "https://lop-proxy.jd.com/",
        "https://proxy.jdl.com/",
        "https://api.m.jd.com/",
        "https://wqs.jd.com/",
        "https://m.jd.com/",
        "https://m.jdl.com/",
        "https://plogin.m.jd.com/",
        "https://trade.m.jd.com/",
    )

    /**
     * [manager] is the CookieManager of the JD WebView profile; it defaults to the shared
     * jar so existing callers keep their signature.
     */
    fun collect(manager: CookieManager = CookieManager.getInstance()): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (url in COOKIE_URLS) {
            val raw = try {
                manager.getCookie(url)
            } catch (_: Throwable) {
                null
            } ?: continue
            raw.split(';').forEach { segment ->
                val idx = segment.indexOf('=')
                if (idx <= 0) return@forEach
                val name = segment.substring(0, idx).trim()
                val value = segment.substring(idx + 1).trim()
                if (name.isNotEmpty() && !out.containsKey(name)) out[name] = value
            }
        }
        return out
    }

    /** Key cookie presence indicators (names only, never values). */
    fun summary(cookies: Map<String, String>): String =
        SESSION_KEYS.map { key ->
            val mark = if (cookies[key].isNullOrEmpty()) "x" else "ok"
            "$key=$mark"
        }.joinToString(" ")
}
