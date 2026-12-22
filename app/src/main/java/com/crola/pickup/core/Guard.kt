package com.crola.pickup.core

import com.crola.pickup.model.AccountInfo
import com.crola.pickup.model.ModuleConfig
import com.crola.pickup.model.Parcel

/**
 * Guard-phone support ("常驻手机号").
 *
 * The module app persists the number; every hooked process polls the config through the
 * store provider (cheap local Binder call, cached for [TTL_MS]). Two uses:
 *
 *  1. Filter/label: parcels that carry a phone tail equal to the guard phone's last 4
 *     digits are flagged as guard-matched in the pickup card UI.
 *  2. Auto query: apps that expose a callable pickup-by-phone path kick a refresh when
 *     the host app comes to foreground and the config changed. App-specific triggers
 *     live in the hook installers (see [AutoRefresh]).
 */
object Guard {
    private const val TTL_MS = 30_000L

    @Volatile
    private var cached: ModuleConfig? = null
    @Volatile
    private var fetchedAt = 0L

    fun config(force: Boolean = false): ModuleConfig {
        val now = System.currentTimeMillis()
        val c = cached
        if (!force && c != null && now - fetchedAt < TTL_MS) return c
        val fresh = StoreClient.config() ?: c ?: ModuleConfig()
        cached = fresh
        fetchedAt = now
        return fresh
    }

    fun guardTail(): String {
        val d = config().guardPhone.filter { it.isDigit() }
        return if (d.length >= 4) d.takeLast(4) else ""
    }

    fun matches(parcel: Parcel): Boolean {
        val tail = guardTail()
        if (tail.isEmpty()) return false
        val pt = parcel.phoneTail.ifEmpty { phoneTailOf(parcel.raw) }
        return pt.isNotEmpty() && pt == tail
    }

    private fun phoneTailOf(raw: String): String {
        if (raw.isEmpty()) return ""
        val m = Regex("\"phone\"\\s*:\\s*\"([^\"]{4,20})\"").find(raw) ?: return ""
        val d = m.groupValues[1].filter { it.isDigit() }
        return if (d.length >= 4) d.takeLast(4) else ""
    }

    fun describe(account: AccountInfo?): String = account?.uid ?: ""
}

/**
 * Periodic pickup-code refresh scheduler for the hooked app process.
 *
 * The task is not a background service: it piggybacks on the host app's own main looper,
 * runs only while that app process is alive, and only calls app-specific triggers that
 * the recon has verified to be callable from inside the process.
 */
object AutoRefresh {
    private var installed = false
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val task = object : Runnable {
        override fun run() {
            try {
                val c = Guard.config()
                if (c.autoFetch && c.guardPhone.isNotEmpty()) {
                    trigger()
                }
            } catch (_: Throwable) {
            }
            handler.postDelayed(this, 5 * 60_000L)
        }
    }

    /** Per-app trigger; no-op until a verified callable path exists. */
    @Volatile
    var trigger: () -> Unit = {}

    fun install(trigger: () -> Unit) {
        trigger.let { this.trigger = it }
        if (installed) return
        installed = true
        handler.postDelayed(task, 20_000L)
    }
}
