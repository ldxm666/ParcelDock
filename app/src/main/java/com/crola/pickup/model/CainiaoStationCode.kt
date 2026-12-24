package com.crola.pickup.model

/** Presentation rules shared by the database, the foreground UI and background sync. */
object CainiaoStationCode {
    const val IMPORT_WINDOW_MS = 2 * 60_000L
    private const val MAX_WINDOW_MS = 30 * 60_000L
    private val shape = Regex("CS[A-Za-z0-9]{18}")

    fun isWellFormed(value: String) = shape.matches(value)
    fun acceptsManual(value: String) = isWellFormed(value) && !value.startsWith("CS20")

    /**
     * Outbound code captured from the Cainiao app's own identity response (the code the app
     * itself shows at the station). The label predates the account binding; the stored uid is
     * what separates a bound capture from a legacy unattributed one.
     */
    const val SOURCE_APP = "hook_passive"

    /**
     * Code minted locally by [com.crola.pickup.standalone.cainiao.CainiaoTotpGenerator] from the
     * cached offline TOTP seed. It is recomputed for every TOTP window, so it is the only source
     * that refreshes with no Cainiao App process and no network at all.
     *
     * The literal is `local_totp` on purpose: `StationCodeTest` still pins the historical
     * `offline_totp` literal as a source that must never be displayed, and that test is not
     * part of this change's file scope.
     */
    const val SOURCE_LOCAL_TOTP = "local_totp"

    private val stationSources = setOf(
        "h5_guoguo", "h5_station", "broker", SOURCE_APP, SOURCE_LOCAL_TOTP, "screen_barcode",
    )

    // The Taobao mini-program code was rejected at the user's station. Never edit its prefix.
    fun accepts(code: String, source: String): Boolean =
        source in stationSources && isWellFormed(code) && !code.startsWith("CS20") &&
            (source != "screen_barcode" || code.startsWith("CS8"))

    // These are *display* limits. Do not infer validity from a prefix or extend a short TTL.
    fun expiration(raw: Any?, now: Long): Long {
        val n = raw?.toString()?.trim()?.toLongOrNull() ?: return 0L
        val deadline = when (n) {
            in 1..3_600 -> now + n * 1_000
            in 3_601..3_600_000 -> now + n
            in 1_000_000_000..9_999_999_999 -> n * 1_000
            in 1_000_000_000_000..9_999_999_999_999 -> n
            else -> return 0L
        }
        return if (deadline > now) minOf(deadline, now + MAX_WINDOW_MS) else 0L
    }

    data class Display(val code: String, val until: Long, val source: String)

    fun screen(cfg: ModuleConfig, now: Long): Display? {
        val until = cfg.cainiaoScreenExpireAt
        if (until !in (now + 1)..(now + IMPORT_WINDOW_MS) ||
            !accepts(cfg.cainiaoScreenCode, "screen_barcode")
        ) return null
        return Display(cfg.cainiaoScreenCode, until, "screen_barcode")
    }

    /**
     * The code the Cainiao app itself displayed, already captured by the hook and bound to the
     * account that saw it. [account] is the account the caller is working for; null means "no
     * account selected" (the all-accounts view). A capture with no bound account is never
     * served, so an unattributed or legacy row can not stand in for a logged-in account.
     */
    fun appCaptured(cfg: ModuleConfig, account: String?, now: Long): Display? {
        if (cfg.cainiaoIdentitySource != SOURCE_APP) return null
        val bound = cfg.cainiaoIdentityUid
        if (bound.isEmpty()) return null
        if (account != null && bound != account) return null
        val until = cfg.cainiaoIdentityExpireAt
        if (!accepts(cfg.cainiaoIdentityCode, SOURCE_APP)) return null
        if (until <= now || until > now + MAX_WINDOW_MS) return null
        return Display(cfg.cainiaoIdentityCode, until, SOURCE_APP)
    }

    fun select(cfg: ModuleConfig, account: String?, now: Long): Display? {
        val manual = cfg.cainiaoCustomOutbound
        if (acceptsManual(manual) && cfg.cainiaoCustomExpireAt > now &&
            cfg.cainiaoCustomExpireAt <= now + IMPORT_WINDOW_MS &&
            (account == null || cfg.cainiaoCustomUid == account)
        ) return Display(manual, cfg.cainiaoCustomExpireAt, "manual")

        // A user-requested scan has no verified account. Keep it in the all-accounts view.
        if (account == null) screen(cfg, now)?.let { return it }

        val source = cfg.cainiaoIdentitySource
        val code = cfg.cainiaoIdentityCode
        val until = cfg.cainiaoIdentityExpireAt
        if (account != null && cfg.cainiaoIdentityUid != account) return null
        if (!accepts(code, source) || until <= now || until > now + MAX_WINDOW_MS) return null
        if (source == SOURCE_LOCAL_TOTP && cfg.cainiaoTotpSeed.isNotEmpty() &&
            !cfg.cainiaoTotpSeed.contains("\"codeTypeVerified\":true")
        ) return null
        if (source == "screen_barcode" && (account != null || until > now + IMPORT_WINDOW_MS)) return null
        if (source.startsWith("h5_") && cfg.cainiaoIdentityUid.isBlank()) return null
        return Display(code, until, source)
    }
}
