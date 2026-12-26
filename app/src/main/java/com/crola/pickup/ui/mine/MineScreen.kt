package com.crola.pickup.ui.mine

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import com.crola.pickup.service.ParcelImport
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.crola.pickup.BuildConfig
import com.crola.pickup.R
import com.crola.pickup.capture.FloatingCaptureController
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.model.Apps
import com.crola.pickup.store.AccountRow
import com.crola.pickup.store.CredentialRow
import com.crola.pickup.ui.PickupController
import com.crola.pickup.ui.accountTitle
import com.crola.pickup.ui.appColor
import com.crola.pickup.ui.appLabel
import com.crola.pickup.ui.components.ConfirmDialog
import com.crola.pickup.ui.components.TinyTag
import com.crola.pickup.ui.components.deferredScale
import com.crola.pickup.ui.components.rememberPressScaleState
import com.crola.pickup.ui.groupDigits
import com.crola.pickup.ui.maskPhone
import com.crola.pickup.ui.theme.Motion
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.launch

private val CardShape = RoundedCornerShape(Radius.card)
private val LoginChipShape = RoundedCornerShape(12.dp)

/**
 * Minimalist 「我的」 — 3 crisp cards: 工具与提醒 (悬浮识码 + 灵动岛), 账号管理, 设置.
 */
