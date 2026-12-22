package com.crola.pickup.ui.live

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.crola.pickup.live.LiveActivityAdapterType
import com.crola.pickup.live.LiveActivityCapabilities
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.live.LiveActivityPayload
import com.crola.pickup.live.LiveActivityProgress
import com.crola.pickup.live.LiveActivityResult
import com.crola.pickup.live.LiveActivityTimer
import com.crola.pickup.live.LiveNotificationSupport
import com.crola.pickup.live.LivePickupItem
import com.crola.pickup.live.LiveProgressSegment
import com.crola.pickup.live.LiveTimerMode
import com.crola.pickup.model.Apps
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.Hairline
import com.crola.pickup.ui.standalone.MetaChip
import com.crola.pickup.ui.standalone.Notice
import com.crola.pickup.ui.standalone.RowAction
import com.crola.pickup.ui.standalone.SectionLabel
import com.crola.pickup.ui.standalone.StandaloneCard
import com.crola.pickup.ui.standalone.StandalonePage
import com.crola.pickup.ui.standalone.Tone
import com.crola.pickup.ui.theme.PickupTheme
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type

/**
 * Compatibility diagnostic & interactive test page for system-level Live Activities
 * (Android 16 Live Updates / Xiaomi HyperOS Super Island / ColorOS Fluid Cloud / Standard fallback).
 */
class LiveActivityTestActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PickupTheme {
                LiveActivityTestScreen(onBack = { finish() })
            }
        }
    }
}

