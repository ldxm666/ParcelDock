package com.crola.pickup.live

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.os.Build
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.view.View
import android.widget.RemoteViews
import com.crola.pickup.MainActivity
import com.crola.pickup.R
import com.crola.pickup.model.Apps
import com.crola.pickup.ui.live.QuickOutboundActivity

/**
 * Adapter contract for system-level Live Activities / Dynamic Island surfaces.
 *
 * All implementations rely exclusively on official Android notification APIs or
 * vendor-documented notification extras — never Root, Xposed, overlays or Accessibility.
 */
interface LiveActivityAdapter {
    val type: LiveActivityAdapterType
    val displayName: String get() = type.displayName

    fun isAvailable(ctx: Context, caps: LiveActivityCapabilities): Boolean

    fun startOrUpdate(ctx: Context, payload: LiveActivityPayload): LiveActivityResult

    fun end(ctx: Context, id: String): Boolean
}

internal object LiveNotificationSupport {
    const val CHANNEL_LIVE_ALERT = "pickup_live_activity"
    const val CHANNEL_LIVE_QUIET = "pickup_live_activity_quiet"
    const val EXTRA_OPEN_PARCEL_KEY = "live_open_parcel_key"
    const val EXTRA_OUTBOUND_CHANNEL = "live_outbound_channel"

    fun notificationIdFor(id: String): Int = when (id) {
        LiveActivityPayload.ID_PICKUP_SUMMARY -> 2101
        LiveActivityPayload.ID_DIAGNOSTIC_TEST -> 2199
        else -> 2200 + (id.hashCode() and 0x0FFF)
    }

