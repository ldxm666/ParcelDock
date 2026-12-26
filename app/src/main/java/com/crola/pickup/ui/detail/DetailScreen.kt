package com.crola.pickup.ui.detail

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.service.TaobaoParcels
import com.crola.pickup.ui.ParcelUi
import com.crola.pickup.ui.accountTitle
import com.crola.pickup.ui.appColor
import com.crola.pickup.ui.appLabel
import com.crola.pickup.ui.canonicalCarrier
import com.crola.pickup.ui.barcode.BarcodeBlock
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.CircleIconButton
import com.crola.pickup.ui.components.CodePlate
import com.crola.pickup.ui.components.ConfirmDialog
import com.crola.pickup.ui.components.DashedLine
import com.crola.pickup.ui.components.StatusPill
import com.crola.pickup.ui.components.deferredScale
import com.crola.pickup.ui.components.rememberPressScaleState
import com.crola.pickup.ui.formatTime
import com.crola.pickup.ui.theme.Motion
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.delay

private val TicketShape = RoundedCornerShape(Radius.hero)
private val InfoCardShape = RoundedCornerShape(Radius.card)
private val CopyBtnShape = RoundedCornerShape(16.dp)
private val StripShape = RoundedCornerShape(14.dp)

/** Minimalist full-screen pickup ticket overlay with one-tap status toggle and channel-aware barcode. */
@Composable
fun DetailScreen(
    item: ParcelUi,
    sourceRows: List<Parcel>,
    onBack: () -> Unit,
    onTogglePickedUp: () -> Unit,
    onDelete: (() -> Unit)? = null,
    onChanged: suspend () -> Unit = {},
) {
    val parcel = item.parcel
    val c = Tokens.colors
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scroll = rememberScrollState()
    var copied by remember(parcel.key) { mutableStateOf(false) }
    var confirmDelete by remember(parcel.key) { mutableStateOf(false) }
    // PDD dedicated per-parcel scan_code expands automatically; generic waybill barcode stays tidy & collapsible
    // because the universal outbound barcode now lives permanently at the top of Home.
    val isDedicatedPddScanCode = parcel.app == Apps.PDD && parcel.barcode.isNotEmpty()
    var showParcelBarcode by remember(parcel.key) { mutableStateOf(isDedicatedPddScanCode) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1500)
            copied = false
        }
    }
    val hasCode = parcel.pickupCode.isNotEmpty()
    val hasHostApp = parcel.app == Apps.PDD || parcel.app == Apps.CAINIAO
    val topInset = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val bottomInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(Modifier.fillMaxSize().background(c.paper)) {
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxHeight()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .widthIn(max = 640.dp)
                .fillMaxWidth()
                .verticalScroll(scroll)
                .padding(top = topInset + 6.dp, bottom = bottomInset + 24.dp)
                .padding(horizontal = Space.xl),
        ) {
            DetailTopBar(
                parcel = parcel,
                appLabelText = item.appLabel,
                onBack = onBack,
                onOpenApp = if (hasHostApp) {
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        openHost(context, parcel)
                    }
                } else null,
                onDelete = if (onDelete != null && (parcel.app == Apps.SCREEN || item.isPickedUp)) {
                    { confirmDelete = true }
                } else null,
            )
            Spacer(Modifier.height(16.dp))

            // ── Core Pickup Ticket ──────────────────────────────────────────────────
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(TicketShape)
                    .background(c.surface)
                    .border(1.dp, c.hairline, TicketShape)
                    .padding(18.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = item.placeLine,
                        style = Type.bodyStrong,
                        color = c.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    StatusPill(state = item.state, label = item.displayStatus)
                }
                Spacer(Modifier.height(12.dp))
                DashedLine(color = c.hairline)
                Spacer(Modifier.height(14.dp))
                CodePlate(
                    code = parcel.pickupCode,
                    modifier = Modifier.fillMaxWidth().height(112.dp),
                    emphasis = true,
                    struck = item.isPickedUp,
                    state = item.state,
                )
                val lookup = TaobaoParcels.target(parcel, sourceRows, System.currentTimeMillis())
                StationLookup(lookup, onChanged)
                if (parcel.stationAddress.isNotEmpty() || parcel.shelf.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (parcel.stationAddress.isNotEmpty()) {
                            Text(
                                text = parcel.stationAddress,
                                style = Type.caption,
                                color = c.inkSoft,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        } else {
                            Spacer(Modifier.weight(1f))
                        }
                        if (parcel.shelf.isNotEmpty()) {
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = "货架 ${parcel.shelf}",
                                style = Type.monoSmall.copy(fontWeight = FontWeight.Medium),
                                color = c.ink,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            DetailActions(
                hasCode = hasCode,
                copied = copied,
                isPickedUp = item.isPickedUp,
                onCopy = {
                    if (!hasCode) {
                        toast(context, "该包裹暂无取件码")
                    } else {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("pickup", parcel.pickupCode))
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        copied = true
                        toast(context, "已复制取件码")
                    }
                },
                onTogglePickedUp = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    onTogglePickedUp()
                    toast(context, if (item.isPickedUp) "已恢复为待取件" else "已标记为已取件")
                },
            )

            Spacer(Modifier.height(14.dp))
            ParcelExtras(parcel, onChanged)

            // ── Optional per-parcel barcode (collapsed by default unless PDD scan_code) ──
            val barcodeText = item.outboundBarcode
            if (barcodeText.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                val rot by animateFloatAsState(
                    targetValue = if (showParcelBarcode) 180f else 0f,
                    animationSpec = tween(Motion.quick),
                    label = "parcelBcRot",
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(StripShape)
                        .background(c.surface)
                        .border(1.dp, c.hairline, StripShape),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { showParcelBarcode = !showParcelBarcode }
                            .padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = PickupIcons.Barcode,
                            contentDescription = null,
                            tint = c.inkSoft,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (isDedicatedPddScanCode) "拼多多单包出库码" else "本单运单条形码",
                            style = Type.meta.copy(fontWeight = FontWeight.Medium),
                            color = c.ink,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = if (showParcelBarcode) "收起" else "展开",
                            style = Type.caption,
                            color = c.inkFaint,
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(
                            imageVector = PickupIcons.ChevronDown,
                            contentDescription = null,
                            tint = c.inkFaint,
                            modifier = Modifier.size(15.dp).graphicsLayer { rotationZ = rot },
                        )
                    }
                    AnimatedVisibility(
                        visible = showParcelBarcode,
                        enter = expandVertically(tween(Motion.quick)) + fadeIn(tween(Motion.micro)),
                        exit = shrinkVertically(tween(Motion.quick)) + fadeOut(tween(Motion.micro)),
                    ) {
                        Box(Modifier.padding(start = 10.dp, end = 10.dp, bottom = 10.dp)) {
                            BarcodeBlock(
                                text = barcodeText,
                                onCopy = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("barcode", barcodeText))
                                    toast(context, "已复制条码号")
                                },
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(InfoCardShape)
                    .background(c.surface)
                    .border(1.dp, c.hairline, InfoCardShape),
            ) {
                val rows = remember(item) { detailRows(item) }
                rows.forEachIndexed { index, row ->
                    InfoRow(
                        label = row.first,
                        value = row.second,
                        mono = row.third,
                        onCopy = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText(row.first, row.second))
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            toast(context, "已复制${row.first}")
                        },
                    )
                    if (index != rows.lastIndex) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .height(1.dp)
                                .background(c.hairline),
                        )
                    }
                }
            }
        }
    }

    if (confirmDelete && onDelete != null) {
        ConfirmDialog(
            title = if (item.isPickedUp) "清理这条已取件记录" else "删除这条记录",
            message = if (item.isPickedUp) {
                "移除「${parcel.pickupCode.ifEmpty { item.placeLine }}」？清理后不会再自动录入这条已签收包裹。"
            } else {
                "移除截屏识码记录「${parcel.pickupCode.ifEmpty { item.placeLine }}」？"
            },
            confirmLabel = if (item.isPickedUp) "清理" else "删除",
            onDismiss = { confirmDelete = false },
            onConfirm = {
                confirmDelete = false
                onDelete()
            },
        )
    }
}

