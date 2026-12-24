package com.crola.pickup.live

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import com.crola.pickup.model.Apps
import com.crola.pickup.ui.ParcelState
import com.crola.pickup.ui.ParcelUi
import com.crola.pickup.ui.canonicalCarrier

/**
 * Facade & adapter router for system-level Live Activities (灵动岛 / 超级岛 / 流体云 / Android 16).
 *
 * Selection order:
 *  1. Android 16 (API 36+) native Live Updates (`Notification.ProgressStyle` + `POST_PROMOTED_NOTIFICATIONS`)
 *     — routed to [ColorOsFluidCloudAdapter] on OPPO/OnePlus/realme or [Android16LiveUpdateAdapter] otherwise
 *     when the system grants promoted live-update capability.
 *  2. Xiaomi HyperOS Super Island ([XiaomiHyperIslandAdapter] via HyperIsland-ToolKit, Apache-2.0)
 *     on Xiaomi/Redmi/POCO devices when `HyperIslandNotification.isSupported(ctx)` is true
 *     (and Android 16 promoted permission is not yet granted or OS < 16).
 *  3. Android 16 native ProgressStyle notification (even without status-bar elevation) on API 36+.
 *  4. [StandardNotificationAdapter] fallback on all remaining Android 9+ devices.
 */
object LiveActivityManager {

    private const val PREFS = "pickup_live_prefs"
    private const val KEY_ENABLED = "live_enabled"
    private const val KEY_PREFERRED_ADAPTER = "live_preferred_adapter"

    private val adapters: Map<LiveActivityAdapterType, LiveActivityAdapter> = mapOf(
        LiveActivityAdapterType.ANDROID16_NATIVE to Android16LiveUpdateAdapter(),
        LiveActivityAdapterType.COLOROS_FLUID_CLOUD to ColorOsFluidCloudAdapter(),
        LiveActivityAdapterType.XIAOMI_HYPER_ISLAND to XiaomiHyperIslandAdapter(),
        LiveActivityAdapterType.STANDARD_NOTIFICATION to StandardNotificationAdapter(),
    )

    @Volatile
    private var lastSummarySignature: String = ""

