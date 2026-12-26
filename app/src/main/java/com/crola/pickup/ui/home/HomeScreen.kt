package com.crola.pickup.ui.home

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.crola.pickup.capture.FloatingCaptureController
import com.crola.pickup.model.Apps
import com.crola.pickup.service.AutoFetch
import com.crola.pickup.store.AccountRow
import com.crola.pickup.ui.OutboundChannel
import com.crola.pickup.ui.ParcelState
import com.crola.pickup.ui.ParcelUi
import com.crola.pickup.ui.PickupController
import com.crola.pickup.ui.accountTitle
import com.crola.pickup.ui.appColor
import com.crola.pickup.ui.barcode.EditOutboundCodeDialog
import com.crola.pickup.ui.barcode.FullscreenBarcodeDialog
import com.crola.pickup.ui.barcode.GlobalOutboundCard
import com.crola.pickup.ui.barcode.currentOutboundInfo
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.CircleIconButton
import com.crola.pickup.ui.components.ConfirmDialog
import com.crola.pickup.ui.components.LogoMark
import com.crola.pickup.ui.components.MorphCircleButton
import com.crola.pickup.ui.components.deferredScale
import com.crola.pickup.ui.components.rememberPressScaleState
import com.crola.pickup.ui.components.rememberShimmer
import com.crola.pickup.ui.matchesQuery
import com.crola.pickup.ui.theme.Motion
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val ChipShape = RoundedCornerShape(Radius.chip)
private val PlateShape = RoundedCornerShape(Radius.plate)
private val PillShape = RoundedCornerShape(Radius.full)
private val SmallCornerShape = RoundedCornerShape(6.dp)
private val EmptyBarWidths = floatArrayOf(
    0.018f, 0.012f, 0.032f, 0.012f, 0.02f, 0.012f, 0.034f, 0.012f, 0.018f,
    0.012f, 0.028f, 0.012f, 0.016f, 0.012f, 0.03f, 0.012f, 0.022f,
)