@Composable
private fun DetailTopBar(
    parcel: Parcel,
    appLabelText: String,
    onBack: () -> Unit,
    onOpenApp: (() -> Unit)?,
    onDelete: (() -> Unit)?,
) {
    val c = Tokens.colors
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircleIconButton(
            icon = PickupIcons.Back,
            contentDescription = "返回",
            onClick = onBack,
        )
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("包裹详情", style = Type.title, color = c.ink)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(5.dp).clip(CircleShape).background(appColor(parcel.app, c)))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = appLabelText + " · " + accountTitle(parcel),
                    style = Type.caption,
                    color = c.inkFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (onOpenApp != null) {
            CircleIconButton(
                icon = PickupIcons.OpenExternal,
                contentDescription = "打开$appLabelText",
                onClick = onOpenApp,
            )
        }
        if (onDelete != null) {
            CircleIconButton(
                icon = Icons.Filled.Delete,
                contentDescription = "删除记录",
                onClick = onDelete,
            )
        }
    }
}

@Composable
private fun DetailActions(
    hasCode: Boolean,
    copied: Boolean,
    isPickedUp: Boolean,
    onCopy: () -> Unit,
    onTogglePickedUp: () -> Unit,
) {
    val c = Tokens.colors
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        val interaction = remember { MutableInteractionSource() }
        val scale = rememberPressScaleState(interaction, 0.965f)
        Box(
            modifier = Modifier
                .weight(1f)
                .height(48.dp)
                .deferredScale(scale)
                .clip(CopyBtnShape)
                .background(if (hasCode) c.ink else c.surfaceAlt)
                .clickable(interactionSource = interaction, indication = null, onClick = onCopy),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = copied,
                transitionSpec = {
                    (fadeIn(tween(Motion.quick)) + scaleIn(initialScale = 0.86f)) togetherWith
                        (fadeOut(tween(Motion.micro)) + scaleOut(targetScale = 0.86f))
                },
                label = "copyLabel",
            ) { done ->
                val tint = if (hasCode) c.paper else c.inkFaint
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = if (done) Icons.Filled.Check else PickupIcons.Copy,
                        contentDescription = null,
                        tint = tint,
                        modifier = Modifier.size(17.dp),
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = if (done) "已复制" else if (hasCode) "复制取件码" else "暂无取件码",
                        style = Type.bodyStrong,
                        color = tint,
                        maxLines = 1,
                    )
                }
            }
        }
        ActionButton(
            label = if (isPickedUp) "恢复待取件" else "标记已取件",
            icon = Icons.Filled.Check,
            onClick = onTogglePickedUp,
            primary = false,
            modifier = Modifier.weight(1f).height(48.dp),
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, mono: Boolean, onCopy: () -> Unit) {
    val c = Tokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCopy)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = Type.caption,
            color = c.inkFaint,
            modifier = Modifier.width(74.dp),
        )
        Text(
            text = value,
            style = if (mono) Type.mono.copy(fontSize = 12.5.sp) else Type.meta.copy(fontSize = 13.5.sp),
            color = c.ink,
            modifier = Modifier.weight(1f),
        )
    }
}

