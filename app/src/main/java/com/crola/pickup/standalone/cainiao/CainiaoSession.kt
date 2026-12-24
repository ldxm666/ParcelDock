package com.crola.pickup.standalone.cainiao

import android.webkit.CookieManager
import java.net.URLDecoder

/** Taobao account identity derived from the WebView cookie jar. Values never leave the app. */
data class TaobaoAuth(
    val cookies: Map<String, String>,
    val cookieHeader: String,
    val uid: String,
    val label: String,
    val hasLogin: Boolean,
) {
    companion object {
        fun from(cookies: Map<String, String>): TaobaoAuth {
            val cookie2 = cookies["cookie2"].orEmpty()
            val unb = cookies["unb"].orEmpty()
            // login.taobao.com hands out an anonymous cookie2 before anyone logs in, so cookie2
            // alone is not a session. unb only exists after a successful Taobao login.
            val hasLogin = cookie2.isNotEmpty() && unb.isNotEmpty()
            // Stored uid is the bare Taobao `unb` (no "cn:" prefix) so standalone rows and the
            // hook-ingested Cainiao rows (Login.getUserId()) share one account id.
            val uidBase = if (unb.isNotEmpty()) unb else "web"
            val uid = uidBase

            val nick = decode(cookies["_nk_"] ?: cookies["tracknick"] ?: cookies["lgc"])
            val label = when {
                nick.isNotEmpty() -> nick
                unb.length >= 4 -> "内置登录尾号" + unb.takeLast(4)
                else -> "内置登录"
            }
            val header = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
            return TaobaoAuth(cookies, header, uid, label, hasLogin)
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

/** Reads a WebView cookie jar for taobao.com hosts. Only names are ever shown/logged. */
object CainiaoCookies {

    private val SESSION_KEYS = listOf("cookie2", "unb", "_l_g_", "sgcookie", "_tb_token_", "_m_h5_tk", "tracknick", "_nk_")

    private val URLS = listOf(
        "https://h5api.m.taobao.com/",
        "https://www.taobao.com/",
        "https://m.taobao.com/",
        "https://login.taobao.com/",
        "https://login.m.taobao.com/",
    )

    /**
     * [manager] is the CookieManager of the Cainiao WebView profile; it defaults to the shared
     * jar so existing callers keep their signature.
     */
    fun collect(manager: CookieManager = CookieManager.getInstance()): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (url in URLS) {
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

    /** Key cookies that indicate a Taobao login, for the status line. Names only. */
    fun summary(cookies: Map<String, String>): String =
        SESSION_KEYS.map { key ->
            val mark = if (cookies[key].isNullOrEmpty()) "x" else "ok"
            "$key=$mark"
        }.joinToString(" ")
}
