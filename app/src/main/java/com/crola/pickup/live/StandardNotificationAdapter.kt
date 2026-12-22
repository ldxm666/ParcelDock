package com.crola.pickup.live

import android.app.Notification
import android.app.NotificationManager
import android.content.Context

/**
 * Standard Android notification fallback adapter (API 28+).
 *
 * Used automatically whenever the device does not run Android 16 Live Updates or
 * Xiaomi HyperOS Super Island, or when elevated island permission is unavailable.
 */
class StandardNotificationAdapter : LiveActivityAdapter {

    override val type: LiveActivityAdapterType = LiveActivityAdapterType.STANDARD_NOTIFICATION

    override fun isAvailable(ctx: Context, caps: LiveActivityCapabilities): Boolean =
        caps.hasPostNotificationsPermission

    override fun startOrUpdate(ctx: Context, payload: LiveActivityPayload): LiveActivityResult {
        val notifId = LiveNotificationSupport.notificationIdFor(payload.id)
        if (!LiveNotificationSupport.hasPostPermission(ctx)) {
            return LiveActivityResult(false, type, notifId, detail = "缺少通知权限（POST_NOTIFICATIONS）")
        }
        LiveNotificationSupport.ensureChannels(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java)
            ?: return LiveActivityResult(false, type, notifId, detail = "无法获取 NotificationManager")

        val openIntent = LiveNotificationSupport.contentIntent(ctx, payload)
        val channelId = if (payload.silentUpdate) {
            LiveNotificationSupport.CHANNEL_LIVE_QUIET
        } else {
            LiveNotificationSupport.CHANNEL_LIVE_ALERT
        }

        val builder = Notification.Builder(ctx, channelId)
            .setSmallIcon(payload.iconRes)
            .setContentTitle(payload.title)
            .setContentText(payload.subtitle)
            .setContentIntent(openIntent)
            .setOngoing(payload.ongoing)
            .setOnlyAlertOnce(payload.silentUpdate)
            .setColor(payload.accentColor)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(true)

        if (payload.subText.isNotEmpty()) {
            builder.setSubText(payload.subText)
        }
        val timer = payload.timer
        if (timer != null) {
            builder.setWhen(timer.targetTimeMillis)
            builder.setUsesChronometer(true)
            builder.setChronometerCountDown(timer.mode == LiveTimerMode.COUNT_DOWN)
        } else {
            builder.setWhen(System.currentTimeMillis())
        }
        if (payload.items.isNotEmpty()) {
            builder.setStyle(
                Notification.BigTextStyle()
                    .setBigContentTitle(payload.title)
                    .bigText(LiveNotificationSupport.formatAllCodesBigText(payload)),
            )
        } else {
            val progress = payload.progress
            if (progress != null) {
                val max = progress.max.coerceAtLeast(1)
                builder.setProgress(max, progress.current.coerceIn(0, max), progress.indeterminate)
            } else if (payload.subtitle.length > 28) {
                builder.setStyle(Notification.BigTextStyle().bigText(payload.subtitle))
            }
        }
        LiveNotificationSupport.buildNotificationActions(ctx, payload).forEach { action ->
            builder.addAction(action)
        }

        return try {
            nm.notify(notifId, builder.build())
            LiveActivityResult(
                ok = true,
                adapter = type,
                notificationId = notifId,
                promotable = false,
                detail = "已降级为标准系统通知发送",
            )
        } catch (t: Throwable) {
            LiveActivityResult(
                ok = false,
                adapter = type,
                notificationId = notifId,
                promotable = false,
                detail = "标准通知发送失败：${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }

    override fun end(ctx: Context, id: String): Boolean =
        LiveNotificationSupport.cancelNotification(ctx, id)
}
