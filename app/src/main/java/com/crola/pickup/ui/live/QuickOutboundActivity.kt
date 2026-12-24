package com.crola.pickup.ui.live

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.crola.pickup.MainActivity
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.live.LiveNotificationSupport
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.OutboundChannel
import com.crola.pickup.ui.ParcelUi
import com.crola.pickup.ui.PickupController
import com.crola.pickup.ui.barcode.Code128Barcode
import com.crola.pickup.ui.barcode.StationShortcut
import com.crola.pickup.ui.barcode.currentOutboundInfo
import com.crola.pickup.ui.barcode.openCainiaoStation
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.TinyTag
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.PickupTheme
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.launch

private val ModalShape = RoundedCornerShape(Radius.hero)
private val BarcodeBoxShape = RoundedCornerShape(14.dp)
private val PillShape = RoundedCornerShape(Radius.full)
private val CodeBadgeShape = RoundedCornerShape(8.dp)

/**
 * Instant translucent 100%-brightness Outbound Barcode + Waiting Pickup Checklist popup,
 * launched in 1 tap directly from the expanded Super Island / Live Activity.
 *
 * Lets the user scan 菜鸟出库码 or 拼多多出库码 at the kiosk without navigating through the full app,
 * auto-renews expired PDD identity codes, and lets them copy or check off waiting pickup codes on the spot.
 */
class QuickOutboundActivity : ComponentActivity() {

    private val initialChannel = mutableStateOf(OutboundChannel.CAINIAO)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        initialChannel.value = parseChannel(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        initialChannel.value = parseChannel(intent)
        val app = applicationContext
        setContent {
            PickupTheme {
                val controller = remember {
                    PickupController { PickupDb.get(app) }.apply {
                        onParcelsUpdated = { items -> LiveActivityManager.syncParcels(app, items) }
                    }
                }
                QuickOutboundOverlay(
                    controller = controller,
                    channel = initialChannel.value,
                    onSelectChannel = { initialChannel.value = it },
                    onOpenFullApp = {
                        startActivity(
                            Intent(this, MainActivity::class.java).apply {
                                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                            },
                        )
                        finish()
                    },
                    onClose = { finish() },
                )
            }
        }
    }

    private fun parseChannel(intent: Intent?): OutboundChannel =
        when (intent?.getStringExtra(LiveNotificationSupport.EXTRA_OUTBOUND_CHANNEL)?.lowercase()) {
            "pdd" -> OutboundChannel.PDD
            else -> OutboundChannel.CAINIAO
        }
}

