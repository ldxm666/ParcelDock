package com.crola.pickup.standalone.douyin

import android.webkit.CookieManager
import org.json.JSONObject

/**
 * Serializes & restores Douyin Mall WebView cookie snapshots in `PickupDb.credentials("douyin")`
 * with `kind = "douyin_cookie"`. Cookie values are never logged or rendered.
 */
object DouyinCredential {

    const val KIND_DOUYIN_COOKIE = "douyin_cookie"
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

    fun apply(cookies: Map<String, String>) {
        if (cookies.isEmpty()) return
        val manager = CookieManager.getInstance()
        for (url in DouyinCookies.COOKIE_URLS) {
            val domainAttr = when {
                url.contains(".douyin.com") -> "; Domain=.douyin.com; Path=/"
                url.contains(".jinritemai.com") -> "; Domain=.jinritemai.com; Path=/"
                url.contains(".ecombdapi.com") -> "; Domain=.ecombdapi.com; Path=/"
                url.contains(".snssdk.com") -> "; Domain=.snssdk.com; Path=/"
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

    fun replaceAll(cookies: Map<String, String>, onDone: () -> Unit = {}) {
        val manager = CookieManager.getInstance()
        manager.removeAllCookies {
            apply(cookies)
            onDone()
        }
    }

    fun clear(onDone: () -> Unit = {}) {
        val manager = CookieManager.getInstance()
        manager.removeAllCookies {
            manager.flush()
            onDone()
        }
    }
}