private fun detailRows(item: ParcelUi): List<Triple<String, String, Boolean>> {
    val p = item.parcel
    val out = ArrayList<Triple<String, String, Boolean>>(8)
    if (p.carrier.isNotEmpty()) out += Triple("快递公司", canonicalCarrier(p.carrier), false)
    if (p.trackingNo.isNotEmpty()) out += Triple("运单号", p.trackingNo, true)
    if (p.phoneTail.isNotEmpty()) out += Triple("手机尾号", p.phoneTail, true)
    out += Triple("状态", item.displayStatus, false)
    out += Triple("来源账号", "${item.appLabel} · ${accountTitle(p)}", false)
    out += Triple("更新时间", formatTime(p.updatedAt, "MM-dd HH:mm"), true)
    return out
}

private fun toast(context: Context, text: String) {
    Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
}

private fun openHost(context: Context, parcel: Parcel) {
    val pkg = when (parcel.app) {
        Apps.PDD -> Apps.PKG_PDD
        Apps.CAINIAO -> Apps.PKG_CAINIAO
        else -> {
            toast(context, "未知来源，无法打开")
            return
        }
    }
    val launch = context.packageManager.getLaunchIntentForPackage(pkg)
    if (launch == null) {
        toast(context, "未安装 ${appLabel(parcel.app)}")
        return
    }
    launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
    try {
        context.startActivity(launch)
    } catch (_: Throwable) {
        toast(context, "无法拉起 ${appLabel(parcel.app)}")
    }
}