@Composable
fun MineScreen(
    controller: PickupController,
    onSwitchToPickup: (String?) -> Unit,
    onOpenSettings: () -> Unit,
    bottomReserve: Dp,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val appCtx = context.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current

    val accounts = controller.accounts
    val counts = controller.counts
    val config = controller.config
    val credentials = controller.credentials
    val selectedUid = controller.selectedUid

    val floatingRunning by FloatingCaptureController.running.collectAsState()
    val floatingSummary by FloatingCaptureController.lastSummary.collectAsState()
    var hasOverlayPerm by remember { mutableStateOf(FloatingCaptureController.hasOverlayPermission(appCtx)) }

    val hasCainiao = remember(context) { context.packageManager.getLaunchIntentForPackage(Apps.PKG_CAINIAO) != null }
    val hasTaobao = remember(context) { context.packageManager.getLaunchIntentForPackage(Apps.PKG_TAOBAO) != null }
    var importEnabled by remember { mutableStateOf(ParcelImport.enabled(appCtx)) }
    var confirmImport by remember { mutableStateOf(false) }
    var testingImport by remember { mutableStateOf(false) }
    var importResult by remember { mutableStateOf("") }

    var pendingDelete by remember { mutableStateOf<AccountRow?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmClearPicked by remember { mutableStateOf(false) }
    var showBoundPhones by remember { mutableStateOf(false) }
    var liveEnabled by remember { mutableStateOf(LiveActivityManager.isEnabled(appCtx)) }
    var liveCaps by remember { mutableStateOf(LiveActivityManager.inspectCapabilities(appCtx)) }
    var livePreferred by remember { mutableStateOf(LiveActivityManager.preferredAdapter(appCtx)) }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPerm = FloatingCaptureController.hasOverlayPermission(appCtx)
                liveEnabled = LiveActivityManager.isEnabled(appCtx)
                liveCaps = LiveActivityManager.inspectCapabilities(appCtx)
                livePreferred = LiveActivityManager.preferredAdapter(appCtx)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val liveAdapterName = (livePreferred ?: liveCaps.autoSelectedAdapter).displayName
    val credentialByUid = remember(credentials) { credentials.associateBy { credentialKey(it) } }

    fun toast(text: String) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    }

    fun openClass(name: String) {
        try {
            context.startActivity(Intent().setClassName(context.packageName, name))
        } catch (_: Throwable) {
            toast("本次构建未包含")
        }
    }

    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(modifier.fillMaxSize().background(c.paper)) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxHeight()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .align(Alignment.TopCenter),
            contentPadding = PaddingValues(top = topInset + 8.dp, bottom = bottomInset + bottomReserve),
        ) {
            item(key = "mine-head", contentType = "head") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.xl)
                        .padding(top = 6.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("我的", style = Type.headline, color = c.ink, modifier = Modifier.weight(1f))
                    TinyTag("${counts.first} 账号 · ${counts.second} 包裹", c.inkSoft, c.surfaceAlt)
                }
            }

            // ── 0. 作者信息与 GitHub 开源仓库入口 ─────────────────────────────────────
            item(key = "author-card", contentType = "author") {
                AuthorProfileCard(
                    onOpenProfile = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        openUrl(context, AUTHOR_GITHUB_PROFILE)
                    },
                    onOpenRepo = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        openUrl(context, PROJECT_GITHUB_REPO)
                    },
                    modifier = Modifier
                        .padding(horizontal = Space.xl)
                        .padding(top = 10.dp),
                )
            }

            // ── 1. 工具与提醒 (悬浮识码 + 灵动岛) ────────────────────────────────────
            item(key = "tools-head", contentType = "section") { SectionHeader("工具与提醒") }
            item(key = "tools-card", contentType = "card") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.xl)
                        .clip(CardShape)
                        .background(c.surface)
                        .border(1.dp, c.hairline, CardShape),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (floatingRunning) c.accent else c.hairline),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("悬浮窗截屏识码", style = Type.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = when {
                                    floatingRunning && floatingSummary.isNotEmpty() -> floatingSummary
                                    floatingRunning -> "悬浮球运行中 · 点击截取屏幕取件码"
                                    !hasOverlayPerm -> "需授权悬浮窗 · 本机离线识别并追踪状态"
                                    else -> "点击悬浮球截取当前屏幕取件码并同步状态"
                                },
                                style = Type.caption,
                                color = c.inkFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        MinimalSwitch(
                            checked = floatingRunning,
                            onCheckedChange = { on ->
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (on) FloatingCaptureController.start(appCtx) else FloatingCaptureController.stop(appCtx)
                            },
                        )
                    }
                    CardDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(if (liveEnabled) c.accent else c.hairline),
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text("待取件上岛提醒", style = Type.bodyStrong, color = c.ink)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                text = liveAdapterName,
                                style = Type.caption,
                                color = c.inkFaint,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        MinimalSwitch(
                            checked = liveEnabled,
                            onCheckedChange = { on ->
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                liveEnabled = on
                                LiveActivityManager.setEnabled(appCtx, on)
                                if (on) {
                                    LiveActivityManager.syncParcels(appCtx, controller.parcelUis, force = true)
                                }
                            },
                        )
                    }
                    CardDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                openClass("com.crola.pickup.ui.live.LiveActivityTestActivity")
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("灵动岛诊断与测试", style = Type.meta.copy(fontWeight = FontWeight.Medium), color = c.inkSoft, modifier = Modifier.weight(1f))
                        Text(
                            text = if (liveCaps.hasPostNotificationsPermission) "已就绪" else "需授权",
                            style = Type.caption,
                            color = if (liveCaps.hasPostNotificationsPermission) c.success else c.warn,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(PickupIcons.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(16.dp))
                    }
                }
            }

            item(key = "cainiao-import", contentType = "card") {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = Space.xl).padding(top = 8.dp)
                        .clip(CardShape).background(c.surface).border(1.dp, c.hairline, CardShape)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                ) {
                    Text("拼多多缺码补查", style = Type.bodyStrong, color = c.ink)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when {
                            !hasCainiao && hasTaobao -> "先用内置账号查码，缺码时可从包裹详情打开淘宝「菜鸟包裹」。"
                            !hasCainiao -> "使用内置菜鸟账号查码。若平台未返回取件码，可在详情粘贴取件通知。"
                            !importEnabled -> "优先用内置账号查询。可允许将待取且缺码的运单加入菜鸟。"
                            !config.autoFetch -> "自动加入已暂停，请先开启自动同步。"
                            else -> "自动加入已开启。在取件首页停留时，仍缺码的待取件会打开菜鸟补查。"
                        },
                        style = Type.caption, color = c.inkSoft,
                    )
                    if (hasCainiao) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = {
                                if (importEnabled) {
                                    ParcelImport.setEnabled(appCtx, false)
                                    importEnabled = false
                                } else confirmImport = true
                            }) { Text(if (importEnabled) "关闭自动加入" else "开启自动加入", color = c.accent) }
                            TextButton(enabled = !testingImport, onClick = {
                                testingImport = true
                                importResult = ""
                                scope.launch {
                                    importResult = if (ParcelImport.probe(appCtx)) "菜鸟模块已连接"
                                        else "请重新打开菜鸟，确认模块已启用后再检测"
                                    testingImport = false
                                }
                            }) { Text(if (testingImport) "检测中…" else "检测连接", color = c.inkSoft) }
                        }
                        if (importResult.isNotEmpty()) Text(importResult, style = Type.caption, color = c.inkSoft)
                    }
                }
            }

            // ── 2. 账号管理 + 登录入口 (合并为一张简约卡片) ───────────────────────────
            item(key = "accounts-head", contentType = "section") {
                SectionHeader("账号") { Text("${accounts.size} 个", style = Type.monoSmall, color = c.inkFaint) }
            }
            item(key = "accounts-card", contentType = "card") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.xl)
                        .clip(CardShape)
                        .background(c.surface)
                        .border(1.dp, c.hairline, CardShape),
                ) {
                    AccountRowItem(
                        dotColor = c.accent,
                        title = "全部账号",
                        subtitle = "${counts.second} 条包裹",
                        selected = selectedUid == null,
                        badge = null,
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSwitchToPickup(null)
                        },
                        trailing = {
                            Icon(PickupIcons.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(16.dp))
                        },
                    )
                    accounts.forEach { account ->
                        CardDivider()
                        val credential = credentialByUid[credentialKey(account.app, account.uid)]
                        val pair = controller.cainiaoViews.firstOrNull { account.app == Apps.CAINIAO && it.web == account.uid }
                        AccountRowItem(
                            dotColor = appColor(account.app, c),
                            title = accountTitle(account),
                            subtitle = buildString {
                                append(appLabel(account.app))
                                if (pair?.joined == true) append(" · 内置登录 + Hook")
                                else if (account.phone.isNotEmpty()) append(" · ").append(maskPhone(account.phone))
                                append(" · ").append(account.parcelCount).append(" 件")
                            },
                            selected = selectedUid == account.selectionKey,
                            badge = credentialBadge(credential),
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSwitchToPickup(account.selectionKey)
                            },
                            trailing = {
                                if (pair != null) {
                                    Text(
                                        if (pair.joined) "分开显示" else "合并显示",
                                        style = Type.caption, color = c.accent,
                                        modifier = Modifier.clip(LoginChipShape).clickable {
                                            scope.launch {
                                                controller.setJoined(pair, !pair.joined)
                                                toast(if (pair.joined) "已分开显示，两路登录均保留" else "已合并显示，两路登录均保留")
                                            }
                                        }.padding(horizontal = 8.dp, vertical = 12.dp),
                                    )
                                }
                                if (pair?.joined != true) DeleteGlyphButton { pendingDelete = account }
                                Icon(PickupIcons.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(16.dp))
                            },
                        )
                    }
                    CardDivider()
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AddAccountButton(
                                dotColor = c.cainiao,
                                label = "菜鸟 / 淘宝登录",
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    openClass("com.crola.pickup.standalone.StandaloneActivity")
                                },
                                modifier = Modifier.weight(1f),
                            )
                            AddAccountButton(
                                dotColor = c.pdd,
                                label = "拼多多 Hook 同步",
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    openClass("com.crola.pickup.standalone.pdd.PddStandaloneActivity")
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            AddAccountButton(
                                dotColor = c.jd,
                                label = "京东快递登录",
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    openClass("com.crola.pickup.standalone.jd.JdStandaloneActivity")
                                },
                                modifier = Modifier.weight(1f),
                            )
                            AddAccountButton(
                                dotColor = c.douyin,
                                label = "抖音商城登录",
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    openClass("com.crola.pickup.standalone.douyin.DouyinStandaloneActivity")
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            // ── 3. 设置 ──────────────────────────────────────────────────────────
            item(key = "prefs-head", contentType = "section") { SectionHeader("设置") }
            item(key = "prefs-card", contentType = "card") {
                val pickedCount = controller.defaultPicked.size
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.xl)
                        .clip(CardShape)
                        .background(c.surface)
                        .border(1.dp, c.hairline, CardShape),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showBoundPhones = true
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("绑定手机号取件", style = Type.bodyStrong, color = c.ink)
                            Text("拼多多 / 菜鸟 · 查取本人与亲友包裹", style = Type.caption, color = c.inkFaint)
                        }
                        Spacer(Modifier.width(6.dp))
                        Icon(PickupIcons.ChevronRight, null, tint = c.inkFaint, modifier = Modifier.size(16.dp))
                    }
                    CardDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (pickedCount > 0) confirmClearPicked = true else toast("暂无已取件记录")
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("清理已取件记录", style = Type.bodyStrong, color = c.ink)
                            Text("保留 3 天自动清理 · 清理后不再自动录入", style = Type.caption, color = c.inkFaint)
                        }
                        TinyTag("$pickedCount 条", c.inkSoft, c.surfaceAlt)
                    }
                    CardDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("自动同步", style = Type.bodyStrong, color = c.ink)
                            Text("自动用内置菜鸟账号补取件码", style = Type.caption, color = c.inkFaint)
                        }
                        Spacer(Modifier.width(10.dp))
                        MinimalSwitch(
                            checked = config.autoFetch,
                            onCheckedChange = { on ->
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                scope.launch {
                                    controller.setAutoFetch(on)
                                    if (on) com.crola.pickup.service.AutoFetch.requestStationSync(appCtx)
                                }
                            },
                        )
                    }
                    CardDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("重新读取数据库", style = Type.bodyStrong, color = c.ink)
                            Text("LSPosed API 102 · 仅存本机", style = Type.caption, color = c.inkFaint)
                        }
                        RefreshButton(refreshing = controller.refreshing) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            scope.launch { controller.refresh() }
                        }
                    }
                    CardDivider()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                confirmClear = true
                            }
                            .padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Filled.Delete, null, tint = c.danger, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("清空本地数据", style = Type.bodyStrong, color = c.danger)
                    }
                }
            }

            item(key = "mine-foot", contentType = "foot") {
                Spacer(Modifier.height(18.dp))
                Text(
                    text = "ParcelDock · 取件码助手 v${BuildConfig.VERSION_NAME}",
                    style = Type.caption,
                    color = c.inkFaint,
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                )
            }
        }
    }

    if (confirmImport) {
        ConfirmDialog(
            title = "开启自动加入菜鸟",
            message = "开启自动同步后，在取件首页停留时，助手可能打开菜鸟，搜索并将本机拼多多明确待取、仍缺码的运单保存到菜鸟当前登录账号。每个运单每天最多自动尝试一次。可随时关闭，无需无障碍权限。",
            confirmLabel = "允许加入",
            onDismiss = { confirmImport = false },
            onConfirm = {
                ParcelImport.setEnabled(appCtx, true)
                importEnabled = true
                confirmImport = false
            },
        )
    }

    pendingDelete?.let { account ->
        ConfirmDialog(
            title = "删除账号",
            message = "将移除「${accountTitle(account)}」及其 ${account.parcelCount} 条包裹和已保存的登录凭证，无法恢复。",
            confirmLabel = "删除",
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                scope.launch {
                    controller.deleteAccount(account.app, account.uid)
                    toast("已删除账号")
                }
            },
        )
    }

    if (confirmClearPicked) {
        ConfirmDialog(
            title = "清理已取件记录",
            message = "将清理全部 ${controller.defaultPicked.size} 条已取件/已签收记录。清理后不会再自动录入这些已签收包裹，未取件/运输中包裹不受影响。",
            confirmLabel = "清理",
            onDismiss = { confirmClearPicked = false },
            onConfirm = {
                confirmClearPicked = false
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                scope.launch {
                    val n = controller.clearPickedParcels()
                    toast(if (n > 0) "已清理 $n 条已取件记录" else "暂无可清理的已取件记录")
                }
            },
        )
    }

    if (showBoundPhones) {
        BoundPhonesSheet(
            onDismiss = { showBoundPhones = false },
            onSynced = { scope.launch { controller.refresh(initial = false, silent = true) } },
        )
    }

    if (confirmClear) {
        ConfirmDialog(
            title = "清空本地数据",
            message = "将删除已采集的账号、取件码与登录凭证，不影响手机上的各快递 / 电商 App，也无法恢复。",
            confirmLabel = "清空",
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                scope.launch {
                    controller.clearData()
                    toast("已清空本地数据")
                }
            },
        )
    }
}