@Composable
private fun QuickOutboundOverlay(
    controller: PickupController,
    channel: OutboundChannel,
    onSelectChannel: (OutboundChannel) -> Unit,
    onOpenFullApp: () -> Unit,
    onClose: () -> Unit,
) {
    val c = Tokens.colors
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    // Boost screen brightness to 100% for instant scanner readability, restore on exit.
    DisposableEffect(Unit) {
        val win = (context as? ComponentActivity)?.window
        val prev = win?.attributes?.screenBrightness ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (win != null) {
            win.attributes = win.attributes.apply { screenBrightness = 1f }
        }
        onDispose {
            if (win != null) {
                win.attributes = win.attributes.apply { screenBrightness = prev }
            }
        }
    }

    LifecycleResumeEffect(controller) {
        val reload: () -> Unit = {
            scope.launch { controller.refresh(initial = controller.loading, silent = true) }
        }
        IngestHandler.addDataListener(reload)
        reload()
        onPauseOrDispose { IngestHandler.removeDataListener(reload) }
    }

    val info = currentOutboundInfo(controller, channel)
    val refreshing = controller.isRefreshingOutbound(channel)
    val readyParcels = controller.defaultReady

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.62f))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onClose,
            )
            .padding(horizontal = 18.dp, vertical = 28.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 460.dp)
                .fillMaxWidth()
                .clip(ModalShape)
                .background(c.surface)
                .border(1.dp, c.hairline, ModalShape)
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = {},
                )
                .padding(horizontal = 18.dp, vertical = 18.dp),
        ) {
            // Top bar: dual channel switcher + refresh + close
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .clip(PillShape)
                        .background(c.surfaceAlt)
                        .padding(3.dp),
                ) {
                    ChannelPill(
                        label = "菜鸟出库",
                        dotColor = c.cainiao,
                        selected = channel == OutboundChannel.CAINIAO,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectChannel(OutboundChannel.CAINIAO) },
                    )
                    ChannelPill(
                        label = "拼多多出库",
                        dotColor = c.pdd,
                        selected = channel == OutboundChannel.PDD,
                        modifier = Modifier.weight(1f),
                        onClick = { onSelectChannel(OutboundChannel.PDD) },
                    )
                }
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surfaceAlt)
                        .clickable {
                            scope.launch {
                                val msg = controller.refreshOutbound(context, channel)
                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (refreshing) {
                        CircularProgressIndicator(strokeWidth = 2.dp, color = c.ink, modifier = Modifier.size(15.dp))
                    } else {
                        Icon(Icons.Filled.Refresh, "刷新出库码", tint = c.inkSoft, modifier = Modifier.size(16.dp))
                    }
                }
                Spacer(Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surfaceAlt)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Close, "关闭", tint = c.inkSoft, modifier = Modifier.size(16.dp))
                }
            }

            Spacer(Modifier.height(14.dp))

            // High-contrast 100%-brightness barcode box (always pure white background for optical scanners)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(BarcodeBoxShape)
                    .background(Color.White)
                    .border(1.dp, Color(0xFFE5E5E0), BarcodeBoxShape)
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TinyTag(info.sourceLabel, Color(0xFF444444), Color(0xFFF1F2EE))
                    if (info.expireLabel.isNotEmpty()) {
                        Spacer(Modifier.width(6.dp))
                        Text(info.expireLabel, style = Type.caption, color = Color(0xFF777777))
                    }
                    Spacer(Modifier.weight(1f))
                    Text("已提亮 100%", style = Type.caption, color = c.accent)
                }

                Spacer(Modifier.height(12.dp))

                if (info.code.isNotEmpty()) {
                    Code128Barcode(
                        text = info.code,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(104.dp)
                            .clickable {
                                copyText(context, info.code, "已复制出库码")
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            },
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = info.code,
                        style = Type.mono.copy(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.sp),
                        color = Color(0xFF141414),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable {
                            copyText(context, info.code, "已复制出库码")
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        },
                    )
                } else {
                    Box(
                        modifier = Modifier.fillMaxWidth().height(92.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            if (refreshing) {
                                CircularProgressIndicator(strokeWidth = 2.dp, color = Color(0xFF141414), modifier = Modifier.size(20.dp))
                                Spacer(Modifier.height(8.dp))
                                Text("正在自动获取${channel.label}…", style = Type.caption, color = Color(0xFF666666))
                            } else {
                                Text(
                                    text = if (channel == OutboundChannel.PDD) {
                                        "暂无拼多多出库码，点右上角刷新或先登录拼多多"
                                    } else {
                                        info.sourceLabel
                                    },
                                    style = Type.caption,
                                    color = Color(0xFF666666),
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }

            if (channel == OutboundChannel.CAINIAO) {
                StationShortcut { openCainiaoStation(context) }
            }

            // Waiting pickup codes quick tray (so user can check codes & mark picked right after scanning!)
            if (readyParcels.isNotEmpty()) {
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "待取件取件码",
                        style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
                        color = c.inkSoft,
                    )
                    Spacer(Modifier.width(6.dp))
                    TinyTag("${readyParcels.size} 件", c.danger, c.dangerSoft)
                }
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 190.dp)
                        .verticalScroll(rememberScrollState())
                        .clip(BarcodeBoxShape)
                        .background(c.paper)
                        .border(1.dp, c.hairline, BarcodeBoxShape)
                        .padding(vertical = 4.dp),
                ) {
                    readyParcels.forEachIndexed { idx, item ->
                        if (idx > 0) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp)
                                    .height(1.dp)
                                    .background(c.hairline),
                            )
                        }
                        QuickPickupItemRow(
                            item = item,
                            onCopy = {
                                if (item.pickupCode.isNotEmpty()) {
                                    copyText(context, item.pickupCode, "已复制 ${item.pickupCode}")
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            },
                            onMarkPicked = {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                scope.launch {
                                    controller.toggleParcelPickedUp(item)
                                    Toast.makeText(context, "已标记取件", Toast.LENGTH_SHORT).show()
                                }
                            },
                        )
                    }
                }
            }

            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton(
                    label = "打开主界面",
                    icon = PickupIcons.OpenExternal,
                    onClick = onOpenFullApp,
                    primary = false,
                    modifier = Modifier.weight(1f).height(44.dp),
                )
                ActionButton(
                    label = "完成关闭",
                    onClick = onClose,
                    primary = true,
                    modifier = Modifier.weight(1f).height(44.dp),
                )
            }
        }
    }
}

@Composable
private fun ChannelPill(
    label: String,
    dotColor: Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = Tokens.colors
    Row(
        modifier = modifier
            .height(32.dp)
            .clip(PillShape)
            .background(if (selected) c.ink else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
            color = if (selected) c.paper else c.inkSoft,
            maxLines = 1,
        )
    }
}

@Composable
private fun QuickPickupItemRow(
    item: ParcelUi,
    onCopy: () -> Unit,
    onMarkPicked: () -> Unit,
) {
    val c = Tokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCopy)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = item.pickupCode.ifEmpty { "待取件" },
            style = Type.mono.copy(fontSize = 13.5.sp, fontWeight = FontWeight.Bold),
            color = c.paper,
            modifier = Modifier
                .clip(CodeBadgeShape)
                .background(c.ink)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        )
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = item.placeLine,
                style = Type.meta.copy(fontWeight = FontWeight.Medium),
                color = c.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (item.metaLine.isNotEmpty()) {
                Text(
                    text = item.metaLine,
                    style = Type.caption,
                    color = c.inkFaint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(6.dp))
        Row(
            modifier = Modifier
                .clip(PillShape)
                .background(c.successSoft)
                .clickable(onClick = onMarkPicked)
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Check, "标记已取", tint = c.success, modifier = Modifier.size(13.dp))
            Spacer(Modifier.width(2.dp))
            Text("已取", style = Type.caption.copy(fontWeight = FontWeight.SemiBold), color = c.success)
        }
    }
}

private fun copyText(ctx: Context, text: String, toast: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText("pickup", text))
    Toast.makeText(ctx, toast, Toast.LENGTH_SHORT).show()
}
