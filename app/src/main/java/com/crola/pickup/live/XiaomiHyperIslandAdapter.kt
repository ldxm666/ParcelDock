package com.crola.pickup.live

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

/**
 * Xiaomi HyperOS Super Island (Focus Notification protocol v3) adapter.
 *
 * Payload schema (`param_v2`, `param_island`, `miui.focus.param`, `miui.focus.pics`,
 * `miui.focus.actions`, and `canShowFocus` / `persist.sys.feature.island` probes) is
 * adapted from D4vidDf/HyperIsland-ToolKit (Apache License 2.0) using Android's built-in
 * `org.json.JSONObject` so the module stays free of Kotlin 2.2 / kotlinx-serialization
 * binary dependencies.
 *
 * Strictly uses official system notification extras — zero Root, Xposed, overlays or
 * Accessibility services.
 */
class XiaomiHyperIslandAdapter : LiveActivityAdapter {

    override val type: LiveActivityAdapterType = LiveActivityAdapterType.XIAOMI_HYPER_ISLAND

    override fun isAvailable(ctx: Context, caps: LiveActivityCapabilities): Boolean =
        caps.isXiaomiDevice && caps.isHyperIslandSupported && caps.hasPostNotificationsPermission

    override fun startOrUpdate(ctx: Context, payload: LiveActivityPayload): LiveActivityResult {
        val notifId = LiveNotificationSupport.notificationIdFor(payload.id)
        if (!LiveNotificationSupport.hasPostPermission(ctx)) {
            return LiveActivityResult(false, type, notifId, detail = "缺少通知权限（POST_NOTIFICATIONS）")
        }
        LiveNotificationSupport.ensureChannels(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java)
            ?: return LiveActivityResult(false, type, notifId, detail = "无法获取 NotificationManager")

        val openIntent = LiveNotificationSupport.contentIntent(ctx, payload)
        val baseReq = notifId * 16
        val cainiaoIntent = LiveNotificationSupport.quickOutboundIntent(ctx, "cainiao", baseReq + 1)
        val pddIntent = LiveNotificationSupport.quickOutboundIntent(ctx, "pdd", baseReq + 2)
        val chip = LiveNotificationSupport.compactChip(payload.shortChipText)
        val accentHex = LiveNotificationSupport.colorHex(payload.accentColor)
        val icon = Icon.createWithResource(ctx, payload.iconRes)
        val prefixedPic = PIC_PREFIX + PIC_KEY_MAIN
        val prefixedCainiao = ACTION_PREFIX + ACTION_KEY_CAINIAO
        val prefixedPdd = ACTION_PREFIX + ACTION_KEY_PDD
        val prefixedOpen = ACTION_PREFIX + ACTION_KEY_OPEN

        val resourceBundle = Bundle().apply {
            val actionsBundle = Bundle().apply {
                val transparent = Icon.createWithResource(ctx, android.R.drawable.screen_background_light_transparent)
                putParcelable(
                    prefixedCainiao,
                    Notification.Action.Builder(transparent, "菜鸟出库码", cainiaoIntent).build(),
                )
                putParcelable(
                    prefixedPdd,
                    Notification.Action.Builder(transparent, "拼多多出库码", pddIntent).build(),
                )
                putParcelable(
                    prefixedOpen,
                    Notification.Action.Builder(transparent, "全部", openIntent).build(),
                )
            }
            val picsBundle = Bundle().apply {
                putParcelable(prefixedPic, icon)
            }
            putBundle("miui.focus.actions", actionsBundle)
            putBundle("miui.focus.pics", picsBundle)
            // Custom multi-code Island RemoteViews (light + dark) with per-row Copy + direct Outbound buttons.
            if (payload.items.isNotEmpty()) {
                putParcelable("miui.focus.rv", LiveNotificationSupport.buildIslandRemoteViews(ctx, payload, dark = false))
                putParcelable("miui.focus.rvNight", LiveNotificationSupport.buildIslandRemoteViews(ctx, payload, dark = true))
            }
        }

        val jsonParam = buildFocusJson(
            ctx = ctx,
            payload = payload,
            chip = chip,
            accentHex = accentHex,
            prefixedPic = prefixedPic,
            prefixedCainiao = prefixedCainiao,
            prefixedPdd = prefixedPdd,
            prefixedOpen = prefixedOpen,
        )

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
            .addExtras(resourceBundle)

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
            }
        }
        LiveNotificationSupport.buildNotificationActions(ctx, payload).forEach { action ->
            builder.addAction(action)
        }

        val notification = builder.build()
        notification.extras.putString("miui.focus.param", jsonParam)

        val hyperSupported = isSupported(ctx)
        return try {
            nm.notify(notifId, notification)
            LiveActivityResult(
                ok = true,
                adapter = type,
                notificationId = notifId,
                promotable = hyperSupported,
                detail = "已通过 HyperOS 超级岛协议发送（isSupported=$hyperSupported, json=${jsonParam.length}B）",
            )
        } catch (t: Throwable) {
            LiveActivityResult(
                ok = false,
                adapter = type,
                notificationId = notifId,
                promotable = hyperSupported,
                detail = "HyperOS 超级岛发送失败：${t.javaClass.simpleName}: ${t.message}",
            )
        }
    }

    override fun end(ctx: Context, id: String): Boolean =
        LiveNotificationSupport.cancelNotification(ctx, id)

    private fun buildFocusJson(
        ctx: Context,
        payload: LiveActivityPayload,
        chip: String,
        accentHex: String,
        prefixedPic: String,
        prefixedCainiao: String,
        prefixedPdd: String,
        prefixedOpen: String,
    ): String {
        val picInfoObj = JSONObject()
            .put("type", 1)
            .put("pic", prefixedPic)

        val cainiaoBtn = JSONObject()
            .put("type", 2)
            .put("action", prefixedCainiao)
            .put("actionTitle", "菜鸟出库码")
            .put("actionIntentType", 1)
            .put("actionBgColor", "#E8F1FD")
            .put("actionBgColorDark", "#1B2E47")
            .put("actionTitleColor", "#1966C0")
            .put("actionTitleColorDark", "#7DB4FA")

        val pddBtn = JSONObject()
            .put("type", 2)
            .put("action", prefixedPdd)
            .put("actionTitle", "拼多多出库码")
            .put("actionIntentType", 1)
            .put("actionBgColor", "#FCECE8")
            .put("actionBgColorDark", "#3B221D")
            .put("actionTitleColor", "#C23F28")
            .put("actionTitleColorDark", "#F08B77")

        val openBtn = JSONObject()
            .put("type", 2)
            .put("action", prefixedOpen)
            .put("actionTitle", "全部")
            .put("actionIntentType", 1)
            .put("actionBgColor", accentHex)

        val primaryBtn = if (payload.defaultOutboundChannel == "pdd") pddBtn else cainiaoBtn
        val secondaryBtn = if (payload.defaultOutboundChannel == "pdd") cainiaoBtn else pddBtn

        val multiContent = LiveNotificationSupport.formatAllCodesPlain(payload)
        val baseInfo = JSONObject()
            .put("type", 2)
            .put("title", payload.title)
            .put("subTitle", chip)
            .put("content", multiContent)
            .put("picFunction", prefixedPic)
        if (payload.subText.isNotEmpty()) {
            baseInfo.put("subContent", payload.subText)
        }

        val hintInfo = JSONObject()
            .put("type", 1)
            .put("title", if (payload.items.size > 1) "点右侧按钮直出库码" else "取件码助手")
            .put("actionInfo", primaryBtn)

        val textButtons = JSONArray()
            .put(primaryBtn)
            .put(secondaryBtn)
            .put(openBtn)

        val smallIslandArea = JSONObject()
        val bigIslandArea = JSONObject()

        val timer = payload.timer
        val progress = payload.progress
        var linearProgressInfo: JSONObject? = null

        when {
            timer != null -> {
                val now = System.currentTimeMillis()
                val timerObj = if (timer.mode == LiveTimerMode.COUNT_DOWN) {
                    val endAt = maxOf(timer.targetTimeMillis, now + 1_000L)
                    JSONObject()
                        .put("timerType", -1)
                        .put("timerWhen", endAt)
                        .put("timerTotal", now)
                        .put("timerSystemCurrent", now)
                } else {
                    JSONObject()
                        .put("timerType", 1)
                        .put("timerWhen", timer.targetTimeMillis)
                        .put("timerTotal", timer.targetTimeMillis)
                        .put("timerSystemCurrent", timer.targetTimeMillis)
                }
                smallIslandArea.put("picInfo", picInfoObj)
                bigIslandArea
                    .put(
                        "imageTextInfoLeft",
                        JSONObject().put("type", 1).put("picInfo", picInfoObj),
                    )
                    .put(
                        "sameWidthDigitInfo",
                        JSONObject()
                            .put("timerInfo", timerObj)
                            .put("showHighlightColor", true)
                            .put("turnAnim", false),
                    )
            }

            progress != null -> {
                val max = progress.max.coerceAtLeast(1)
                val pct = ((progress.current.coerceIn(0, max) * 100) / max).coerceIn(0, 100)
                val circular = JSONObject()
                    .put("progress", pct)
                    .put("colorReach", accentHex)
                    .put("isCCW", false)
                smallIslandArea.put(
                    "combinePicInfo",
                    JSONObject()
                        .put("picInfo", picInfoObj)
                        .put("progressInfo", circular),
                )
                bigIslandArea
                    .put(
                        "imageTextInfoLeft",
                        JSONObject()
                            .put("type", 1)
                            .put("picInfo", picInfoObj)
                            .put(
                                "textInfo",
                                JSONObject().put("title", chip).put("showHighlightColor", true),
                            ),
                    )
                    .put(
                        "progressTextInfo",
                        JSONObject().put("progressInfo", circular),
                    )
                linearProgressInfo = JSONObject()
                    .put("progress", pct)
                    .put("colorProgress", accentHex)
            }

            else -> {
                smallIslandArea.put("picInfo", picInfoObj)
                bigIslandArea
                    .put(
                        "imageTextInfoLeft",
                        JSONObject()
                            .put("type", 1)
                            .put("picInfo", picInfoObj)
                            .put(
                                "textInfo",
                                JSONObject().put("title", chip).put("showHighlightColor", true),
                            ),
                    )
                    .put(
                        "imageTextInfoRight",
                        JSONObject()
                            .put("type", 2)
                            .put(
                                "textInfo",
                                JSONObject().put("title", payload.subtitle.take(14)).put("showHighlightColor", false),
                            ),
                    )
            }
        }

        val paramIsland = JSONObject()
            .put("islandProperty", 1)
            .put("islandPriority", 2)
            .put("islandOrder", false)
            .put("dismissIsland", !payload.ongoing)
            .put("maxSize", false)
            .put("needCloseAnimation", true)
            .put("highlightColor", accentHex)
            .put("smallIslandArea", smallIslandArea)
            .put("bigIslandArea", bigIslandArea)

        val paramV2 = JSONObject()
            .put("protocol", 3)
            .put("business", BUSINESS_NAME)
            .put("updatable", true)
            .put("ticker", chip)
            .put("enableFloat", !payload.silentUpdate)
            .put("isShowNotification", true)
            .put("islandFirstFloat", !payload.silentUpdate)
            .put("smallWindowInfo", JSONObject().put("targetPage", "com.crola.pickup.MainActivity"))
            .put("picInfo", JSONObject().put("type", 2).put("pic", prefixedPic))
            .put("baseInfo", baseInfo)
            .put("hintInfo", hintInfo)
            .put("textButton", textButtons)
            .put("param_island", paramIsland)

        if (linearProgressInfo != null) {
            paramV2.put("progressInfo", linearProgressInfo)
        }

        return JSONObject()
            .put("param_v2", paramV2)
            .put("isShowNotification", true)
            .toString()
    }

    companion object {
        private const val BUSINESS_NAME = "pickup_live"
        private const val PIC_PREFIX = "miui.focus.pic_"
        private const val ACTION_PREFIX = "miui.focus.action_"
        private const val PIC_KEY_MAIN = "pickup_icon"
        private const val ACTION_KEY_CAINIAO = "pickup_cainiao"
        private const val ACTION_KEY_PDD = "pickup_pdd"
        private const val ACTION_KEY_OPEN = "pickup_open"

        fun isXiaomiDevice(): Boolean {
            val maker = android.os.Build.MANUFACTURER.orEmpty()
            val brand = android.os.Build.BRAND.orEmpty()
            return maker.equals("Xiaomi", ignoreCase = true) ||
                brand.equals("Xiaomi", ignoreCase = true) ||
                brand.equals("Redmi", ignoreCase = true) ||
                brand.equals("POCO", ignoreCase = true)
        }

        @SuppressLint("PrivateApi")
        fun hasIslandFeature(): Boolean {
            return try {
                val method = Class.forName("android.os.SystemProperties")
                    .getDeclaredMethod("getBoolean", String::class.java, Boolean::class.javaPrimitiveType)
                method.invoke(null, "persist.sys.feature.island", false) as Boolean
            } catch (_: Throwable) {
                false
            }
        }

        fun hasFocusPermission(ctx: Context): Boolean {
            return try {
                val bundle = ctx.contentResolver.call(
                    Uri.parse("content://miui.statusbar.notification.public"),
                    "canShowFocus",
                    null,
                    Bundle().apply { putString("package", ctx.packageName) },
                )
                bundle?.getBoolean("canShowFocus", false) ?: false
            } catch (_: Throwable) {
                false
            }
        }

        fun isSupported(ctx: Context): Boolean =
            isXiaomiDevice() && hasIslandFeature() && hasFocusPermission(ctx)
    }
}