private const val AUTHOR_GITHUB_PROFILE = "https://github.com/ldxm666"
private const val PROJECT_GITHUB_REPO = "https://github.com/ldxm666/ParcelDock"

private fun openUrl(ctx: android.content.Context, url: String) {
    runCatching {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure {
        Toast.makeText(ctx, "无法打开链接", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun AuthorProfileCard(
    onOpenProfile: () -> Unit,
    onOpenRepo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.985f)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .deferredScale(scale)
            .clip(CardShape)
            .background(c.surface)
            .border(1.dp, c.hairline, CardShape)
            .clickable(interactionSource = interaction, indication = null, onClick = onOpenProfile)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(
            painter = painterResource(R.drawable.ic_author_avatar),
            contentDescription = "作者 GitHub 头像",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(46.dp)
                .clip(CircleShape)
                .border(1.dp, c.hairline, CircleShape),
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "晓屿.",
                    style = Type.bodyStrong,
                    color = c.ink,
                    maxLines = 1,
                )
                Spacer(Modifier.width(6.dp))
                TinyTag("@ldxm666", c.inkSoft, c.surfaceAlt)
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = "主攻C/C++，LSP模块开发",
                style = Type.caption,
                color = c.inkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "ParcelDock v${BuildConfig.VERSION_NAME} · 开源仓库",
                style = Type.caption.copy(fontWeight = FontWeight.Medium),
                color = c.accent,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(8.dp))
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(Radius.full))
                .background(c.ink)
                .clickable(onClick = onOpenRepo)
                .padding(horizontal = 11.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "GitHub",
                style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
                color = c.paper,
            )
            Spacer(Modifier.width(4.dp))
            Icon(
                imageVector = PickupIcons.OpenExternal,
                contentDescription = "打开 GitHub 仓库",
                tint = c.paper,
                modifier = Modifier.size(12.dp),
            )
        }
    }
}

