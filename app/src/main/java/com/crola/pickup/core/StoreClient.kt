package com.crola.pickup.core

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.crola.pickup.model.AccountInfo
import com.crola.pickup.model.IngestPayload
import com.crola.pickup.model.ModuleConfig
import com.crola.pickup.model.Parcel
import java.util.concurrent.Executors

/**
 * Hooked-app side bridge to the module app's StoreProvider (authority io.github.ldxm666.parceldock.store).
 *
 * All calls run on a dedicated worker so a slow provider start never blocks the host app's
 * main thread. Failures are swallowed and logged through the Xposed log only.
 */
object StoreClient {
    private const val AUTHORITY = "io.github.ldxm666.parceldock.store"
    private val URI: Uri = Uri.parse("content://$AUTHORITY")

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pickup-store").apply { isDaemon = true }
    }
    private const val MODULE_PKG = "io.github.ldxm666.parceldock"
    private const val REQUEST_PERMISSION = "$MODULE_PKG.permission.MODULE_REQUEST"
    private const val RECEIVER = "com.crola.pickup.store.IngestReceiver"
    private const val ACTION_INGEST = "io.github.ldxm666.parceldock.action.INGEST"
    private const val PREFS_NAME = "pickup_cfg"

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var fallbackContext: Context? = null
    @Volatile
    private var remotePrefs: SharedPreferences? = null

    var logger: ((String) -> Unit)? = null

    /** Cross-package broadcasts must carry the module's signature permission on every SDK. */
    fun registerModuleReceiver(ctx: Context, receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ctx.registerReceiver(receiver, filter, REQUEST_PERMISSION, null, Context.RECEIVER_EXPORTED)
        } else {
            ctx.registerReceiver(receiver, filter, REQUEST_PERMISSION, null)
        }
    }

    /** LSPosed remote preferences (module app writes "pickup_cfg", hooked app reads here). */
    fun attachModule(module: io.github.libxposed.api.XposedModule) {
        try {
            remotePrefs = module.getRemotePreferences(PREFS_NAME)
            log("remote prefs attached")
        } catch (t: Throwable) {
            log("remote prefs unavailable: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun log(msg: String) {
        try {
            logger?.invoke(msg)
        } catch (_: Throwable) {
        }
    }

    fun context(): Context? {
        appContext?.let { return it }
        val ctx = try {
            val at = Class.forName("android.app.ActivityThread")
            at.getMethod("currentApplication").invoke(null) as? Context
        } catch (_: Throwable) {
            null
        }
        if (ctx != null) {
            appContext = ctx
            return ctx
        }
        // Helper processes (e.g. PDD :titan) may never create an Application.
        fallbackContext?.let { return it }
        val sys = try {
            val at = Class.forName("android.app.ActivityThread")
            val att = at.getMethod("currentActivityThread").invoke(null)
            at.getMethod("getSystemContext").invoke(att) as? Context
        } catch (_: Throwable) {
            null
        }
        if (sys != null) fallbackContext = sys
        return sys
    }

    fun onApplication(ctx: Context) {
        appContext = ctx.applicationContext ?: ctx
        for (l in appReadyListeners) {
            try {
                l(appContext!!)
            } catch (_: Throwable) {
            }
        }
    }

    private val appReadyListeners = java.util.concurrent.CopyOnWriteArrayList<(Context) -> Unit>()

    /** Run once the host Application context exists (needed for registerReceiver etc.). */
    fun addAppReadyListener(l: (Context) -> Unit) {
        appReadyListeners.add(l)
        appContext?.let {
            try {
                l(it)
            } catch (_: Throwable) {
            }
        }
    }

    /** Fire-and-forget ingest of captured account/parcel data. */
    fun ingest(payload: IngestPayload) {
        worker.execute {
            try {
                val ctx = context() ?: run {
                    log("store: no context, drop ingest")
                    return@execute
                }
                val json = payload.toJson()
                val mapped = try {
                    val extras = Bundle().apply { putString("payload", json) }
                    val res = ctx.contentResolver.call(URI, "ingest", null, extras)
                    res?.getBoolean("ok") == true
                } catch (t: Throwable) {
                    log("store: provider unavailable (${t.javaClass.simpleName}: ${t.message}), using broadcast")
                    false
                }
                if (!mapped) {
                    // Android 11+ package visibility: explicit broadcast to the module's
                    // receiver is the reliable path from a hooked target process.
                    val i = Intent(ACTION_INGEST)
                        .setClassName(MODULE_PKG, RECEIVER)
                        .putExtra("payload", json)
                    i.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                    ctx.sendBroadcast(i)
                }
                log("store: ingest app=${payload.app} uid=${payload.uid} parcels=${payload.parcels.size} via=${if (mapped) "provider" else "broadcast"}")
            } catch (t: Throwable) {
                log("store: ingest failed ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /** Reads one key from LSPosed remote preferences (module config mirrored there). */
    fun remoteValue(key: String): String {
        return try {
            remotePrefs?.getString(key, "") ?: ""
        } catch (_: Throwable) {
            ""
        }
    }

    /** Reads module config; null when provider is unreachable. */
    fun config(timeoutMs: Long = 2000L): ModuleConfig? {
        // Preferred: LSPosed remote preferences (no package visibility / Binder involved).
        remotePrefs?.let { p ->
            return try {
                ModuleConfig(
                    guardPhone = p.getString("guard_phone", "") ?: "",
                    autoFetch = (p.getString("auto_fetch", "1") ?: "1") != "0",
                )
            } catch (_: Throwable) {
                null
            }
        }
        return try {
            val ctx = context() ?: return null
            val res = ctx.contentResolver.call(URI, "config", null, null) ?: return null
            ModuleConfig(
                guardPhone = res.getString("guardPhone", "") ?: "",
                autoFetch = res.getBoolean("autoFetch", true),
            )
        } catch (t: Throwable) {
            log("store: config failed ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    fun configAsync(cb: (ModuleConfig) -> Unit) {
        worker.execute {
            val cfg = config()
            if (cfg != null) {
                Handler(Looper.getMainLooper()).post { cb(cfg) }
            }
        }
    }

    fun pushConfigValue(key: String, value: String) {
        worker.execute {
            try {
                val ctx = context() ?: return@execute
                val extras = Bundle().apply {
                    putString("key", key)
                    putString("value", value)
                }
                ctx.contentResolver.call(URI, "setConfig", null, extras)
            } catch (_: Throwable) {
            }
        }
    }
}

/**
 * Process-wide capture state for one target app process.
 * Keeps the "current account" seen in traffic so parcels captured later are attributed
 * to the right account when the user switches between multiple accounts.
 */
object Capture {
    @Volatile
    private var currentUid: String = ""
    @Volatile
    private var currentLabel: String = ""
    @Volatile
    private var currentPhone: String = ""

    private val recent = ArrayDeque<String>()
    private val recentLock = Any()

    /**
     * App-specific account getter (e.g. Cainiao Login.getUserId/getNick/getLoginPhone,
     * PDD q1.e.X()/R()). Invoked lazily whenever data is captured so parcels are always
     * attributed to the account that is logged in at that moment.
     */
    @Volatile
    var accountSupplier: (() -> AccountInfo?)? = null

    /**
     * UID reported by the hooked app's own account API (Cainiao Login.getUserId / PDD q1.e.X),
     * never a heuristic value scanned out of a response body. Anything that binds captured data
     * to an account — e.g. the Cainiao outbound code — must use this and nothing else.
     * Empty when the app's login SDK cannot answer.
     */
    fun supplierUid(): String = try {
        accountSupplier?.invoke()?.uid.orEmpty()
    } catch (_: Throwable) {
        ""
    }

    fun syncFromSupplier() {
        val a = try {
            accountSupplier?.invoke()
        } catch (_: Throwable) {
            null
        } ?: return
        if (a.uid.isEmpty()) return
        synchronized(recentLock) {
            if (a.uid != currentUid) {
                currentUid = a.uid
                currentLabel = ""
                currentPhone = ""
            }
            if (a.label.isNotEmpty()) currentLabel = a.label
            if (a.phone.isNotEmpty()) currentPhone = a.phone
        }
    }

    /**
     * Account identity captured directly from an app hook (e.g. PDD q1.e.X()).
     * Empty label/phone never erase a previously seen non-empty value for the same uid.
     */
    fun onAccount(app: String, uid: String, label: String = "", phone: String = "", logger: ((String) -> Unit)? = null) {
        if (uid.isEmpty()) return
        synchronized(recentLock) {
            if (uid != currentUid) {
                currentUid = uid
                currentLabel = ""
                currentPhone = ""
            }
            if (label.isNotEmpty()) currentLabel = label
            if (phone.isNotEmpty()) currentPhone = phone
        }
        val sig = "account|$app|$uid|$currentLabel|$currentPhone"
        if (remember(sig)) {
            StoreClient.ingest(IngestPayload(app, uid, currentLabel, currentPhone, emptyList()))
            logger?.invoke("account[$app] updated")
        }
    }

    private val credentialSigs = ArrayDeque<String>()

    /**
     * Stores a login credential for [uid] so the module app can later query this account
     * without the target app being in the foreground. Multiple accounts = multiple rows.
     * Never log the token value.
     */
    fun onCredential(app: String, uid: String, token: String, kind: String, logger: ((String) -> Unit)? = null) {
        if (uid.isEmpty() || token.isEmpty()) return
        val sig = "$app|$uid|${token.hashCode()}|$kind"
        synchronized(recentLock) {
            if (credentialSigs.contains(sig)) return
            credentialSigs.addLast(sig)
            while (credentialSigs.size > 32) credentialSigs.removeFirst()
        }
        StoreClient.ingest(
            IngestPayload(app = app, uid = uid, label = currentLabel, phone = currentPhone, token = token, tokenKind = kind)
        )
        logger?.invoke("credential[$app] updated")
    }

    /** Called for every captured response body (already decrypted/decoded JSON text). */
    fun onJson(app: String, source: String, text: String, logger: ((String) -> Unit)? = null) {
        try {
            if (text.length > 4_000_000) return
            syncFromSupplier()
            val f = JsonScan.scan(app, text)
            if (f.isEmpty) {
                if (JsonScan.looksInteresting(text)) {
                    logger?.invoke("scan-empty[$app] len=${text.length}")
                }
                return
            }

            // Authoritative logged-in UID from accountSupplier (PDD q1.e.X / Cainiao Login.getUserId)
            // always wins over heuristic JSON-scanned UIDs so receiver/order fields never spawn phantom accounts.
            val acc = f.accounts.lastOrNull()
            if (acc != null && acc.uid.isNotEmpty() && !acc.uid.startsWith("phone:")) {
                synchronized(recentLock) {
                    if (currentUid.isEmpty() || currentUid == "unknown") {
                        currentUid = acc.uid
                    }
                    if (acc.uid == currentUid) {
                        if (acc.label.isNotEmpty() && currentLabel.isEmpty()) currentLabel = acc.label
                        if (acc.phone.isNotEmpty() && currentPhone.isEmpty()) currentPhone = acc.phone
                    }
                }
            }
            if (currentUid.isEmpty() && f.parcels.isNotEmpty()) currentUid = "unknown"

            val uid = currentUid
            val label = currentLabel
            val phone = currentPhone

            val sig = buildString {
                append(app).append('|').append(uid).append('|')
                for (p in f.parcels) {
                    append(p.pickupCode).append(',').append(p.trackingNo).append(',')
                    if (!p.purchase.isEmpty) append(p.purchase.hashCode()).append(',')
                    append(p.status).append(',').append(p.stationName).append(',')
                    append(p.carrier).append(',').append(p.shelf).append(',').append(p.barcode).append(';')
                }
                f.accounts.forEach { append(it.uid).append(',') }
            }
            if (!remember(sha1Key(sig))) return

            val parcels: List<Parcel> = f.parcels.map {
                it.copy(
                    key = sha1Key(app + "|" + uid + "|" + it.pickupCode + "|" + it.trackingNo + "|" + it.stationName),
                    app = app,
                    accountUid = uid,
                    accountLabel = label,
                )
            }
            StoreClient.ingest(IngestPayload(app = app, uid = uid, label = label, phone = phone, parcels = parcels))
            logger?.invoke(
                "capture[$app] parcels=${parcels.size} pickup=${parcels.count { it.pickupCode.isNotEmpty() }}"
            )
        } catch (t: Throwable) {
            logger?.invoke("capture[$app] failed: ${t.javaClass.simpleName}")
        }
    }

    private fun remember(sig: String): Boolean {
        synchronized(recentLock) {
            if (recent.contains(sig)) return false
            recent.addLast(sig)
            while (recent.size > 128) recent.removeFirst()
            return true
        }
    }

    private fun sha1Key(s: String): String {
        return try {
            val md = java.security.MessageDigest.getInstance("SHA-1")
            val d = md.digest(s.toByteArray())
            d.joinToString("") { "%02x".format(it) }.take(24)
        } catch (_: Throwable) {
            s.hashCode().toUInt().toString(16)
        }
    }
}
