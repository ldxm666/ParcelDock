package com.crola.pickup.standalone.h5

import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.crola.pickup.capture.OcrLine
import com.crola.pickup.capture.ScreenPickupParser
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import java.security.MessageDigest
import java.util.Locale

/**
 * Dual-layer read-only H5 capture bridge for built-in standalone WebViews
 * (拼多多 / 京东快递 / 抖音商城):
 *
 *  1. Mirrors `window.fetch` and `XMLHttpRequest` JSON responses to Kotlin so signed/SPA
 *     endpoints capture auth tokens, parcels, tracking numbers, and pickup codes in real time.
 *  2. Extracts visible DOM text (`document.body.innerText`) on demand or after page settle and
 *     parses rendered pickup codes, tracking numbers, stations, and statuses via [ScreenPickupParser],
 *     so even JSONP/SSR/obfuscated pages import parcels reliably.
 *
 * Strictly read-only: never alters requests, headers, cookies, or page DOM.
 */
object H5ResponseBridge {

    const val JS_NAME = "ParcelDockBridge"

    class Receiver(
        private val onJsonResponse: (url: String, body: String) -> Unit,
        private val onDomText: ((url: String, text: String) -> Unit)? = null,
    ) {
        @JavascriptInterface
        fun onResponse(url: String?, body: String?) {
            val text = body?.trim().orEmpty()
            if (text.length !in 16..1_500_000) return
            if (!text.startsWith("{") && !text.startsWith("[")) return
            onJsonResponse(url.orEmpty(), text)
        }

        @JavascriptInterface
        fun onDomSnapshot(url: String?, text: String?) {
            val clean = text?.trim().orEmpty()
            if (clean.length < 12) return
            onDomText?.invoke(url.orEmpty(), clean.take(40_000))
        }
    }

    fun attach(
        web: WebView,
        onJsonResponse: (url: String, body: String) -> Unit,
        onDomText: ((url: String, text: String) -> Unit)? = null,
    ) {
        web.addJavascriptInterface(Receiver(onJsonResponse, onDomText), JS_NAME)
    }

    fun inject(web: WebView?) {
        if (web == null) return
        runCatching { web.evaluateJavascript(INTERCEPTOR_JS, null) }
    }

    fun requestDomSnapshot(web: WebView?) {
        if (web == null) return
        runCatching { web.evaluateJavascript(DOM_SNAPSHOT_JS, null) }
    }

    /**
     * Converts rendered page text from a logged-in JD / Douyin H5 order or express page into
     * structured [Parcel] items attributed to that platform account.
     */
    fun parseDomToParcels(
        app: String,
        uid: String,
        label: String,
        domText: String,
        now: Long = System.currentTimeMillis(),
    ): List<Parcel> {
        val ocrLines = domText.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapIndexed { idx, line ->
                val top = idx * 44
                OcrLine(text = line, top = top, bottom = top + 36, left = 24, right = 1000)
            }
        if (ocrLines.isEmpty()) return emptyList()
        val parsed = ScreenPickupParser.parse(ocrLines, now = now).parcels
        if (parsed.isEmpty()) return emptyList()
        val prefix = when (app) {
            Apps.JD -> "jd"
            Apps.DOUYIN -> "dy"
            else -> app
        }
        val defaultCarrier = if (app == Apps.JD) "京东快递" else ""
        return parsed.map { item ->
            val key = if (item.trackingNo.isNotEmpty()) {
                "$prefix:${item.trackingNo}"
            } else {
                "$prefix:" + sha1Short("$app|$uid|${item.pickupCode}|${item.stationName}")
            }
            val carrier = item.carrier.ifEmpty {
                if (item.trackingNo.startsWith("JD", ignoreCase = true)) "京东快递" else defaultCarrier
            }
            item.copy(
                key = key,
                app = app,
                accountUid = uid,
                accountLabel = label,
                barcode = item.barcode.ifEmpty { item.trackingNo },
                codeType = if (item.pickupCode.isNotEmpty()) "pickup_code" else "tracking",
                carrier = carrier,
                status = item.status.ifEmpty { if (item.pickupCode.isNotEmpty()) "待取件" else "运输中" },
                updatedAt = now,
            )
        }
    }

    private fun sha1Short(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(20)
        for (i in 0 until minOf(10, d.size)) sb.append(String.format(Locale.ROOT, "%02x", d[i]))
        return sb.toString()
    }

    private const val DOM_SNAPSHOT_JS = """
        (function() {
          try {
            if (!window.ParcelDockBridge || !document.body) return;
            var txt = document.body.innerText || '';
            if (txt && txt.length >= 12) {
              window.ParcelDockBridge.onDomSnapshot(String(location.href || ''), String(txt).slice(0, 40000));
            }
          } catch (e) {}
        })();
    """

    private const val INTERCEPTOR_JS = """
        (function() {
          if (window.__parcelDockBridgeInstalled) return;
          window.__parcelDockBridgeInstalled = true;
          var KEYWORDS = [
            'waybill','order','logistics','express','pickup','pick_code','pickcode',
            'takecode','mailno','tracking','station','cabinet','parcel','package','trace',
            'wuliu','取件','access_token','pdd_user_id','uid','verify_auth'
          ];
          function interesting(url, text) {
            if (!text || text.length < 16 || text.length > 1500000) return false;
            var ch = text.trim().charAt(0);
            if (ch !== '{' && ch !== '[') return false;
            var u = (url || '').toLowerCase();
            var low = text.slice(0, 6000).toLowerCase();
            for (var i = 0; i < KEYWORDS.length; i++) {
              var k = KEYWORDS[i];
              if (u.indexOf(k) !== -1 || low.indexOf(k) !== -1) return true;
            }
            return false;
          }
          function forward(url, text) {
            try {
              if (window.ParcelDockBridge && interesting(url, text)) {
                window.ParcelDockBridge.onResponse(String(url || ''), String(text));
              }
            } catch (e) {}
          }
          if (window.fetch) {
            var origFetch = window.fetch;
            window.fetch = function() {
              var req = arguments[0];
              var url = typeof req === 'string' ? req : (req && req.url ? req.url : '');
              return origFetch.apply(this, arguments).then(function(resp) {
                try {
                  resp.clone().text().then(function(t) { forward(resp.url || url, t); }).catch(function(){});
                } catch (e) {}
                return resp;
              });
            };
          }
          var origOpen = XMLHttpRequest.prototype.open;
          var origSend = XMLHttpRequest.prototype.send;
          XMLHttpRequest.prototype.open = function(method, url) {
            this.__pdUrl = url || '';
            return origOpen.apply(this, arguments);
          };
          XMLHttpRequest.prototype.send = function() {
            var xhr = this;
            xhr.addEventListener('load', function() {
              try {
                if (xhr.responseType === '' || xhr.responseType === 'text') {
                  forward(xhr.responseURL || xhr.__pdUrl || '', xhr.responseText || '');
                }
              } catch (e) {}
            });
            return origSend.apply(this, arguments);
          };
        })();
    """
}
