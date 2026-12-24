package com.crola.pickup.standalone.jd

import android.webkit.CookieManager
import org.json.JSONObject

/**
 * Serializes & restores JD / JD Express WebView cookie snapshots in `PickupDb.credentials("jd")`
 * with `kind = "jd_cookie"`. Cookie values are never logged or rendered.
 */
object JdCredential {

    const val KIND_JD_COOKIE = "jd_cookie"
    private const val KEY_VERSION = "v"
    private const val KEY_COOKIES = "cookies"

    fun snapshot(cookies: Map<String, String>): String {
        val root = JSONObject()
        root.put(KEY_VERSION, 1)
        val jar = JSONObject()
        cookies.forEach { (name, value) ->
            if (name.isNotEmpty() && value.isNotEmpty()) jar.put(name, value)
        }
        root.put(KEY_COOKIES, jar)
        return root.toString()
    }

    fun parse(token: String?): Map<String, String> {
        if (token.isNullOrBlank()) return emptyMap()
        return try {
            val root = JSONObject(token)
            val jar = root.optJSONObject(KEY_COOKIES) ?: root
            val out = LinkedHashMap<String, String>()
            val keys = jar.keys()
            while (keys.hasNext()) {
                val name = keys.next()
                val value = jar.optString(name, "")
                if (name.isNotEmpty() && value.isNotEmpty()) out[name] = value
            }
            out
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    fun count(token: String?): Int = parse(token).size

    /**
     * Writes [cookies] into [manager] across every JD / JD Express host we read.
     * [manager] defaults to the shared jar so existing callers keep working unchanged.
     */
    fun apply(cookies: Map<String, String>, manager: CookieManager = CookieManager.getInstance()) {
        if (cookies.isEmpty()) return
        for (url in JdCookies.COOKIE_URLS) {
            val domainAttr = when {
                url.contains(".jdl.com") -> "; Domain=.jdl.com; Path=/"
                url.contains(".jd.com") -> "; Domain=.jd.com; Path=/"
                else -> "; Path=/"
            }
            for ((name, value) in cookies) {
                try {
                    manager.setCookie(url, "$name=$value$domainAttr")
                } catch (_: Throwable) {
                }
            }
        }
        manager.flush()
    }

    /** Clears [manager]'s whole jar, writes [cookies], flushes, then invokes [onDone]. */
    fun replaceAll(
        cookies: Map<String, String>,
        manager: CookieManager = CookieManager.getInstance(),
        onDone: () -> Unit = {},
    ) {
        manager.removeAllCookies {
            apply(cookies, manager)
            onDone()
        }
    }

    /** Clears [manager]'s whole jar (async) and flushes. */
    fun clear(manager: CookieManager = CookieManager.getInstance(), onDone: () -> Unit = {}) {
        manager.removeAllCookies {
            manager.flush()
            onDone()
        }
    }
}