    fun isEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) {
            lastSummarySignature = ""
            end(ctx, LiveActivityPayload.ID_PICKUP_SUMMARY)
        }
    }

    /** Optional user override; null means automatic capability-based routing. */
    fun preferredAdapter(ctx: Context): LiveActivityAdapterType? {
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_PREFERRED_ADAPTER, null) ?: return null
        return runCatching { LiveActivityAdapterType.valueOf(raw) }.getOrNull()
    }

    fun setPreferredAdapter(ctx: Context, type: LiveActivityAdapterType?) {
        val editor = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (type == null) editor.remove(KEY_PREFERRED_ADAPTER) else editor.putString(KEY_PREFERRED_ADAPTER, type.name)
        editor.apply()
    }

    fun inspectCapabilities(ctx: Context): LiveActivityCapabilities {
        val maker = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        val model = Build.MODEL.orEmpty()
        val sdk = Build.VERSION.SDK_INT
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val notifEnabled = nm?.areNotificationsEnabled() == true
        val hasPostPerm = LiveNotificationSupport.hasPostPermission(ctx)
        val supportsA16 = sdk >= Build.VERSION_CODES.BAKLAVA
        val canPromote = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && nm != null) {
            runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)
        } else {
            false
        }

        val isXiaomi = XiaomiHyperIslandAdapter.isXiaomiDevice()

        val isColorOs = maker.equals("OPPO", ignoreCase = true) ||
            brand.equals("OPPO", ignoreCase = true) ||
            maker.equals("OnePlus", ignoreCase = true) ||
            brand.equals("OnePlus", ignoreCase = true) ||
            maker.equals("realme", ignoreCase = true) ||
            brand.equals("realme", ignoreCase = true)

        val hyperOsVer = sysProp("ro.mi.os.version.incremental")
            .ifEmpty { sysProp("ro.mi.os.version.name") }
            .ifEmpty { sysProp("ro.miui.ui.version.name") }
        val colorOsVer = sysProp("ro.build.version.oplusrom")
            .ifEmpty { sysProp("ro.build.version.opporom") }

        val hasIslandFeature = isXiaomi && XiaomiHyperIslandAdapter.hasIslandFeature()
        val hasFocusPerm = isXiaomi && XiaomiHyperIslandAdapter.hasFocusPermission(ctx)
        val hyperSupported = isXiaomi && hasIslandFeature && hasFocusPerm

        val (selected, reason) = chooseAdapter(
            hasPostPerm = hasPostPerm,
            supportsA16 = supportsA16,
            canPromote = canPromote,
            isXiaomi = isXiaomi,
            hyperSupported = hyperSupported,
            isColorOs = isColorOs,
        )

        return LiveActivityCapabilities(
            manufacturer = maker,
            brand = brand,
            model = model,
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = sdk,
            hyperOsVersion = hyperOsVer,
            colorOsVersion = colorOsVer,
            notificationsEnabled = notifEnabled,
            hasPostNotificationsPermission = hasPostPerm,
            supportsAndroid16Api = supportsA16,
            canPostPromotedNotifications = canPromote,
            isXiaomiDevice = isXiaomi,
            hasHyperIslandFeature = hasIslandFeature,
            hasHyperFocusPermission = hasFocusPerm,
            isHyperIslandSupported = hyperSupported,
            isColorOsDevice = isColorOs,
            autoSelectedAdapter = selected,
            selectionReason = reason,
        )
    }

    private fun chooseAdapter(
        hasPostPerm: Boolean,
        supportsA16: Boolean,
        canPromote: Boolean,
        isXiaomi: Boolean,
        hyperSupported: Boolean,
        isColorOs: Boolean,
    ): Pair<LiveActivityAdapterType, String> {
        if (!hasPostPerm) {
            return LiveActivityAdapterType.STANDARD_NOTIFICATION to "未授予通知权限，请先开启通知权限"
        }
        if (supportsA16 && canPromote) {
            return if (isColorOs) {
                LiveActivityAdapterType.COLOROS_FLUID_CLOUD to "Android 16 + ColorOS，系统已授权实时更新（优先原生 API）"
            } else {
                LiveActivityAdapterType.ANDROID16_NATIVE to "Android 16 原生实时更新已就绪（优先原生 API）"
            }
        }
        if (isXiaomi && hyperSupported) {
            return LiveActivityAdapterType.XIAOMI_HYPER_ISLAND to
                if (supportsA16) "小米 HyperOS 超级岛焦点通知已就绪（原生实时更新未授权时自动补齐）"
                else "小米 HyperOS 超级岛已就绪"
        }
        if (supportsA16) {
            return if (isColorOs) {
                LiveActivityAdapterType.COLOROS_FLUID_CLOUD to "Android 16 ColorOS ProgressStyle 通知（尚未授予状态栏提升权限）"
            } else {
                LiveActivityAdapterType.ANDROID16_NATIVE to "Android 16 ProgressStyle 通知（尚未授予状态栏实时更新提升权限，将显示为通知栏实时卡）"
            }
        }
        return LiveActivityAdapterType.STANDARD_NOTIFICATION to "当前系统不支持原生灵动岛协议，已自动降级为标准通知"
    }

    /**
     * Create or update a live activity. Automatically downgrades to [StandardNotificationAdapter]
     * if the selected adapter is unavailable or throws.
     */
    fun startOrUpdate(
        ctx: Context,
        payload: LiveActivityPayload,
        overrideAdapter: LiveActivityAdapterType? = null,
    ): LiveActivityResult {
        val caps = inspectCapabilities(ctx)
        val chosenType = overrideAdapter ?: preferredAdapter(ctx) ?: caps.autoSelectedAdapter
        val primary = adapters[chosenType] ?: adapters.getValue(LiveActivityAdapterType.STANDARD_NOTIFICATION)

        if (primary.isAvailable(ctx, caps)) {
            val res = primary.startOrUpdate(ctx, payload)
            if (res.ok) return res
        }

        // Automatic fallback to standard notification if a vendor/API36 path fails.
        if (chosenType != LiveActivityAdapterType.STANDARD_NOTIFICATION && caps.hasPostNotificationsPermission) {
            val fallback = adapters.getValue(LiveActivityAdapterType.STANDARD_NOTIFICATION)
            val fb = fallback.startOrUpdate(ctx, payload)
            return fb.copy(detail = "${chosenType.shortLabel} 不可用，已自动降级：${fb.detail}")
        }

        return LiveActivityResult(
            ok = false,
            adapter = chosenType,
            notificationId = LiveNotificationSupport.notificationIdFor(payload.id),
            detail = if (!caps.hasPostNotificationsPermission) "未授予通知权限（POST_NOTIFICATIONS）" else "当前适配器不可用",
        )
    }

    fun end(ctx: Context, id: String = LiveActivityPayload.ID_PICKUP_SUMMARY): Boolean {
        if (id == LiveActivityPayload.ID_PICKUP_SUMMARY) lastSummarySignature = ""
        return LiveNotificationSupport.cancelNotification(ctx, id)
    }

    /**
     * Syncs the system live activity with the user's current parcels.
     * Lists ALL waiting pickup codes in the expanded Island / Live Update card with direct
     * 菜鸟出库码 & 拼多多出库码 triggers; dismisses cleanly when 0 waiting parcels remain.
     */
    fun syncParcels(ctx: Context, items: List<ParcelUi>, force: Boolean = false): LiveActivityResult? {
        if (!isEnabled(ctx)) return null
        val ready = deduplicateReady(items.filter { it.state == ParcelState.READY })
        if (ready.isEmpty()) {
            if (lastSummarySignature.isNotEmpty() || force) {
                end(ctx, LiveActivityPayload.ID_PICKUP_SUMMARY)
            }
            return null
        }

        val top = ready.first()
        val liveItems = ready.map { ui ->
            LivePickupItem(
                key = ui.key,
                app = ui.parcel.app,
                pickupCode = ui.pickupCode,
                station = ui.placeLine,
                carrier = canonicalCarrier(ui.parcel.carrier),
                shelf = ui.parcel.shelf,
            )
        }
        val subtitle = buildString {
            if (top.pickupCode.isNotEmpty()) {
                append(top.pickupCode)
                if (top.placeLine.isNotEmpty()) append(" · ").append(top.placeLine)
            } else {
                append(top.placeLine)
            }
            if (ready.size > 1) append(" 等 ${ready.size} 件")
        }
        val chip = if (top.pickupCode.isNotEmpty() && ready.size == 1) {
            top.pickupCode.take(10)
        } else {
            "${ready.size}件待取"
        }
        val defaultChannel = if (ready.first().parcel.app == Apps.PDD) "pdd" else "cainiao"
        val sig = ready.joinToString("|") { "${it.key}:${it.pickupCode}:${it.placeLine}" }
        val silent = lastSummarySignature.isNotEmpty() && !force
        if (!force && sig == lastSummarySignature) return null
        lastSummarySignature = sig

        return startOrUpdate(
            ctx = ctx,
            payload = LiveActivityPayload(
                id = LiveActivityPayload.ID_PICKUP_SUMMARY,
                title = "待取件快递 ${ready.size} 件",
                subtitle = subtitle,
                shortChipText = chip,
                subText = "快捷出库",
                badgeCount = ready.size,
                accentColor = LiveActivityPayload.READY_ALERT_COLOR,
                progress = null,
                ongoing = true,
                silentUpdate = silent,
                openParcelKey = top.key,
                items = liveItems,
                defaultOutboundChannel = defaultChannel,
            ),
        )
    }

    private fun deduplicateReady(ready: List<ParcelUi>): List<ParcelUi> {
        if (ready.size <= 1) return ready
        val seenTrack = HashSet<String>(ready.size)
        val seenCode = HashSet<String>(ready.size)
        val out = ArrayList<ParcelUi>(ready.size)
        for (ui in ready) {
            val tn = ui.parcel.trackingNo.trim().uppercase()
            val code = ui.pickupCode.filter { it.isLetterOrDigit() }.uppercase()
            if (tn.isNotEmpty() && !seenTrack.add(tn)) continue
            if (tn.isEmpty() && code.isNotEmpty() && !seenCode.add(code)) continue
            if (code.isNotEmpty()) seenCode.add(code)
            out.add(ui)
        }
        return out
    }

    @SuppressLint("PrivateApi")
    private fun sysProp(key: String): String {
        return try {
            val c = Class.forName("android.os.SystemProperties")
            val m = c.getMethod("get", String::class.java, String::class.java)
            (m.invoke(null, key, "") as? String).orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }
}
