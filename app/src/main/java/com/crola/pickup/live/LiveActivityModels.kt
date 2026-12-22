package com.crola.pickup.live

import com.crola.pickup.R

/** Supported system-level live activity delivery backends. */
enum class LiveActivityAdapterType(val displayName: String, val shortLabel: String) {
    ANDROID16_NATIVE("Android 16 原生实时更新", "Android 16 Live Updates"),
    COLOROS_FLUID_CLOUD("ColorOS 流体云（Android 16）", "ColorOS Fluid Cloud"),
    XIAOMI_HYPER_ISLAND("小米 HyperOS 超级岛", "HyperOS Super Island"),
    STANDARD_NOTIFICATION("标准通知（降级兼容）", "标准通知"),
}

enum class LiveTimerMode { COUNT_UP, COUNT_DOWN }

data class LiveActivityTimer(
    val mode: LiveTimerMode,
    /** Epoch ms: start time for COUNT_UP, target end time for COUNT_DOWN. */
    val targetTimeMillis: Long,
)

data class LiveProgressSegment(
    val length: Int,
    val color: Int,
)

data class LiveActivityProgress(
    val current: Int,
    val max: Int = 100,
    val indeterminate: Boolean = false,
    val segments: List<LiveProgressSegment> = emptyList(),
)

/** One waiting-pickup item rendered inside an expanded Live Activity / Super Island card. */
data class LivePickupItem(
    val key: String,
    val app: String,
    val pickupCode: String,
    val station: String,
    val carrier: String = "",
    val shelf: String = "",
)

/** Unified live activity content payload shared by every vendor adapter. */
data class LiveActivityPayload(
    val id: String = ID_PICKUP_SUMMARY,
    val title: String,
    val subtitle: String,
    /** Concise status-bar capsule chip text (recommended <= 7 CJK chars). */
    val shortChipText: String,
    val subText: String = "",
    val badgeCount: Int = 0,
    val accentColor: Int = DEFAULT_ACCENT_COLOR,
    val iconRes: Int = R.drawable.ic_pickup_notif,
    val progress: LiveActivityProgress? = null,
    val timer: LiveActivityTimer? = null,
    val ongoing: Boolean = true,
    val silentUpdate: Boolean = false,
    val openParcelKey: String? = null,
    /** All waiting pickup items displayed inside the expanded island / notification card. */
    val items: List<LivePickupItem> = emptyList(),
    /** Preferred outbound barcode channel ("cainiao" or "pdd") when tapping the primary outbound CTA. */
    val defaultOutboundChannel: String = "cainiao",
) {
    companion object {
        const val ID_PICKUP_SUMMARY = "pickup_summary"
        const val ID_DIAGNOSTIC_TEST = "pickup_live_test"
        const val DEFAULT_ACCENT_COLOR: Int = 0xFF1D5D51.toInt()
        const val READY_ALERT_COLOR: Int = 0xFFB0472F.toInt()
    }
}

/** Snapshot of device, OS, vendor and permission capabilities for live activities. */
data class LiveActivityCapabilities(
    val manufacturer: String,
    val brand: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val hyperOsVersion: String,
    val colorOsVersion: String,
    val notificationsEnabled: Boolean,
    val hasPostNotificationsPermission: Boolean,
    val supportsAndroid16Api: Boolean,
    val canPostPromotedNotifications: Boolean,
    val isXiaomiDevice: Boolean,
    val hasHyperIslandFeature: Boolean,
    val hasHyperFocusPermission: Boolean,
    val isHyperIslandSupported: Boolean,
    val isColorOsDevice: Boolean,
    val autoSelectedAdapter: LiveActivityAdapterType,
    val selectionReason: String,
)

data class LiveActivityResult(
    val ok: Boolean,
    val adapter: LiveActivityAdapterType,
    val notificationId: Int,
    val promotable: Boolean? = null,
    val detail: String,
)
