package com.crola.pickup.standalone.cainiao

import android.webkit.CookieManager
import org.json.JSONObject

/**
 * Turns the WebView's taobao cookie jar into a storable snapshot and puts a snapshot back.
 *
 * Stored shape (PickupDb credentials.token, kind = "taobao_cookie"):
 *   {"v":1,"cookies":{"cookie2":"…","unb":"…", …}}
 *
 * The snapshot contains session secrets, so it is never logged and never rendered; the UI
 * only shows cookie counts. Callers pass the CookieManager of the Cainiao WebView profile
 * (or the shared jar when the device WebView has no multi-profile support), so switching
 * accounts is "clear that jar -> write this snapshot -> flush" and never touches another
 * provider's cookies.
 */
object CainiaoCredential {

    const val KIND_TAOBAO_COOKIE = "taobao_cookie"
    private const val KEY_VERSION = "v"
    private const val KEY_COOKIES = "cookies"

    /** Hosts CainiaoCookies.collect() reads; writing host-only cookies on each covers them all. */
    private val COOKIE_URLS = listOf(
        "https://h5api.m.taobao.com/",
        "https://www.taobao.com/",
        "https://m.taobao.com/",
        "https://login.taobao.com/",
        "https://login.m.taobao.com/",
    )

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
     * Writes [cookies] into [manager] as host-only cookies on every taobao host we read.
     * [manager] defaults to the shared jar so existing callers keep working unchanged.
     */
    fun apply(cookies: Map<String, String>, manager: CookieManager = CookieManager.getInstance()) {
        if (cookies.isEmpty()) return
        for (url in COOKIE_URLS) {
            for ((name, value) in cookies) {
                try {
                    manager.setCookie(url, "$name=$value")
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
        manager.removeAllCookies { _ ->
            apply(cookies, manager)
            onDone()
        }
    }

    /** Clears [manager]'s whole jar (async) and flushes. */
    fun clear(manager: CookieManager = CookieManager.getInstance(), onDone: () -> Unit = {}) {
        manager.removeAllCookies { _ ->
            manager.flush()
            onDone()
        }
    }
}
