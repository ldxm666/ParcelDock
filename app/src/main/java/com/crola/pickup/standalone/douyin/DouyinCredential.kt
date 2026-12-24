package com.crola.pickup.standalone.douyin

import com.crola.pickup.model.Apps
import com.crola.pickup.store.CredentialRow
import org.json.JSONObject

/**
 * Stores user-approved ParcelDock sign-ins in `PickupDb.credentials("douyin")`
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

    /** Saved accounts are used directly. Never inject them into a WebView. */
    fun savedAccount(row: CredentialRow): DouyinAuth? {
        if (row.app != Apps.DOUYIN || row.uid.isBlank() || row.kind != KIND_DOUYIN_COOKIE) return null
        return DouyinAuth.from(parse(row.token), row.uid, row.label)
            .takeIf { it.hasLogin && it.cookieHeader.isNotBlank() && it.uid == row.uid }
    }

    fun firstAvailable(rows: List<CredentialRow>): DouyinAuth? =
        rows.firstNotNullOfOrNull(::savedAccount)
}