    fun hasPostPermission(ctx: Context): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun ensureChannels(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_LIVE_ALERT) == null) {
            val ch = NotificationChannel(
                CHANNEL_LIVE_ALERT,
                "待取件实时活动",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "待取件快递实时提示（支持 Android 16 实时更新、小米超级岛与 ColorOS 流体云）"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(true)
            }
            nm.createNotificationChannel(ch)
        }
        if (nm.getNotificationChannel(CHANNEL_LIVE_QUIET) == null) {
            val ch = NotificationChannel(
                CHANNEL_LIVE_QUIET,
                "待取件静默更新",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "用于待取件数量与进度的静默更新，不打断当前操作"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    fun contentIntent(ctx: Context, payload: LiveActivityPayload): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (!payload.openParcelKey.isNullOrEmpty()) {
                putExtra(EXTRA_OPEN_PARCEL_KEY, payload.openParcelKey)
            }
        }
        return PendingIntent.getActivity(
            ctx,
            notificationIdFor(payload.id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Opens the translucent 100%-brightness Quick Outbound Barcode overlay directly from the Island. */
    fun quickOutboundIntent(ctx: Context, channel: String, requestCode: Int): PendingIntent {
        val intent = Intent(ctx, QuickOutboundActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OUTBOUND_CHANNEL, channel)
        }
        return PendingIntent.getActivity(
            ctx,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Copies a pickup code to clipboard silently without leaving the current screen. */
    fun copyCodeIntent(ctx: Context, code: String, requestCode: Int): PendingIntent {
        val intent = Intent(ctx, LiveIslandActionReceiver::class.java).apply {
            action = LiveIslandActionReceiver.ACTION_COPY_CODE
            putExtra(LiveIslandActionReceiver.EXTRA_CODE, code)
        }
        return PendingIntent.getBroadcast(
            ctx,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Builds a high-contrast multi-line listing of ALL waiting pickup codes for Android 16 BigTextStyle. */
    fun formatAllCodesBigText(payload: LiveActivityPayload): CharSequence {
        if (payload.items.isEmpty()) return payload.subtitle
        val sb = SpannableStringBuilder()
        val shown = payload.items.take(MAX_BIG_TEXT_ROWS)
        shown.forEachIndexed { idx, item ->
            if (idx > 0) sb.append('\n')
            // Platform color dot (blue=菜鸟, coral=拼多多, teal=截屏/其他) — vivid in both Light & Dark mode.
            val dotStart = sb.length
            sb.append("● ")
            val dotColor = when (item.app) {
                Apps.CAINIAO -> 0xFF1966C0.toInt()
                Apps.PDD -> 0xFFD9482B.toInt()
                Apps.JD -> 0xFFD63230.toInt()
                Apps.DOUYIN -> 0xFF0E8A9B.toInt()
                Apps.XIANYU -> 0xFFDE9A14.toInt()
                else -> 0xFF1D5D51.toInt()
            }
            sb.setSpan(ForegroundColorSpan(dotColor), dotStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.78f), dotStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            // Bold, slightly enlarged pickup code in primary system ink (auto-adapts to Light/Dark Island).
            val codeText = item.pickupCode.ifEmpty { "待取件" }
            val codeStart = sb.length
            sb.append(codeText)
            sb.setSpan(StyleSpan(Typeface.BOLD), codeStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(1.06f), codeStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)

            val tail = buildList(3) {
                if (item.station.isNotEmpty()) add(item.station.take(24))
                if (item.carrier.isNotEmpty() && !item.station.contains(item.carrier)) add(item.carrier)
                if (item.shelf.isNotEmpty()) add("货架${item.shelf}")
            }.joinToString(" · ")
            if (tail.isNotEmpty()) {
                val tailStart = sb.length
                sb.append("  ").append(tail)
                sb.setSpan(ForegroundColorSpan(0xFF73777E.toInt()), tailStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(RelativeSizeSpan(0.92f), tailStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        val extra = payload.items.size - shown.size
        if (extra > 0) {
            val moreStart = sb.length
            sb.append("\n+ 其余 ").append(extra.toString()).append(" 件，点此查看全部")
            sb.setSpan(ForegroundColorSpan(0xFF73777E.toInt()), moreStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sb.setSpan(RelativeSizeSpan(0.90f), moreStart, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    /** Plain-text multi-line version for HyperOS param_v2 baseInfo.content. */
    fun formatAllCodesPlain(payload: LiveActivityPayload): String {
        if (payload.items.isEmpty()) return payload.subtitle
        val shown = payload.items.take(4)
        val lines = shown.map { item ->
            val code = item.pickupCode.ifEmpty { "待取" }
            val stn = item.station.ifEmpty { item.carrier }.take(24)
            if (stn.isNotEmpty()) "$code  $stn" else code
        }
        val extra = payload.items.size - shown.size
        return if (extra > 0) (lines + "+ 其余 $extra 件").joinToString("\n") else lines.joinToString("\n")
    }

    /** Builds light or dark custom RemoteViews listing up to 5 pickup codes + direct outbound buttons. */
    fun buildIslandRemoteViews(
        ctx: Context,
        payload: LiveActivityPayload,
        dark: Boolean,
    ): RemoteViews {
        val layoutId = if (dark) R.layout.island_pickup_dark else R.layout.island_pickup_light
        val rv = RemoteViews(ctx.packageName, layoutId)
        val openAll = contentIntent(ctx, payload)
        rv.setOnClickPendingIntent(R.id.island_root, openAll)
        rv.setTextViewText(R.id.island_title, payload.title)
        rv.setTextViewText(
            R.id.island_count_badge,
            if (payload.badgeCount > 0) "${payload.badgeCount} 件待取" else payload.shortChipText,
        )

        val rowIds = intArrayOf(R.id.island_row_0, R.id.island_row_1, R.id.island_row_2, R.id.island_row_3, R.id.island_row_4)
        val codeIds = intArrayOf(R.id.island_code_0, R.id.island_code_1, R.id.island_code_2, R.id.island_code_3, R.id.island_code_4)
        val stationIds = intArrayOf(R.id.island_station_0, R.id.island_station_1, R.id.island_station_2, R.id.island_station_3, R.id.island_station_4)
        val copyIds = intArrayOf(R.id.island_copy_0, R.id.island_copy_1, R.id.island_copy_2, R.id.island_copy_3, R.id.island_copy_4)

        val items = payload.items
        val baseReq = notificationIdFor(payload.id) * 16
        if (items.isEmpty()) {
            rv.setViewVisibility(rowIds[0], View.VISIBLE)
            rv.setTextViewText(codeIds[0], payload.shortChipText.ifEmpty { "待取件" })
            rv.setTextViewText(stationIds[0], payload.subtitle)
            rv.setViewVisibility(copyIds[0], View.GONE)
            for (i in 1 until rowIds.size) rv.setViewVisibility(rowIds[i], View.GONE)
            rv.setViewVisibility(R.id.island_more, View.GONE)
        } else {
            for (i in rowIds.indices) {
                if (i < items.size) {
                    val it = items[i]
                    val code = it.pickupCode.ifEmpty { "待取" }
                    // 单行卡片：具体柜位地址（如「XX小区3栋架空层丰巢柜」）较长时不再拼快递公司，避免地址被 ellipsize 截断。
                    val place = buildList(2) {
                        if (it.station.isNotEmpty()) add(it.station)
                        val roomForCarrier = it.station.length <= 12
                        if (it.carrier.isNotEmpty() && !it.station.contains(it.carrier) && roomForCarrier) add(it.carrier)
                    }.joinToString(" · ").ifEmpty { "快递包裹" }
                    rv.setViewVisibility(rowIds[i], View.VISIBLE)
                    rv.setTextViewText(codeIds[i], code)
                    rv.setTextViewText(stationIds[i], place)
                    if (it.pickupCode.isNotEmpty()) {
                        rv.setViewVisibility(copyIds[i], View.VISIBLE)
                        val copyPi = copyCodeIntent(ctx, it.pickupCode, baseReq + 10 + i)
                        rv.setOnClickPendingIntent(codeIds[i], copyPi)
                        rv.setOnClickPendingIntent(copyIds[i], copyPi)
                    } else {
                        rv.setViewVisibility(copyIds[i], View.GONE)
                    }
                } else {
                    rv.setViewVisibility(rowIds[i], View.GONE)
                }
            }
            val overflow = items.size - rowIds.size
            if (overflow > 0) {
                rv.setViewVisibility(R.id.island_more, View.VISIBLE)
                rv.setTextViewText(R.id.island_more, "+ 其余 $overflow 件待取，点此查看全部")
            } else {
                rv.setViewVisibility(R.id.island_more, View.GONE)
            }
        }

        // Direct 1-tap outbound barcode buttons right inside the expanded Island!
        rv.setOnClickPendingIntent(
            R.id.island_btn_cainiao,
            quickOutboundIntent(ctx, "cainiao", baseReq + 1),
        )
        rv.setOnClickPendingIntent(
            R.id.island_btn_pdd,
            quickOutboundIntent(ctx, "pdd", baseReq + 2),
        )
        rv.setOnClickPendingIntent(R.id.island_btn_all, openAll)
        return rv
    }

    /**
     * Builds up to 3 notification action buttons shared by Android 16 Live Updates,
     * HyperOS Super Island fallback, and Standard notifications:
     *  1-2. Direct 菜鸟出库码 & 拼多多出库码 quick overlay launchers (primary channel first).
     *  3.   1-tap 复制取件码 (when 1 code is waiting) or 全部取件 (when multiple are waiting).
     */
    fun buildNotificationActions(
        ctx: Context,
        payload: LiveActivityPayload,
    ): List<Notification.Action> {
        val baseReq = notificationIdFor(payload.id) * 16
        val icon = Icon.createWithResource(ctx, payload.iconRes)
        val cainiao = Notification.Action.Builder(
            icon,
            "菜鸟出库码",
            quickOutboundIntent(ctx, "cainiao", baseReq + 1),
        ).build()
        val pdd = Notification.Action.Builder(
            icon,
            "拼多多出库码",
            quickOutboundIntent(ctx, "pdd", baseReq + 2),
        ).build()
        val firstCode = payload.items.firstOrNull { it.pickupCode.isNotEmpty() }?.pickupCode.orEmpty()
        val third = if (payload.items.size == 1 && firstCode.isNotEmpty()) {
            Notification.Action.Builder(
                icon,
                "复制码",
                copyCodeIntent(ctx, firstCode, baseReq + 3),
            ).build()
        } else {
            Notification.Action.Builder(
                icon,
                "全部",
                contentIntent(ctx, payload),
            ).build()
        }
        return if (payload.defaultOutboundChannel == "pdd") {
            listOf(pdd, cainiao, third)
        } else {
            listOf(cainiao, pdd, third)
        }
    }

    fun cancelNotification(ctx: Context, id: String): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        nm.cancel(notificationIdFor(id))
        return true
    }

    fun compactChip(text: String, maxChars: Int = 10): String {
        val clean = text.trim()
        return if (clean.length <= maxChars) clean else clean.take(maxChars)
    }

    fun colorHex(colorInt: Int): String = String.format("#%06X", colorInt and 0xFFFFFF)

    private const val MAX_BIG_TEXT_ROWS = 8
}
