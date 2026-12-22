package com.crola.pickup.live

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import androidx.annotation.RequiresApi

/**
 * Android 16 (API 36+) native Live Updates adapter using [Notification.ProgressStyle],
 * `setShortCriticalText`, and `setRequestPromotedOngoing(true)`.
 *
 * Also serves as the base for [ColorOsFluidCloudAdapter], which maps Android 16 promoted
 * progress-centric notifications into ColorOS Fluid Cloud capsules (verified per Android 16
 * Live Updates spec and FluidCapsule MIT reference).
 */
open class Android16LiveUpdateAdapter(
    override val type: LiveActivityAdapterType = LiveActivityAdapterType.ANDROID16_NATIVE,
    private val forceProgressStyleWhenEmpty: Boolean = false,
) : LiveActivityAdapter {

    override fun isAvailable(ctx: Context, caps: LiveActivityCapabilities): Boolean {
        if (!caps.supportsAndroid16Api) return false
        return caps.hasPostNotificationsPermission
    }

    override fun startOrUpdate(ctx: Context, payload: LiveActivityPayload): LiveActivityResult {
        val notifId = LiveNotificationSupport.notificationIdFor(payload.id)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return LiveActivityResult(
                ok = false,
                adapter = type,
                notificationId = notifId,
                detail = "需要 Android 16 (API 36+)，当前 API ${Build.VERSION.SDK_INT}",
            )
        }
        if (!LiveNotificationSupport.hasPostPermission(ctx)) {
            return LiveActivityResult(
                ok = false,
                adapter = type,
                notificationId = notifId,
                detail = "缺少通知权限（POST_NOTIFICATIONS）",
            )
        }
        return postApi36(ctx, payload, notifId)
    }

    override fun end(ctx: Context, id: String): Boolean =
        LiveNotificationSupport.cancelNotification(ctx, id)

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun postApi36(
        ctx: Context,
        payload: LiveActivityPayload,
        notifId: Int,
    ): LiveActivityResult {
        LiveNotificationSupport.ensureChannels(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java)
            ?: return LiveActivityResult(false, type, notifId, detail = "无法获取 NotificationManager")

        val channelId = if (payload.silentUpdate) {
            LiveNotificationSupport.CHANNEL_LIVE_QUIET
        } else {
            LiveNotificationSupport.CHANNEL_LIVE_ALERT
        }

        val builder = Notification.Builder(ctx, channelId)
            .setSmallIcon(payload.iconRes)
            .setContentTitle(payload.title)
            .setContentText(payload.subtitle)
            .setContentIntent(LiveNotificationSupport.contentIntent(ctx, payload))
            .setOngoing(payload.ongoing)
            .setOnlyAlertOnce(payload.silentUpdate)
            .setColor(payload.accentColor)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setCategory(
                if (payload.progress != null) Notification.CATEGORY_PROGRESS else Notification.CATEGORY_STATUS,
            )
            .setShortCriticalText(LiveNotificationSupport.compactChip(payload.shortChipText))

        if (payload.ongoing) {
            // Standard API 36.0 extra + API 36.1+ Builder.setRequestPromotedOngoing(boolean) when present.
            builder.addExtras(
                Bundle().apply {
                    putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                },
            )
            runCatching {
                Notification.Builder::class.java
                    .getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
                    .invoke(builder, true)
            }
        }

        if (payload.subText.isNotEmpty()) {
            builder.setSubText(payload.subText)
        }

        // Chronometer / countdown timer support.
        val timer = payload.timer
        if (timer != null) {
            builder.setShowWhen(true)
            builder.setWhen(timer.targetTimeMillis)
            builder.setUsesChronometer(true)
            builder.setChronometerCountDown(timer.mode == LiveTimerMode.COUNT_DOWN)
        } else {
            builder.setShowWhen(true)
            builder.setWhen(System.currentTimeMillis())
        }

        // Android 16 official promotable styles include BOTH BigTextStyle and ProgressStyle.
        // When waiting pickup codes are present, BigTextStyle displays ALL pickup codes clearly
        // inside the expanded Super Island / Live Update card while preserving promotable=true!
        val progress = payload.progress
        val hasItems = payload.items.isNotEmpty()
        when {
            hasItems && !forceProgressStyleWhenEmpty -> {
                builder.setStyle(
                    Notification.BigTextStyle()
                        .setBigContentTitle(payload.title)
                        .bigText(LiveNotificationSupport.formatAllCodesBigText(payload)),
                )
            }

            hasItems && forceProgressStyleWhenEmpty && progress == null -> {
                builder.setStyle(
                    Notification.BigTextStyle()
                        .setBigContentTitle(payload.title)
                        .bigText(LiveNotificationSupport.formatAllCodesBigText(payload)),
                )
            }

            progress != null -> {
                val style = Notification.ProgressStyle()
                    .setStyledByProgress(true)
                if (progress.indeterminate) {
                    style.setProgressIndeterminate(true)
                } else {
                    val max = progress.max.coerceAtLeast(1)
                    val cur = progress.current.coerceIn(0, max)
                    style.setProgress(cur)
                    if (progress.segments.isNotEmpty()) {
                        style.setProgressSegments(
                            progress.segments.map { seg ->
                                Notification.ProgressStyle.Segment(seg.length.coerceAtLeast(1))
                                    .setColor(seg.color)
                            },
                        )
                    } else {
                        style.addProgressSegment(
                            Notification.ProgressStyle.Segment(max).setColor(payload.accentColor),
                        )
                    }
                    runCatching {
                        style.setProgressTrackerIcon(Icon.createWithResource(ctx, payload.iconRes))
                    }
                }
                builder.setStyle(style)
            }

            forceProgressStyleWhenEmpty -> {
                // ColorOS 16 Fluid Cloud requires ProgressStyle to elevate non-progress alerts into a capsule.
                builder.setProgress(100, 100, false)
                builder.setStyle(
                    Notification.ProgressStyle()
                        .addProgressSegment(
                            Notification.ProgressStyle.Segment(100).setColor(payload.accentColor),
                        )
                        .setStyledByProgress(false)
                        .setProgress(100),
                )
            }

            else -> {
                val style = Notification.ProgressStyle()
                    .addProgressSegment(
                        Notification.ProgressStyle.Segment(100).setColor(payload.accentColor),
                    )
                    .setStyledByProgress(false)
                    .setProgress(100)
                runCatching {
                    style.setProgressTrackerIcon(Icon.createWithResource(ctx, payload.iconRes))
                }
                builder.setStyle(style)
            }
        }

        // Direct in-island actions: 菜鸟出库码 + 拼多多出库码 + 复制码/全部.
        LiveNotificationSupport.buildNotificationActions(ctx, payload).forEach { action ->
            builder.addAction(action)
        }

        val notification = builder.build()
        val promotable = runCatching { notification.hasPromotableCharacteristics() }.getOrNull()
        val canPromote = runCatching { nm.canPostPromotedNotifications() }.getOrDefault(false)

        return try {
            nm.notify(notifId, notification)
            LiveActivityResult(
                ok = true,
                adapter = type,
                notificationId = notifId,
                promotable = promotable,
                detail = "已发送（promotable=$promotable, systemAllowed=$canPromote）",
            )
        } catch (t: Throwable) {
            LiveActivityResult(
                ok = false,
                adapter = type,
                notificationId = notifId,
                promotable = promotable,
                detail = "发送失败：${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }

    companion object {
        private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    }
}

/**
 * OPPO / OnePlus / realme ColorOS Fluid Cloud adapter.
 *
 * Uses official Android 16 Live Updates ([Notification.ProgressStyle] + `POST_PROMOTED_NOTIFICATIONS`)
 * with ColorOS-verified capsule elevation hints (non-empty ProgressStyle on alerts).
 */
class ColorOsFluidCloudAdapter : Android16LiveUpdateAdapter(
    type = LiveActivityAdapterType.COLOROS_FLUID_CLOUD,
    forceProgressStyleWhenEmpty = true,
) {
    override fun isAvailable(ctx: Context, caps: LiveActivityCapabilities): Boolean =
        caps.isColorOsDevice && caps.supportsAndroid16Api && caps.hasPostNotificationsPermission
}
