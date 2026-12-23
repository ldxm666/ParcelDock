package com.crola.pickup.standalone.douyin

import android.webkit.CookieManager
import java.security.MessageDigest
import java.util.Locale

/** Douyin Mall account identity derived from the WebView cookie jar. Secrets are never logged. */
data class DouyinAuth(
    val cookies: Map<String, String>,
    val cookieHeader: String,
    val uid: String,
    val label: String,
    val hasLogin: Boolean,
) {
    companion object {
        fun from(cookies: Map<String, String>, fallbackUid: String = "", fallbackLabel: String = ""): DouyinAuth {
            val sessionId = cookies["sessionid"].orEmpty()
                .ifEmpty { cookies["sessionid_ss"].orEmpty() }
                .ifEmpty { cookies["sid_tt"].orEmpty() }
            val uidTt = cookies["uid_tt"].orEmpty()
                .ifEmpty { cookies["uid_tt_ss"].orEmpty() }
                .ifEmpty { cookies["passport_uid"].orEmpty() }
            val hasLogin = sessionId.isNotEmpty()

            val uid = when {
                fallbackUid.isNotEmpty() && fallbackUid != "dy_web" -> fallbackUid
                uidTt.isNotEmpty() -> uidTt.take(32)
                sessionId.isNotEmpty() -> "dy_" + sha1Short(sessionId)
                else -> "dy_web"
            }
            val label = when {
                fallbackLabel.isNotEmpty() -> fallbackLabel
                uid.length >= 4 && uid != "dy_web" -> "抖音账号 ${uid.takeLast(4)}"
                else -> "抖音商城"
            }
            val header = buildSafeCookieHeader(cookies)
            return DouyinAuth(cookies, header, uid, label, hasLogin)
        }

        /**
         * Builds an RFC/OkHttp-safe ASCII Cookie header so non-ASCII or control chars in any
         * auxiliary web cookie can never cause `HttpURLConnection.setRequestProperty` to throw
         * `IllegalArgumentException` and silently fail all API requests.
         */
        fun buildSafeCookieHeader(cookies: Map<String, String>): String {
            val sb = StringBuilder()
            for ((rawK, rawV) in cookies) {
                val k = rawK.trim()
                if (k.isEmpty() || !k.all { it in '\u0021'..'\u007e' && it != ';' && it != '=' }) continue
                val v = rawV.trim()
                if (v.isEmpty()) continue
                val cleanV = if (v.all { it in '\u0020'..'\u007e' && it != ';' }) {
                    v
                } else {
                    val enc = StringBuilder(v.length)
                    for (b in v.toByteArray(Charsets.UTF_8)) {
                        val u = b.toInt() and 0xFF
                        if (u in 0x21..0x7E && u != ';'.code) {
                            enc.append(u.toChar())
                        } else {
                            enc.append(String.format(Locale.ROOT, "%%%02X", u))
                        }
                    }
                    enc.toString()
                }
                if (sb.isNotEmpty()) sb.append("; ")
                sb.append(k).append('=').append(cleanV)
            }
            return sb.toString()
        }

        private fun sha1Short(s: String): String {
            return try {
                val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
                val sb = StringBuilder(16)
                for (i in 0 until minOf(6, d.size)) {
                    sb.append(String.format(Locale.ROOT, "%02x", d[i]))
                }
                sb.toString()
            } catch (_: Throwable) {
                s.hashCode().toUInt().toString(16)
            }
        }
    }
}

/** Reads the WebView cookie jar across Douyin & Douyin Mall H5 hosts. Only cookie names are shown. */
object DouyinCookies {

    private val SESSION_KEYS = listOf("sessionid", "sid_tt", "uid_tt", "sessionid_ss", "passport_csrf_token", "odin_tt")

    val COOKIE_URLS = listOf(
        "https://www.douyin.com/",
        "https://sso.douyin.com/",
        "https://m.douyin.com/",
        "https://haohuo.jinritemai.com/",
        "https://ec.ecombdapi.com/",
        "https://ec.snssdk.com/",
        "https://ecom.snssdk.com/",
    )

    fun collect(): Map<String, String> {
        val manager = CookieManager.getInstance()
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