/**
 * Minimalist Home: compact top bar (count + floating capture + search), always-available
 * dual-channel outbound barcode (菜鸟出库 ⇄ 拼多多出库), single-row filters, and the parcel list.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    controller: PickupController,
    active: Boolean,
    onOpenParcel: (ParcelUi) -> Unit,
    onOpenSettings: () -> Unit,
    bottomReserve: Dp,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val listState = rememberLazyListState()
    val pullState = rememberPullToRefreshState()
    val scope = rememberCoroutineScope()

    val accounts = controller.accounts
    val parcelUis = controller.parcelUis
    val counts = controller.counts
    val selectedUid = controller.selectedUid
    val loading = controller.loading
    val error = controller.error
    val floatingRunning by FloatingCaptureController.running.collectAsState()

    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val searchFocus = remember { FocusRequester() }

    var outboundChannel by rememberSaveable { mutableStateOf(OutboundChannel.CAINIAO) }
    var outboundExpanded by rememberSaveable { mutableStateOf(true) }
    var showFullscreenBarcode by remember { mutableStateOf(false) }
    var editingOutbound by remember { mutableStateOf<OutboundChannel?>(null) }
    var confirmClearPicked by remember { mutableStateOf(false) }

    val normalized = query.trim()
    val normalizedLower = remember(normalized) { normalized.lowercase() }

    val buckets = remember(
        parcelUis,
        controller.defaultAllUis,
        controller.defaultReady,
        controller.defaultTransit,
        controller.defaultPicked,
        selectedUid,
        normalizedLower,
    ) {
        if (selectedUid == null && normalizedLower.isEmpty()) {
            Triple(controller.defaultReady, controller.defaultTransit, controller.defaultPicked)
        } else {
            val source = if (selectedUid == null) controller.defaultAllUis else parcelUis
            val ready = ArrayList<ParcelUi>()
            val transit = ArrayList<ParcelUi>()
            val picked = ArrayList<ParcelUi>()
            for (ui in source) {
                if ((selectedUid == null || "${ui.parcel.app}|${ui.accountUid}" == selectedUid) && ui.matchesLowerNeedle(normalizedLower)) {
                    when (ui.state) {
                        ParcelState.READY -> ready.add(ui)
                        ParcelState.TRANSIT -> transit.add(ui)
                        ParcelState.PICKED -> picked.add(ui)
                    }
                }
            }
            Triple(ready, transit, picked)
        }
    }
    val readyParcels = buckets.first
    val transitParcels = buckets.second
    val pickedParcels = buckets.third
    val scopedCount = readyParcels.size + transitParcels.size + pickedParcels.size

    var statusFilter by rememberSaveable { mutableStateOf(STATUS_ALL) }
    val visibleCount = when (statusFilter) {
        STATUS_READY -> readyParcels.size
        STATUS_TRANSIT -> transitParcels.size
        STATUS_PICKED -> pickedParcels.size
        else -> scopedCount
    }
    val visibleAccounts = remember(accounts, normalized) {
        if (normalized.isEmpty()) accounts else accounts.filter { it.matchesQuery(normalized) }
    }
    val viewCodeCount = readyParcels.size
    val selectedAccount = remember(accounts, selectedUid) { accounts.firstOrNull { it.selectionKey == selectedUid } }

    // Keep the outbound barcode channel aligned when the user switches to a Cainiao or PDD account.
    LaunchedEffect(selectedAccount?.app, selectedUid) {
        when (selectedAccount?.app) {
            Apps.CAINIAO -> outboundChannel = OutboundChannel.CAINIAO
            Apps.PDD -> outboundChannel = OutboundChannel.PDD
        }
    }

    LaunchedEffect(searching) {
        if (searching) {
            delay(140)
            runCatching { searchFocus.requestFocus() }
        } else {
            focusManager.clearFocus()
        }
    }

    val currentOutbound = currentOutboundInfo(controller, outboundChannel, active && outboundExpanded)
    LaunchedEffect(currentOutbound.code.isEmpty(), outboundChannel, selectedUid) {
        if (currentOutbound.code.isEmpty()) showFullscreenBarcode = false
    }
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    var pullSyncing by remember { mutableStateOf(false) }

    PullToRefreshBox(
        isRefreshing = controller.refreshing || pullSyncing,
        onRefresh = {
            if (pullSyncing) return@PullToRefreshBox
            scope.launch {
                pullSyncing = true
                try {
                    withContext(Dispatchers.IO) {
                        runCatching { AutoFetch.forceRefreshNow(context.applicationContext) }
                    }
                    controller.ensureOutboundFresh(context, outboundChannel, force = true)
                    controller.refresh(initial = false, silent = false)
                } finally {
                    pullSyncing = false
                }
            }
        },
        state = pullState,
        indicator = {
            if (controller.refreshing || pullSyncing || pullState.distanceFraction > 0.01f) {
                PullToRefreshDefaults.Indicator(
                    state = pullState,
                    isRefreshing = controller.refreshing || pullSyncing,
                    containerColor = c.surface,
                    color = c.accent,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = topInset + 6.dp),
                )
            }
        },
        modifier = modifier.fillMaxSize().background(c.paper),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxHeight()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .widthIn(max = 640.dp)
                .fillMaxWidth(),
            contentPadding = PaddingValues(top = topInset + 8.dp, bottom = bottomInset + bottomReserve),
        ) {
            item(key = "masthead", contentType = "masthead") {
                HomeTopBar(
                    readyCount = viewCodeCount,
                    totalCount = scopedCount,
                    floatingRunning = floatingRunning,
                    searching = searching,
                    onToggleFloating = {
                        FloatingCaptureController.toggle(context.applicationContext)
                    },
                    onToggleSearch = {
                        searching = !searching
                        if (!searching) query = ""
                    },
                )
            }

            item(key = "search", contentType = "search") {
                AnimatedVisibility(
                    visible = searching,
                    enter = expandVertically(tween(Motion.normal, easing = Motion.Emphasized)) + fadeIn(tween(Motion.quick)),
                    exit = shrinkVertically(tween(Motion.quick, easing = Motion.Exit)) + fadeOut(tween(Motion.micro)),
                ) {
                    SearchField(
                        query = query,
                        onQuery = { query = it },
                        focusRequester = searchFocus,
                    )
                }
            }

            // ── Always-available global outbound barcode (菜鸟出库 ⇄ 拼多多出库) ──────────
            item(key = "outbound", contentType = "outbound") {
                GlobalOutboundCard(
                    channel = outboundChannel,
                    info = currentOutbound,
                    expanded = outboundExpanded,
                    refreshing = controller.isRefreshingOutbound(outboundChannel),
                    onSelectChannel = { ch ->
                        outboundChannel = ch
                        if (!outboundExpanded) outboundExpanded = true
                    },
                    onToggleExpanded = { outboundExpanded = !outboundExpanded },
                    onOpenFullscreen = {
                        if (currentOutbound.code.isNotEmpty()) {
                            showFullscreenBarcode = true
                            scope.launch { controller.ensureOutboundFresh(context, outboundChannel) }
                        }
                    },
                    onRefreshCode = {
                        scope.launch {
                            val msg = controller.refreshOutbound(context, outboundChannel)
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                        }
                    },
                    onEditCode = { editingOutbound = outboundChannel },
                    modifier = Modifier
                        .padding(horizontal = Space.xl)
                        .padding(top = 12.dp),
                )
            }

            // Single-row compact account chips (only shown when >1 account exists)
            if (visibleAccounts.size > 1) {
                item(key = "rail", contentType = "rail") {
                    AccountRail(
                        accounts = visibleAccounts,
                        selectedUid = selectedUid,
                        totalParcels = counts.second,
                        onSelect = { controller.select(it) },
                    )
                }
            }

            when {
                error != null && parcelUis.isEmpty() && accounts.isEmpty() -> {
                    item(key = "error", contentType = "state") {
                        ErrorState(
                            message = error,
                            onRetry = { scope.launch { controller.refresh(initial = true) } },
                        )
                    }
                }

                loading -> {
                    item(key = "skeleton", contentType = "skeleton") { SkeletonList() }
                }

                scopedCount == 0 -> {
                    item(key = "empty", contentType = "state") {
                        EmptyState(
                            query = normalized,
                            searching = searching,
                            hasAnyData = parcelUis.isNotEmpty() || accounts.isNotEmpty(),
                            onOpenSettings = onOpenSettings,
                            onClearSearch = { query = "" },
                        )
                    }
                }

                else -> {
                    item(key = "statusfilter", contentType = "statusfilter") {
                        StatusFilterBar(
                            selected = statusFilter,
                            readyCount = readyParcels.size,
                            transitCount = transitParcels.size,
                            pickedCount = pickedParcels.size,
                            onSelect = { statusFilter = it },
                        )
                    }
                    val showGroupHead = statusFilter == STATUS_ALL
                    if (statusFilter == STATUS_ALL || statusFilter == STATUS_READY) {
                        parcelGroup("ready", "未取件", readyParcels, c.danger, showGroupHead, onOpenParcel)
                    }
                    if (statusFilter == STATUS_ALL || statusFilter == STATUS_TRANSIT) {
                        parcelGroup("transit", "运输中", transitParcels, c.info, showGroupHead, onOpenParcel)
                    }
                    if (statusFilter == STATUS_ALL || statusFilter == STATUS_PICKED) {
                        parcelGroup(
                            key = "picked",
                            label = "已取件",
                            parcels = pickedParcels,
                            fg = c.success,
                            showHeader = true,
                            onOpen = onOpenParcel,
                            actionLabel = "清理",
                            onAction = { confirmClearPicked = true },
                        )
                    }
                    if (visibleCount == 0) {
                        item(key = "group-empty", contentType = "group_empty") {
                            Text(
                                text = when (statusFilter) {
                                    STATUS_READY -> "暂无未取件包裹"
                                    STATUS_TRANSIT -> "暂无运输中包裹"
                                    STATUS_PICKED -> "暂无已取件包裹"
                                    else -> "暂无包裹"
                                },
                                style = Type.meta,
                                color = c.inkFaint,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 28.dp),
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                    item(key = "foot", contentType = "foot") {
                        Spacer(Modifier.height(20.dp))
                        Text(
                            text = "下拉刷新 · 已取件保留 3 天自动清理 · 仅存本机",
                            style = Type.caption,
                            color = c.inkFaint,
                            modifier = Modifier.fillMaxWidth(),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }

    if (showFullscreenBarcode && currentOutbound.code.isNotEmpty()) {
        FullscreenBarcodeDialog(
            info = currentOutbound,
            onDismiss = { showFullscreenBarcode = false },
        )
    }

    editingOutbound?.let { ch ->
        val existingCustom = when (ch) {
            OutboundChannel.CAINIAO -> controller.config.cainiaoCustomOutbound
            OutboundChannel.PDD -> controller.config.pddOutboundCode
        }
        EditOutboundCodeDialog(
            channel = ch,
            currentValue = existingCustom,
            onDismiss = { editingOutbound = null },
            onSave = { code ->
                editingOutbound = null
                scope.launch {
                    controller.saveOutboundCode(ch, code)
                    val msg = if (code.isBlank()) "已恢复默认${ch.label}" else "已保存${ch.label}"
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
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
                scope.launch {
                    val n = controller.clearPickedParcels()
                    Toast.makeText(context, if (n > 0) "已清理 $n 条已取件记录" else "暂无可清理的已取件记录", Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

@Composable
private fun HomeTopBar(
    readyCount: Int,
    totalCount: Int,
    floatingRunning: Boolean,
    searching: Boolean,
    onToggleFloating: () -> Unit,
    onToggleSearch: () -> Unit,
) {
    val c = Tokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.xl)
            .padding(top = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LogoMark(Modifier.size(28.dp))
        Spacer(Modifier.width(9.dp))
        Text("取件码", style = Type.headline, color = c.ink)
        Spacer(Modifier.width(9.dp))
        val hasReady = readyCount > 0
        Row(
            modifier = Modifier
                .clip(PillShape)
                .background(if (hasReady) c.dangerSoft else c.surfaceAlt)
                .padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (hasReady) {
                Box(Modifier.size(5.5.dp).clip(CircleShape).background(c.danger))
                Spacer(Modifier.width(5.dp))
            }
            Text(
                text = if (hasReady) "$readyCount 件可取" else "$totalCount 件",
                style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
                color = if (hasReady) c.danger else c.inkSoft,
                maxLines = 1,
            )
        }
        Spacer(Modifier.weight(1f))
        CircleIconButton(
            icon = PickupIcons.Scan,
            contentDescription = if (floatingRunning) "关闭悬浮识码" else "开启悬浮识码",
            active = floatingRunning,
            onClick = onToggleFloating,
            modifier = Modifier.size(38.dp),
        )
        Spacer(Modifier.width(8.dp))
        MorphCircleButton(
            active = searching,
            idleIcon = Icons.Filled.Search,
            activeIcon = Icons.Filled.Close,
            contentDescription = if (searching) "关闭搜索" else "搜索",
            onClick = onToggleSearch,
            modifier = Modifier.size(38.dp),
        )
    }
}

@Composable
private fun AccountRail(
    accounts: List<AccountRow>,
    selectedUid: String?,
    totalParcels: Int,
    onSelect: (String?) -> Unit,
) {
    val c = Tokens.colors
    LazyRow(
        contentPadding = PaddingValues(horizontal = Space.xl),
        horizontalArrangement = Arrangement.spacedBy(7.dp),
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
    ) {
        item(key = "all", contentType = "acct_chip") {
            CompactAccountChip(
                title = "全部",
                count = totalParcels,
                selected = selectedUid == null,
                dot = null,
                onClick = { onSelect(null) },
            )
        }
        items(accounts, key = { it.app + "|" + it.uid }, contentType = { "acct_chip" }) { a ->
            CompactAccountChip(
                title = accountTitle(a),
                count = a.parcelCount,
                selected = selectedUid == a.selectionKey,
                dot = appColor(a.app, c),
                onClick = { onSelect(a.selectionKey) },
            )
        }
    }
}

@Composable
private fun CompactAccountChip(
    title: String,
    count: Int,
    selected: Boolean,
    dot: Color?,
    onClick: () -> Unit,
) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.95f)
    val bg by animateColorAsState(if (selected) c.ink else c.surface, tween(Motion.quick), label = "chipBg")
    val fg by animateColorAsState(if (selected) c.paper else c.ink, tween(Motion.quick), label = "chipFg")
    val sub = if (selected) c.paper.copy(alpha = 0.68f) else c.inkFaint
    val border = if (selected) Color.Transparent else c.hairline
    Row(
        modifier = Modifier
            .widthIn(max = 176.dp)
            .deferredScale(scale)
            .clip(PillShape)
            .background(bg)
            .border(1.dp, border, PillShape)
            .clickable(interactionSource = interaction, indication = null) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 11.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dot != null) {
            Box(Modifier.size(5.5.dp).clip(CircleShape).background(dot))
            Spacer(Modifier.width(5.dp))
        }
        Text(
            text = title,
            style = Type.caption.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = count.toString(),
            style = Type.monoSmall,
            color = sub,
        )
    }
}

@Composable
private fun SearchField(
    query: String,
    onQuery: (String) -> Unit,
    focusRequester: FocusRequester,
) {
    val c = Tokens.colors
    val keyboard = LocalSoftwareKeyboardController.current
    BasicTextField(
        value = query,
        onValueChange = onQuery,
        singleLine = true,
        textStyle = Type.body.copy(color = c.ink),
        cursorBrush = SolidColor(c.accent),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.xl)
            .padding(top = 10.dp)
            .focusRequester(focusRequester),
        decorationBox = { inner ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PlateShape)
                    .background(c.surface)
                    .border(1.dp, c.hairline, PlateShape)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    imageVector = Icons.Filled.Search,
                    contentDescription = null,
                    tint = c.inkFaint,
                    modifier = Modifier.size(17.dp),
                )
                Spacer(Modifier.width(8.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) {
                        Text(
                            text = "搜索取件码 / 驿站 / 运单号",
                            style = Type.meta,
                            color = c.inkFaint,
                            maxLines = 1,
                        )
                    }
                    inner()
                }
                if (query.isNotEmpty()) {
                    val interaction = remember { MutableInteractionSource() }
                    val scale = rememberPressScaleState(interaction, 0.88f)
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .deferredScale(scale)
                            .clip(CircleShape)
                            .background(c.surfaceAlt)
                            .clickable(interactionSource = interaction, indication = null) { onQuery("") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "清空搜索",
                            tint = c.inkSoft,
                            modifier = Modifier.size(12.dp),
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun ErrorState(message: String, onRetry: () -> Unit) {
    val c = Tokens.colors
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.xl).padding(top = 34.dp, bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("读取本地数据失败", style = Type.title, color = c.ink, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            text = message,
            style = Type.meta,
            color = c.inkSoft,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        ActionButton(label = "重试", icon = Icons.Filled.Refresh, onClick = onRetry, primary = false)
    }
}

@Composable
private fun SkeletonList() {
    val brush = rememberShimmer()
    Column(Modifier.padding(top = 16.dp)) {
        repeat(4) { index ->
            SkeletonRow(brush = brush, last = index == 3)
        }
    }
}

@Composable
private fun SkeletonRow(brush: Brush, last: Boolean) {
    val c = Tokens.colors
    Column {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = Space.xl, vertical = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(100.dp, 52.dp).clip(PlateShape).background(brush))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Box(Modifier.fillMaxWidth(0.62f).height(14.dp).clip(SmallCornerShape).background(brush))
                Spacer(Modifier.height(9.dp))
                Box(Modifier.fillMaxWidth(0.84f).height(11.dp).clip(SmallCornerShape).background(brush))
            }
        }
        if (!last) {
            Box(Modifier.fillMaxWidth().padding(horizontal = Space.xl).height(1.dp).background(c.hairline))
        }
    }
}

@Composable
private fun EmptyState(
    query: String,
    searching: Boolean,
    hasAnyData: Boolean,
    onOpenSettings: () -> Unit,
    onClearSearch: () -> Unit,
) {
    val c = Tokens.colors
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.xl).padding(top = 28.dp, bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        when {
            searching && query.isNotEmpty() -> {
                Text(
                    text = "没有匹配「$query」的包裹",
                    style = Type.title,
                    color = c.ink,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "换个取件码、驿站名或手机尾号试试。",
                    style = Type.meta,
                    color = c.inkSoft,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                ActionButton(label = "清除搜索", onClick = onClearSearch, primary = false)
            }

            hasAnyData -> {
                Text("当前筛选下没有包裹", style = Type.title, color = c.ink, textAlign = TextAlign.Center)
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "切换到其他账号，或清除搜索条件后再看。",
                    style = Type.meta,
                    color = c.inkSoft,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                ActionButton(label = "清除搜索", onClick = onClearSearch, primary = false)
            }

            else -> {
                EmptyLabelArt(Modifier.size(132.dp, 80.dp))
                Spacer(Modifier.height(18.dp))
                Text("还没有包裹记录", style = Type.title, color = c.ink)
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "点右上角悬浮识码截取短信/页面取件码，或在 LSPosed 启用拼多多与菜鸟作用域自动采集。",
                    style = Type.meta,
                    color = c.inkSoft,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(18.dp))
                ActionButton(
                    label = "配置常驻手机号",
                    icon = PickupIcons.Tune,
                    onClick = onOpenSettings,
                    primary = false,
                )
            }
        }
    }
}

@Composable
private fun EmptyLabelArt(modifier: Modifier) {
    val c = Tokens.colors
    Canvas(modifier) {
        val stroke = 1.4.dp.toPx()
        drawRoundRect(
            color = c.hairline,
            cornerRadius = CornerRadius(14.dp.toPx(), 14.dp.toPx()),
            style = Stroke(width = stroke),
        )
        val top = size.height * 0.26f
        val barHeight = size.height * 0.3f
        var x = size.width * 0.14f
        for (i in EmptyBarWidths.indices) {
            val ww = size.width * EmptyBarWidths[i]
            drawRect(
                color = c.ink.copy(alpha = if (i % 3 == 0) 0.5f else 0.24f),
                topLeft = Offset(x, top),
                size = Size(ww, barHeight),
            )
            x += ww + size.width * 0.014f
        }
        drawRoundRect(
            color = c.ink.copy(alpha = 0.16f),
            topLeft = Offset(size.width * 0.14f, size.height * 0.7f),
            size = Size(size.width * 0.4f, 4.dp.toPx()),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
        )
        drawRoundRect(
            color = c.ink.copy(alpha = 0.1f),
            topLeft = Offset(size.width * 0.6f, size.height * 0.7f),
            size = Size(size.width * 0.22f, 4.dp.toPx()),
            cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
        )
    }
}

private const val STATUS_ALL = "all"
private const val STATUS_READY = "ready"
private const val STATUS_TRANSIT = "transit"
private const val STATUS_PICKED = "picked"

/** One status group: minimal hairline header (in ALL view only) + its rows. */
private fun LazyListScope.parcelGroup(
    key: String,
    label: String,
    parcels: List<ParcelUi>,
    fg: Color,
    showHeader: Boolean,
    onOpen: (ParcelUi) -> Unit,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    if (parcels.isEmpty()) return
    if (showHeader) {
        item(key = "group:$key", contentType = "group_header") {
            GroupHeader(
                label = label,
                count = parcels.size,
                fg = fg,
                actionLabel = actionLabel,
                onAction = onAction,
            )
        }
    }
    items(
        items = parcels,
        key = { "row:" + it.key },
        contentType = { "parcel_row" },
    ) { item ->
        ParcelRow(
            item = item,
            onOpen = { onOpen(item) },
        )
    }
}