private val PillShape = RoundedCornerShape(Radius.full)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LiveActivityTestScreen(onBack: () -> Unit) {
    val c = Tokens.colors
    val context = LocalContext.current
    val app = context.applicationContext
    val haptics = LocalHapticFeedback.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var caps by remember { mutableStateOf(LiveActivityManager.inspectCapabilities(app)) }
    var enabled by remember { mutableStateOf(LiveActivityManager.isEnabled(app)) }
    var preferred by remember { mutableStateOf(LiveActivityManager.preferredAdapter(app)) }
    var testStep by remember { mutableIntStateOf(0) }
    var lastResult by remember { mutableStateOf<LiveActivityResult?>(null) }
    var lastActionNote by remember { mutableStateOf("") }

    fun refreshCaps() {
        caps = LiveActivityManager.inspectCapabilities(app)
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshCaps()
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refreshCaps()
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val activeAdapter = preferred ?: caps.autoSelectedAdapter

    StandalonePage(
        title = "灵动岛 / 实时活动",
        subtitle = activeAdapter.displayName,
        onBack = onBack,
        trailing = {
            RowAction(label = "刷新检测", color = c.accent, onClick = { refreshCaps() })
        },
    ) {
        // ── Master switch ────────────────────────────────────────────────────────
        item(key = "switch", contentType = "card") {
            StandaloneCard(modifier = Modifier.padding(top = 4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("待取件实时活动", style = Type.bodyStrong, color = c.ink)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "有待取件快递时在灵动岛/通知栏实时展示待取数量，取完自动关闭。",
                            style = Type.caption,
                            color = c.inkFaint,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = enabled,
                        onCheckedChange = { on ->
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            enabled = on
                            LiveActivityManager.setEnabled(app, on)
                        },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = c.paper,
                            checkedTrackColor = c.ink,
                            checkedBorderColor = Color.Transparent,
                            uncheckedThumbColor = c.inkFaint,
                            uncheckedTrackColor = c.surfaceAlt,
                            uncheckedBorderColor = c.hairline,
                        ),
                    )
                }
            }
        }

        // ── Permissions & system settings ────────────────────────────────────────
        item(key = "perm-head", contentType = "section") { SectionLabel("权限与系统设置") }
        item(key = "perm-card", contentType = "card") {
            StandaloneCard {
                Notice(
                    text = caps.selectionReason,
                    tone = when {
                        !caps.hasPostNotificationsPermission -> Tone.DANGER
                        caps.autoSelectedAdapter == LiveActivityAdapterType.STANDARD_NOTIFICATION -> Tone.NEUTRAL
                        else -> Tone.SUCCESS
                    },
                )
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ActionButton(
                        label = if (caps.hasPostNotificationsPermission) "通知权限已开" else "授予通知权限",
                        onClick = {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                openNotificationSettings(context)
                            }
                        },
                        primary = !caps.hasPostNotificationsPermission,
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        label = if (caps.supportsAndroid16Api) "实时更新设置" else "系统通知设置",
                        onClick = { openPromotedOrAppSettings(context) },
                        primary = false,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }

        // ── Device capability diagnostics ────────────────────────────────────────
        item(key = "diag-head", contentType = "section") { SectionLabel("设备兼容性诊断") }
        item(key = "diag-card", contentType = "card") {
            StandaloneCard {
                DiagRow("设备型号", "${caps.manufacturer} ${caps.model}（${caps.brand}）")
                Hairline(Modifier.padding(vertical = 8.dp))
                DiagRow("系统版本", "Android ${caps.androidRelease}（API ${caps.sdkInt}）")
                if (caps.hyperOsVersion.isNotEmpty()) {
                    Hairline(Modifier.padding(vertical = 8.dp))
                    DiagRow("HyperOS 版本", caps.hyperOsVersion)
                }
                if (caps.colorOsVersion.isNotEmpty()) {
                    Hairline(Modifier.padding(vertical = 8.dp))
                    DiagRow("ColorOS 版本", caps.colorOsVersion)
                }
                Hairline(Modifier.padding(vertical = 8.dp))
                DiagBoolRow("通知总权限（POST_NOTIFICATIONS）", caps.hasPostNotificationsPermission)
                Hairline(Modifier.padding(vertical = 8.dp))
                DiagBoolRow("Android 16 ProgressStyle API", caps.supportsAndroid16Api)
                Hairline(Modifier.padding(vertical = 8.dp))
                DiagBoolRow("系统已授权实时更新提升", caps.canPostPromotedNotifications)
                if (caps.isXiaomiDevice) {
                    Hairline(Modifier.padding(vertical = 8.dp))
                    DiagBoolRow("小米超级岛特性（persist.sys.feature.island）", caps.hasHyperIslandFeature)
                    Hairline(Modifier.padding(vertical = 8.dp))
                    DiagBoolRow("小米焦点通知权限（canShowFocus）", caps.hasHyperFocusPermission)
                    Hairline(Modifier.padding(vertical = 8.dp))
                    DiagBoolRow("小米超级岛协议就绪", caps.isHyperIslandSupported)
                }
                Hairline(Modifier.padding(vertical = 8.dp))
                DiagRow("自动推荐通道", caps.autoSelectedAdapter.displayName)
            }
        }

        // ── Adapter routing override (for compatibility testing) ─────────────────
        item(key = "adapter-head", contentType = "section") {
            SectionLabel("通道策略", trailing = if (preferred == null) "自动" else "手动指定")
        }
        item(key = "adapter-card", contentType = "card") {
            StandaloneCard {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AdapterChip(
                        label = "自动选择",
                        selected = preferred == null,
                        onClick = {
                            preferred = null
                            LiveActivityManager.setPreferredAdapter(app, null)
                        },
                    )
                    LiveActivityAdapterType.entries.forEach { t ->
                        AdapterChip(
                            label = t.shortLabel,
                            selected = preferred == t,
                            onClick = {
                                preferred = t
                                LiveActivityManager.setPreferredAdapter(app, t)
                            },
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Android 16 设备（含 HyperOS 3.0）优先使用原生实时更新 API 自动上超级岛，无需小米焦点白名单；展开可陈列全部取件码，并直接点开菜鸟/拼多多出库码弹窗（自动提亮 100%）。",
                    style = Type.caption,
                    color = c.inkFaint,
                )
            }
        }

        // ── Interactive lifecycle tests ──────────────────────────────────────────
        item(key = "test-head", contentType = "section") { SectionLabel("真机生命周期测试") }
        item(key = "test-card", contentType = "card") {
            StandaloneCard {
                Text(
                    text = "测试不会修改你的任何真实包裹数据；可依次验证创建、进度更新、倒计时、点击跳转与结束清除。",
                    style = Type.meta,
                    color = c.inkSoft,
                )
                Spacer(Modifier.height(12.dp))
                ActionButton(
                    label = "创建多码待取活动（3 件示例）",
                    onClick = {
                        testStep = 1
                        val sampleItems = listOf(
                            LivePickupItem(
                                key = "demo_1",
                                app = Apps.CAINIAO,
                                pickupCode = "12-3-4567",
                                station = "菜鸟驿站（南门）",
                                carrier = "韵达快递",
                            ),
                            LivePickupItem(
                                key = "demo_2",
                                app = Apps.PDD,
                                pickupCode = "206-3-7009",
                                station = "阳光花园多多驿站",
                                carrier = "圆通速递",
                            ),
                            LivePickupItem(
                                key = "demo_3",
                                app = Apps.CAINIAO,
                                pickupCode = "8-4-1092",
                                station = "丰巢快递柜",
                                carrier = "顺丰速运",
                            ),
                        )
                        val res = LiveActivityManager.startOrUpdate(
                            ctx = app,
                            payload = LiveActivityPayload(
                                id = LiveActivityPayload.ID_DIAGNOSTIC_TEST,
                                title = "待取件快递 3 件",
                                subtitle = "12-3-4567 · 菜鸟驿站（南门） 等 3 件",
                                shortChipText = "3件待取",
                                subText = "快捷出库",
                                badgeCount = 3,
                                accentColor = LiveActivityPayload.READY_ALERT_COLOR,
                                ongoing = true,
                                silentUpdate = false,
                                items = sampleItems,
                                defaultOutboundChannel = "cainiao",
                            ),
                            overrideAdapter = preferred,
                        )
                        lastResult = res
                        lastActionNote = "创建多码实时活动"
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                ActionButton(
                    label = "预览岛内快捷出库码弹窗",
                    onClick = {
                        context.startActivity(
                            Intent(context, QuickOutboundActivity::class.java).apply {
                                putExtra(LiveNotificationSupport.EXTRA_OUTBOUND_CHANNEL, "cainiao")
                            },
                        )
                    },
                    primary = false,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    ActionButton(
                        label = "更新进度",
                        onClick = {
                            testStep = (testStep % 3) + 1
                            val pct = when (testStep) {
                                1 -> 35
                                2 -> 70
                                else -> 100
                            }
                            val remaining = (3 - testStep).coerceAtLeast(0)
                            val title = if (remaining > 0) "今日有待取件快递 $remaining 件" else "今日快递已全部取完"
                            val chip = if (remaining > 0) "${remaining}件待取" else "已取完"
                            val res = LiveActivityManager.startOrUpdate(
                                ctx = app,
                                payload = LiveActivityPayload(
                                    id = LiveActivityPayload.ID_DIAGNOSTIC_TEST,
                                    title = title,
                                    subtitle = "取件进度 $pct% · 点击查看详情",
                                    shortChipText = chip,
                                    subText = "静默更新测试",
                                    badgeCount = remaining,
                                    accentColor = if (remaining > 0) LiveActivityPayload.READY_ALERT_COLOR else 0xFF1F6B45.toInt(),
                                    progress = LiveActivityProgress(
                                        current = pct,
                                        max = 100,
                                        segments = listOf(
                                            LiveProgressSegment(pct.coerceAtLeast(1), 0xFF1F6B45.toInt()),
                                            LiveProgressSegment((100 - pct).coerceAtLeast(1), 0xFFDDE1D8.toInt()),
                                        ),
                                    ),
                                    ongoing = remaining > 0,
                                    silentUpdate = true,
                                ),
                                overrideAdapter = preferred,
                            )
                            lastResult = res
                            lastActionNote = "静默更新进度 → $pct%"
                        },
                        primary = false,
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        label = "倒计时 15 分",
                        onClick = {
                            val endAt = System.currentTimeMillis() + 15 * 60_000L
                            val res = LiveActivityManager.startOrUpdate(
                                ctx = app,
                                payload = LiveActivityPayload(
                                    id = LiveActivityPayload.ID_DIAGNOSTIC_TEST,
                                    title = "驿站即将闭店 · 2 件待取",
                                    subtitle = "请在 15 分钟内凭取件码取走快递",
                                    shortChipText = "15分闭店",
                                    subText = "倒计时实时活动测试",
                                    badgeCount = 2,
                                    accentColor = LiveActivityPayload.DEFAULT_ACCENT_COLOR,
                                    timer = LiveActivityTimer(LiveTimerMode.COUNT_DOWN, endAt),
                                    ongoing = true,
                                    silentUpdate = false,
                                ),
                                overrideAdapter = preferred,
                            )
                            lastResult = res
                            lastActionNote = "启动 15 分钟倒计时活动"
                        },
                        primary = false,
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(10.dp))
                ActionButton(
                    label = "结束实时活动",
                    onClick = {
                        val ok = LiveActivityManager.end(app, LiveActivityPayload.ID_DIAGNOSTIC_TEST)
                        lastResult = LiveActivityResult(
                            ok = ok,
                            adapter = activeAdapter,
                            notificationId = 2199,
                            detail = if (ok) "已取消并移除测试实时活动" else "取消失败",
                        )
                        lastActionNote = "结束实时活动"
                    },
                    primary = false,
                    danger = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                val res = lastResult
                if (res != null) {
                    Spacer(Modifier.height(12.dp))
                    Notice(
                        text = buildString {
                            append("[$lastActionNote] ")
                            append(if (res.ok) "成功" else "失败")
                            append("\n通道：").append(res.adapter.displayName)
                            append("\n通知 ID：").append(res.notificationId)
                            if (res.promotable != null) {
                                append(" · promotable=").append(res.promotable)
                            }
                            append("\n详情：").append(res.detail)
                        },
                        tone = if (res.ok) Tone.SUCCESS else Tone.DANGER,
                    )
                }
            }
        }
    }
}

@Composable
private fun DiagRow(label: String, value: String) {
    val c = Tokens.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Type.meta, color = c.inkSoft, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Text(value, style = Type.monoSmall.copy(fontWeight = FontWeight.Medium), color = c.ink)
    }
}

@Composable
private fun DiagBoolRow(label: String, ok: Boolean) {
    val c = Tokens.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(if (ok) c.success else c.inkFaint))
        Spacer(Modifier.width(8.dp))
        Text(label, style = Type.meta, color = c.inkSoft, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        MetaChip(
            text = if (ok) "支持 / 已授权" else "未就绪",
            color = if (ok) c.success else c.inkFaint,
            container = if (ok) c.successSoft else c.surfaceAlt,
        )
    }
}

@Composable
private fun AdapterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = Tokens.colors
    Text(
        text = label,
        style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
        color = if (selected) c.paper else c.inkSoft,
        modifier = Modifier
            .clip(PillShape)
            .background(if (selected) c.ink else c.surfaceAlt)
            .border(1.dp, if (selected) Color.Transparent else c.hairline, PillShape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    )
}

private fun openNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    runCatching { context.startActivity(intent) }.onFailure {
        val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(fallback) }
    }
}

private fun openPromotedOrAppSettings(context: Context) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
        val promo = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (runCatching { context.startActivity(promo) }.isSuccess) return
    }
    openNotificationSettings(context)
}
