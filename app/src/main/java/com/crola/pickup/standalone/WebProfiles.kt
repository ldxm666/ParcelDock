package com.crola.pickup.standalone

import android.webkit.CookieManager
import android.webkit.WebView
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Per-provider WebView profile isolation (same mechanism as the Douyin login page).
 *
 * Each provider gets its own named profile, so signing in or out of one store never
 * wipes the cookies of another. When the device WebView does not support multiple
 * profiles, callers fall back to the shared CookieManager exactly as before.
 */
object WebProfiles {
    const val CAINIAO = "parceldock_cainiao"
    const val JD = "parceldock_jd"
    const val PDD = "parceldock_pdd"
    const val DOUYIN = "parceldock_douyin"

    /** Binds [web] to the named profile and returns its CookieManager, or null when unsupported. */
    fun bind(web: WebView, name: String): CookieManager? {
        if (!supported()) return null
        return try {
            WebViewCompat.setProfile(web, name)
            WebViewCompat.getProfile(web).cookieManager
        } catch (_: Throwable) {
            null
        }
    }

    /** CookieManager of the named profile without needing a live WebView; null when unsupported. */
    fun cookieManager(name: String): CookieManager? {
        if (!supported()) {
            android.util.Log.w("WebProfiles", "cookieManager($name): MULTI_PROFILE unsupported")
            return null
        }
        return try {
            ProfileStore.getInstance().getOrCreateProfile(name).cookieManager
        } catch (t: Throwable) {
            android.util.Log.w("WebProfiles", "cookieManager($name) failed: $t")
            null
        }
    }

    fun supported(): Boolean = try {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    } catch (_: Throwable) {
        false
    }
}