/** Slim hairline section label — quiet and uncluttered. */
@Composable
private fun GroupHeader(
    label: String,
    count: Int,
    fg: Color,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val c = Tokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.paper)
            .padding(horizontal = Space.xl)
            .padding(top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(5.5.dp).clip(CircleShape).background(fg))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = count.toString(),
            style = Type.monoSmall,
            color = c.inkFaint,
            maxLines = 1,
        )
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f).height(1.dp).background(c.hairline.copy(alpha = 0.7f)))
        if (actionLabel != null && onAction != null) {
            Spacer(Modifier.width(8.dp))
            Text(
                text = actionLabel,
                style = Type.caption.copy(fontWeight = FontWeight.Medium),
                color = c.inkSoft,
                modifier = Modifier
                    .clip(PillShape)
                    .background(c.surfaceAlt)
                    .clickable(onClick = onAction)
                    .padding(horizontal = 9.dp, vertical = 3.dp),
            )
        }
    }
}

/** 全部 / 未取件 / 运输中 / 已取件 segmented control. */
@Composable
private fun StatusFilterBar(
    selected: String,
    readyCount: Int,
    transitCount: Int,
    pickedCount: Int,
    onSelect: (String) -> Unit,
) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.xl)
            .padding(top = 10.dp, bottom = 4.dp)
            .clip(PillShape)
            .background(c.surface)
            .border(1.dp, c.hairline, PillShape)
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusSegment("全部", readyCount + transitCount + pickedCount, null, selected == STATUS_ALL, Modifier.weight(1f)) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onSelect(STATUS_ALL)
        }
        StatusSegment("未取件", readyCount, c.danger, selected == STATUS_READY, Modifier.weight(1f)) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onSelect(STATUS_READY)
        }
        StatusSegment("运输中", transitCount, c.info, selected == STATUS_TRANSIT, Modifier.weight(1f)) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onSelect(STATUS_TRANSIT)
        }
        StatusSegment("已取件", pickedCount, c.success, selected == STATUS_PICKED, Modifier.weight(1f)) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onSelect(STATUS_PICKED)
        }
    }
}

@Composable
private fun StatusSegment(
    label: String,
    count: Int,
    dot: Color?,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = Tokens.colors
    val bg by animateColorAsState(
        targetValue = if (selected) c.ink else Color.Transparent,
        animationSpec = tween(Motion.quick),
        label = "segBg",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) c.paper else c.inkSoft,
        animationSpec = tween(Motion.quick),
        label = "segFg",
    )
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.96f)
    Row(
        modifier = modifier
            .height(33.dp)
            .deferredScale(scale)
            .clip(PillShape)
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dot != null) {
            Box(Modifier.size(5.dp).clip(CircleShape).background(if (selected) fg else dot))
            Spacer(Modifier.width(4.dp))
        }
        Text(
            text = label,
            style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
            color = fg,
            maxLines = 1,
        )
        Spacer(Modifier.width(3.dp))
        Text(
            text = count.toString(),
            style = Type.monoSmall,
            color = if (selected) fg.copy(alpha = 0.75f) else c.inkFaint,
            maxLines = 1,
        )
    }
}