@Composable
private fun CardDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(1.dp)
            .background(Tokens.colors.hairline),
    )
}

@Composable
private fun MinimalSwitch(checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    val c = Tokens.colors
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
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

@Composable
private fun AddAccountButton(
    dotColor: Color,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.96f)
    Row(
        modifier = modifier
            .deferredScale(scale)
            .clip(LoginChipShape)
            .background(c.surfaceAlt.copy(alpha = 0.65f))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = Type.caption.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = c.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun credentialKey(app: String, uid: String): String = app + "|" + uid
private fun credentialKey(row: CredentialRow): String = credentialKey(row.app, row.uid)

private fun credentialBadge(row: CredentialRow?): String? = when {
    row == null -> null
    row.token.isNotEmpty() || row.kind.isNotEmpty() -> "已登录"
    else -> null
}

@Composable
private fun SectionHeader(title: String, trailing: @Composable (() -> Unit)? = null) {
    val c = Tokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.xl)
            .padding(top = 16.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = Type.eyebrow, color = c.inkFaint, modifier = Modifier.weight(1f))
        trailing?.invoke()
    }
}

@Composable
private fun AccountRowItem(
    dotColor: Color,
    title: String,
    subtitle: String,
    selected: Boolean,
    badge: String?,
    onClick: () -> Unit,
    trailing: @Composable () -> Unit,
) {
    val c = Tokens.colors
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.985f)
    val bgState = animateColorAsState(
        targetValue = if (selected) c.accentSoft.copy(alpha = 0.55f) else Color.Transparent,
        animationSpec = tween(Motion.quick),
        label = "accountRowBg",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .deferredScale(scale)
            .drawBehind {
                val col = bgState.value
                if (col.alpha > 0f) drawRect(col)
            }
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.5.dp).clip(CircleShape).background(dotColor))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = title,
                    style = Type.bodyStrong,
                    color = c.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (badge != null) {
                    Spacer(Modifier.width(6.dp))
                    TinyTag(badge, c.inkSoft, c.surfaceAlt)
                }
            }
            Spacer(Modifier.height(1.dp))
            Text(
                text = subtitle,
                style = Type.caption,
                color = c.inkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(6.dp))
        trailing()
    }
}

@Composable
private fun DeleteGlyphButton(onClick: () -> Unit) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.86f)
    Box(
        modifier = Modifier
            .size(30.dp)
            .deferredScale(scale)
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = null) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Filled.Delete, contentDescription = "删除账号", tint = c.inkFaint, modifier = Modifier.size(15.dp))
    }
}

@Composable
private fun RefreshButton(refreshing: Boolean, onClick: () -> Unit) {
    val c = Tokens.colors
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(c.surface)
            .border(1.dp, c.hairline, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (refreshing) {
            SpinningRefreshGlyph(tint = c.accent)
        } else {
            Icon(
                imageVector = Icons.Filled.Refresh,
                contentDescription = "重新读取",
                tint = c.ink,
                modifier = Modifier.size(17.dp),
            )
        }
    }
}

@Composable
private fun SpinningRefreshGlyph(tint: Color) {
    val transition = rememberInfiniteTransition(label = "mineRefreshSpin")
    val spin by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "mineSpin",
    )
    Icon(
        imageVector = Icons.Filled.Refresh,
        contentDescription = "重新读取",
        tint = tint,
        modifier = Modifier.size(17.dp).graphicsLayer { rotationZ = spin },
    )
}

