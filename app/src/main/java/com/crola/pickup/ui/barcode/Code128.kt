package com.crola.pickup.ui.barcode

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.crola.pickup.capture.FloatingCaptureController
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.ui.OutboundChannel
import com.crola.pickup.ui.OutboundCodeInfo
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.deferredScale
import com.crola.pickup.ui.components.rememberPressScaleState
import com.crola.pickup.ui.theme.Motion
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type

/**
 * ISO/IEC 15417 Code 128 Auto encoder (optimal Subset B + Subset C via dynamic programming) —
 * matches official Cainiao/ZXing Code 128 density so numeric runs inside 20-char `CS8...` and
 * 29-char `dd...` station barcodes pack 2 digits per symbol (30–48% wider, crisper bars).
 *
 * Table: 103 data/control symbols + 3 start symbols (6 runs of 1..4 modules, total 11 modules)
 * and the 4-bar stop pattern (13 modules). Bar/space runs alternate, starting with a bar.
 */
object Code128B {

    /** ISO/IEC 15417 symbol table, indexed by symbol value 0..106 (bar, space, bar, ...). */
    private val WIDTHS = arrayOf(
        "212222", "222122", "222221", "121223", "121322", "131222", "122213", "122312",
        "132212", "221213", "221312", "231212", "112232", "122132", "122231", "113222",
        "123122", "123221", "223211", "221132", "221231", "213212", "223112", "312131",
        "311222", "321122", "321221", "312212", "322112", "322211", "212123", "212321",
        "232121", "111323", "131123", "131321", "112313", "132113", "132311", "211313",
        "231113", "231311", "112133", "112331", "132131", "113123", "113321", "133121",
        "313121", "211331", "231131", "213113", "213311", "213131", "311123", "311321",
        "331121", "312113", "312311", "332111", "314111", "221411", "431111", "111224",
        "111422", "121124", "121421", "141122", "141221", "112214", "112412", "122114",
        "122411", "142112", "142211", "241211", "221114", "413111", "241112", "134111",
        "111242", "121142", "121241", "114212", "124112", "124211", "411212", "421112",
        "421211", "212141", "214121", "412121", "111143", "111341", "131141", "114113",
        "114311", "411113", "411311", "113141", "114131", "311141", "411131",
        "211412", // 103 Start A
        "211214", // 104 Start B
        "211232", // 105 Start C
        "2331112", // 106 Stop (4 bars / 3 spaces)
    )

    const val CODE_C = 99
    const val CODE_B = 100
    const val START_B = 104
    const val START_C = 105
    const val STOP = 106
    const val QUIET_MODULES = 10

    private const val INF = 1_000_000
    private val EMPTY = IntArray(0)

    /** Printable ASCII 0x20..0x7E; anything else is dropped rather than guessed. */
    fun sanitize(text: String): String = text.filter { it.code in 0x20..0x7E }

    /**
     * Computes the minimum-length Code 128 (Subsets B + C) symbol stream:
     * `[Start B|C, ...data/switch symbols, weighted mod-103 checksum, Stop]`.
     */
    internal fun encodeSymbols(clean: String): IntArray {
        val n = clean.length
        if (n == 0) return EMPTY

        // dp[state][i] = min symbol count (incl. Start) to encode clean[0..i-1] ending in state
        // state 0 = Subset B, state 1 = Subset C
        val dpB = IntArray(n + 1) { INF }
        val dpC = IntArray(n + 1) { INF }
        val prevB = IntArray(n + 1) { -1 } // encoded as (prevIndex shl 1) or prevState
        val prevC = IntArray(n + 1) { -1 }

        dpB[0] = 1 // Start B
        dpC[0] = 1 // Start C

        for (i in 0 until n) {
            val costB = dpB[i]
            val costC = dpC[i]

            // Step 1 char in Subset B
            if (costB + 1 < dpB[i + 1]) {
                dpB[i + 1] = costB + 1
                prevB[i + 1] = (i shl 1) or 0
            }
            if (costC + 2 < dpB[i + 1]) {
                dpB[i + 1] = costC + 2
                prevB[i + 1] = (i shl 1) or 1
            }

            // Step 2 digits in Subset C
            if (i + 1 < n && clean[i] in '0'..'9' && clean[i + 1] in '0'..'9') {
                if (costC + 1 < dpC[i + 2]) {
                    dpC[i + 2] = costC + 1
                    prevC[i + 2] = (i shl 1) or 1
                }
                if (costB + 2 < dpC[i + 2]) {
                    dpC[i + 2] = costB + 2
                    prevC[i + 2] = (i shl 1) or 0
                }
            }
        }

        // Backtrack minimum-cost path (prefer Subset B on exact tie for simple short strings)
        var state = if (dpC[n] < dpB[n]) 1 else 0
        var idx = n
        val rev = ArrayList<Int>(n + 4)
        while (idx > 0) {
            val packed = if (state == 0) prevB[idx] else prevC[idx]
            val pIdx = packed ushr 1
            val pState = packed and 1
            if (state == 0) {
                rev.add(clean[pIdx].code - 0x20)
                if (pState == 1) rev.add(CODE_B)
            } else {
                val pair = (clean[pIdx] - '0') * 10 + (clean[pIdx + 1] - '0')
                rev.add(pair)
                if (pState == 0) rev.add(CODE_C)
            }
            idx = pIdx
            state = pState
        }
        rev.add(if (state == 0) START_B else START_C)
        rev.reverse()

        val dataCount = rev.size
        val values = IntArray(dataCount + 2)
        var checksum = rev[0]
        values[0] = rev[0]
        for (k in 1 until dataCount) {
            val v = rev[k]
            values[k] = v
            checksum += v * k
        }
        values[dataCount] = checksum % 103
        values[dataCount + 1] = STOP
        return values
    }

    /**
     * Module stream: 1 = bar, 0 = space (optimal ISO/IEC 15417 Code 128 Auto B+C).
     * Quiet zone is not included — the painter adds exact pixel-snapped quiet zones.
     */
    fun modules(text: String): IntArray {
        val clean = sanitize(text)
        if (clean.isEmpty()) return EMPTY

        val values = encodeSymbols(clean)
        var total = 0
        for (value in values) {
            val pattern = WIDTHS[value]
            for (ch in pattern) total += ch - '0'
        }

        val out = IntArray(total)
        var cursor = 0
        var bar = true
        for (value in values) {
            for (ch in WIDTHS[value]) {
                val run = ch - '0'
                repeat(run) {
                    out[cursor++] = if (bar) 1 else 0
                }
                bar = !bar
            }
        }
        return out
    }

    /** Integer-aligned pixel layout so optical/laser station scanners see razor-sharp bar ratios. */
    internal data class PixelLayout(
        val modulePx: Float,
        val startXPx: Float,
        val integerSnapped: Boolean,
    )

    internal fun computePixelLayout(
        canvasWidthPx: Float,
        moduleCount: Int,
        quietModules: Int = QUIET_MODULES,
    ): PixelLayout {
        if (moduleCount <= 0 || canvasWidthPx <= 0f) return PixelLayout(0f, 0f, false)
        val totalWithQuiet = moduleCount + quietModules * 2
        val intModule = kotlin.math.floor(canvasWidthPx / totalWithQuiet).toInt()
        if (intModule >= 1) {
            val barcodePx = moduleCount * intModule
            val startX = kotlin.math.floor((canvasWidthPx - barcodePx) / 2f)
            return PixelLayout(intModule.toFloat(), startX, true)
        }
        // Very narrow container fallback: relax quiet zone to >= 4 modules before fractional scaling.
        val minQuietTotal = moduleCount + 8
        if (canvasWidthPx >= minQuietTotal) {
            val startX = kotlin.math.floor((canvasWidthPx - moduleCount) / 2f)
            return PixelLayout(1f, startX, true)
        }
        val module = canvasWidthPx / minQuietTotal
        return PixelLayout(module, 4f * module, false)
    }
}

private val OutboundCardShape = RoundedCornerShape(16.dp)
private val ChannelPillShape = RoundedCornerShape(Radius.full)
private val MiniBtnShape = RoundedCornerShape(8.dp)
private val DialogCardShape = RoundedCornerShape(Radius.dialog)
private val FieldShape = RoundedCornerShape(Radius.plate)

private val PlateInk = Color(0xFF101413)
private val PlateInkSoft = Color(0xFF66706B)
private val PlatePillBg = Color(0xFFF0F2EE)

/**
 * Draws pixel-aligned ISO/IEC 15417 Code 128 bars (pure `#000000` on pure `#FFFFFF` with
 * >= 10-module quiet zones on both sides). Snapping module width & X offsets to exact integer
 * physical pixels eliminates Skia subpixel anti-aliasing blur that breaks station scanners.
 */
@Composable
fun Code128Barcode(
    text: String,
    modifier: Modifier = Modifier,
    barColor: Color = Color.Black,
) {
    val modules = remember(text) { Code128B.modules(text) }
    Canvas(modifier) {
        if (modules.isEmpty()) return@Canvas
        // Guarantee pure white background + quiet zones regardless of parent surface tint.
        drawRect(color = Color.White, topLeft = Offset.Zero, size = size)
        val layout = Code128B.computePixelLayout(size.width, modules.size)
        val module = layout.modulePx
        if (module <= 0f) return@Canvas
        var x = layout.startXPx
        var i = 0
        while (i < modules.size) {
            val bit = modules[i]
            var run = 1
            while (i + run < modules.size && modules[i + run] == bit) run++
            if (bit == 1) {
                drawRect(
                    color = barColor,
                    topLeft = Offset(x, 0f),
                    size = Size(run * module, size.height),
                )
            }
            x += run * module
            i += run
        }
    }
}

/**
 * Scannable outbound-barcode plate: white card, black bars, readable text underneath and
 * tap-to-copy. Fixed colours (`barColor` / white plate) so dark mode can never invert it.
 */
@Composable
fun BarcodeBlock(
    text: String,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val scale = rememberPressScaleState(interaction, 0.985f)
    val shape = remember { RoundedCornerShape(14.dp) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .deferredScale(scale)
            .clip(shape)
            .background(Color.White)
            .border(1.dp, c.hairline.copy(alpha = 0.5f), shape)
            .clickable(interactionSource = interaction, indication = null) {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                onCopy()
            }
            .padding(horizontal = 12.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Code128Barcode(
            text = text,
            modifier = Modifier.fillMaxWidth().height(76.dp),
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = text,
            style = Type.mono.copy(fontSize = 13.sp, fontWeight = FontWeight.Medium, letterSpacing = 1.1.sp),
            color = PlateInk,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Code 128 · 点击复制条码号",
            style = Type.caption,
            color = PlateInkSoft,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * Always-available Home outbound barcode strip with explicit channel separation:
 * 菜鸟出库 (global station identity code) vs 拼多多出库 (independent PDD outbound/scan code).
 */
@Composable
fun GlobalOutboundCard(
    channel: OutboundChannel,
    info: OutboundCodeInfo,
    expanded: Boolean,
    refreshing: Boolean,
    onSelectChannel: (OutboundChannel) -> Unit,
    onToggleExpanded: () -> Unit,
    onOpenFullscreen: () -> Unit,
    onRefreshCode: () -> Unit,
    onEditCode: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    val haptics = LocalHapticFeedback.current
    val chevronRot by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(Motion.quick),
        label = "outboundChevron",
    )
    val context = LocalContext.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(OutboundCardShape)
            .background(Color.White)
            .border(1.dp, c.hairline.copy(alpha = if (c.isDark) 0.45f else 0.9f), OutboundCardShape)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        // Header: 菜鸟出库 ⇄ 拼多多出库 + compact actions
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .clip(ChannelPillShape)
                    .background(PlatePillBg)
                    .padding(2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ChannelTab(
                    label = "菜鸟出库",
                    dot = c.cainiao,
                    selected = channel == OutboundChannel.CAINIAO,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectChannel(OutboundChannel.CAINIAO)
                    },
                )
                ChannelTab(
                    label = "拼多多出库",
                    dot = c.pdd,
                    selected = channel == OutboundChannel.PDD,
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onSelectChannel(OutboundChannel.PDD)
                    },
                )
            }
            Spacer(Modifier.weight(1f))
            OutboundMiniIcon(
                contentDescription = "同步${channel.label}码",
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onRefreshCode()
                },
            ) {
                if (refreshing) {
                    SpinningMiniRefresh(tint = c.accent)
                } else {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        tint = PlateInkSoft,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
            Spacer(Modifier.width(2.dp))
            OutboundMiniIcon(
                contentDescription = "编辑出库码",
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onEditCode()
                },
            ) {
                Icon(
                    imageVector = PickupIcons.Edit,
                    contentDescription = null,
                    tint = PlateInkSoft,
                    modifier = Modifier.size(14.dp),
                )
            }
            Spacer(Modifier.width(2.dp))
            OutboundMiniIcon(
                contentDescription = if (expanded) "收起条形码" else "展开条形码",
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onToggleExpanded()
                },
            ) {
                Icon(
                    imageVector = PickupIcons.ChevronDown,
                    contentDescription = null,
                    tint = PlateInkSoft,
                    modifier = Modifier
                        .size(15.dp)
                        .graphicsLayer { rotationZ = chevronRot },
                )
            }
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(Motion.quick, easing = Motion.Emphasized)) + fadeIn(tween(Motion.micro)),
            exit = shrinkVertically(tween(Motion.quick, easing = Motion.Exit)) + fadeOut(tween(Motion.micro)),
        ) {
            if (info.code.isNotEmpty()) {
                val interaction = remember { MutableInteractionSource() }
                val scale = rememberPressScaleState(interaction, 0.985f)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .deferredScale(scale)
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(interactionSource = interaction, indication = null) {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onOpenFullscreen()
                        }
                        .padding(top = 2.dp, bottom = 2.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Code128Barcode(
                        text = info.code,
                        modifier = Modifier.fillMaxWidth().height(68.dp),
                    )
                    Spacer(Modifier.height(7.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = info.code,
                            style = Type.mono.copy(fontSize = 12.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.8.sp),
                            color = PlateInk,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        val meta = buildString {
                            append(info.sourceLabel)
                            if (info.expireLabel.isNotEmpty()) append(" · ").append(info.expireLabel)
                        }
                        Text(
                            text = meta,
                            style = Type.caption,
                            color = PlateInkSoft,
                            maxLines = 1,
                        )
                        Spacer(Modifier.width(5.dp))
                        Icon(
                            imageVector = PickupIcons.Expand,
                            contentDescription = "全屏亮码",
                            tint = PlateInkSoft,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp, bottom = 2.dp, start = 4.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (refreshing) {
                                "正在获取${channel.label}码…"
                            } else if (channel == OutboundChannel.CAINIAO) {
                                info.sourceLabel
                            } else {
                                "未获取拼多多出库码"
                            },
                            style = Type.meta.copy(fontWeight = FontWeight.Medium),
                            color = PlateInk,
                            maxLines = 1,
                        )
                        Text(
                            text = if (channel == OutboundChannel.CAINIAO) {
                                "登录淘宝可同步，也可去菜鸟首页亮码"
                            } else {
                                "已登录拼多多可自动同步，与菜鸟出库码独立"
                            },
                            style = Type.caption,
                            color = PlateInkSoft,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    MiniPillAction(
                        label = if (refreshing) "同步中" else "同步",
                        dark = true,
                        onClick = onRefreshCode,
                    )
                    Spacer(Modifier.width(6.dp))
                    MiniPillAction(label = "录入", dark = false, onClick = onEditCode)
                }
            }
        }
        if (channel == OutboundChannel.CAINIAO && expanded) {
            StationShortcut { openCainiaoStation(context) }
        }
    }
}

@Composable
internal fun StationShortcut(onClick: () -> Unit) {
    val context = LocalContext.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("菜鸟 App 当次条码", style = Type.caption, color = PlateInkSoft, modifier = Modifier.weight(1f))
        MiniPillAction("识别原码", dark = true) { FloatingCaptureController.requestStation(context) }
        Spacer(Modifier.width(6.dp))
        MiniPillAction("打开菜鸟", dark = false, onClick = onClick)
    }
}

@Composable
private fun ChannelTab(
    label: String,
    dot: Color,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val bg by animateColorAsState(
        targetValue = if (selected) PlateInk else Color.Transparent,
        animationSpec = tween(Motion.micro),
        label = "chBg",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) Color.White else PlateInkSoft,
        animationSpec = tween(Motion.micro),
        label = "chFg",
    )
    Row(
        modifier = Modifier
            .clip(ChannelPillShape)
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(5.5.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            style = Type.caption.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium),
            color = fg,
            maxLines = 1,
        )
    }
}

@Composable
private fun OutboundMiniIcon(
    contentDescription: String,
    onClick: () -> Unit,
    content: @Composable () -> Unit,
) {
    Box(
        modifier = Modifier
            .size(28.dp)
            .clip(MiniBtnShape)
            .semantics { this.contentDescription = contentDescription }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun MiniPillAction(label: String, dark: Boolean, onClick: () -> Unit) {
    Text(
        text = label,
        style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
        color = if (dark) Color.White else PlateInk,
        modifier = Modifier
            .clip(ChannelPillShape)
            .background(if (dark) PlateInk else PlatePillBg)
            .clickable(onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 5.dp),
    )
}

@Composable
private fun SpinningMiniRefresh(tint: Color) {
    val transition = rememberInfiniteTransition(label = "outboundSpin")
    val deg by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(850, easing = LinearEasing)),
        label = "deg",
    )
    Icon(
        imageVector = Icons.Filled.Refresh,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(15.dp).graphicsLayer { rotationZ = deg },
    )
}

/**
 * High-contrast fullscreen outbound barcode dialog that temporarily boosts screen
 * brightness to 100% while open and restores the previous brightness on dismiss.
 */
@Composable
fun FullscreenBarcodeDialog(
    info: OutboundCodeInfo,
    showShortcuts: Boolean = true,
    onDismiss: () -> Unit,
) {
    val c = Tokens.colors
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val dotColor = if (info.channel == OutboundChannel.CAINIAO) c.cainiao else c.pdd

    // Temporarily raise brightness for effortless station scanning, then restore.
    DisposableEffect(context) {
        val activity = context.findActivity()
        val window = activity?.window
        val prev = window?.attributes?.screenBrightness
        if (window != null) {
            runCatching {
                val lp = window.attributes
                lp.screenBrightness = 1.0f
                window.attributes = lp
            }
        }
        onDispose {
            if (window != null && prev != null) {
                runCatching {
                    val lp = window.attributes
                    lp.screenBrightness = prev
                    window.attributes = lp
                }
            }
        }
    }

    var landscape by remember { mutableStateOf(false) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        if (landscape) {
            // 90-degree rotated full-height landscape barcode mode (mirrors Cainiao's
            // IdentityCodeLargeShowPop) so wide bars scan instantaneously on any kiosk camera.
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.White)
                    .clickable { landscape = false },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    modifier = Modifier
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(
                                constraints.copy(
                                    minWidth = 0,
                                    minHeight = 0,
                                    maxWidth = constraints.maxHeight,
                                    maxHeight = constraints.maxWidth,
                                ),
                            )
                            layout(placeable.height, placeable.width) {
                                placeable.placeWithLayer(
                                    x = (placeable.height - placeable.width) / 2,
                                    y = (placeable.width - placeable.height) / 2,
                                ) {
                                    rotationZ = 90f
                                }
                            }
                        }
                        .padding(horizontal = 36.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = "${info.channel.label} · ${info.sourceLabel} · 点击退出横屏",
                        style = Type.caption,
                        color = PlateInkSoft,
                    )
                    Spacer(Modifier.height(14.dp))
                    Code128Barcode(
                        text = info.code,
                        modifier = Modifier.fillMaxWidth().height(168.dp),
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = info.code,
                        style = Type.mono.copy(fontSize = 18.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.8.sp),
                        color = PlateInk,
                        textAlign = TextAlign.Center,
                    )
                }
            }
            return@Dialog
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .clip(DialogCardShape)
                    .background(Color.White)
                    .padding(horizontal = 18.dp, vertical = 22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(dotColor))
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = info.channel.label,
                        style = Type.title,
                        color = PlateInk,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = info.sourceLabel,
                        style = Type.caption,
                        color = PlateInkSoft,
                        modifier = Modifier
                            .clip(ChannelPillShape)
                            .background(PlatePillBg)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                    Spacer(Modifier.weight(1f))
                    MiniPillAction(
                        label = "横屏放大",
                        dark = false,
                        onClick = { landscape = true },
                    )
                }
                Spacer(Modifier.height(20.dp))
                Code128Barcode(
                    text = info.code,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(132.dp)
                        .clickable { landscape = true },
                )
                Spacer(Modifier.height(14.dp))
                Text(
                    text = info.code,
                    style = Type.mono.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp),
                    color = PlateInk,
                    textAlign = TextAlign.Center,
                )
                if (info.expireLabel.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text("${info.expireLabel} · 屏幕已提亮", style = Type.caption, color = PlateInkSoft)
                }
                if (showShortcuts && info.channel == OutboundChannel.CAINIAO) {
                    StationShortcut { openCainiaoStation(context) }
                }
                Spacer(Modifier.height(20.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton(
                        label = "复制条码",
                        icon = PickupIcons.Copy,
                        primary = false,
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("outbound", info.code))
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            Toast.makeText(context, "已复制${info.channel.label}条码", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        label = "关闭",
                        primary = true,
                        onClick = onDismiss,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** Modal dialog for manually setting, pasting, or clearing Cainiao vs PDD outbound barcode. */
@Composable
fun EditOutboundCodeDialog(
    channel: OutboundChannel,
    currentValue: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val c = Tokens.colors
    val context = LocalContext.current
    var text by remember(channel, currentValue) { mutableStateOf(currentValue) }
    val title = if (channel == OutboundChannel.CAINIAO) "设置菜鸟出库码" else "设置拼多多出库码"
    val hint = if (channel == OutboundChannel.CAINIAO) {
        "请录入菜鸟当前的 20 位出库码。仅临时展示 2 分钟，留空恢复自动同步。"
    } else {
        "与菜鸟出库码独立使用；可粘贴拼多多出库码，或用悬浮识码自动抓取。"
    }

    fun save() {
        if (channel == OutboundChannel.CAINIAO && text.isNotBlank() && !CainiaoStationCode.acceptsManual(text.trim())) {
            val message = if (text.trim().startsWith("CS20")) {
                "旧版淘宝码已停用，请在菜鸟首页查看当前出库码"
            } else {
                "请输入 CS 开头的 20 位完整出库码"
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        } else onSave(text.trim())
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier.fillMaxWidth().padding(24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 380.dp)
                    .fillMaxWidth()
                    .clip(DialogCardShape)
                    .background(c.surface)
                    .border(1.dp, c.hairline, DialogCardShape)
                    .padding(20.dp),
            ) {
                Text(title, style = Type.title, color = c.ink)
                Spacer(Modifier.height(6.dp))
                Text(hint, style = Type.caption, color = c.inkSoft)
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(FieldShape)
                        .background(c.surfaceAlt.copy(alpha = 0.6f))
                        .border(1.dp, c.hairline, FieldShape)
                        .padding(horizontal = 12.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicTextField(
                        value = text,
                        onValueChange = { raw -> text = raw.take(64) },
                        singleLine = true,
                        textStyle = Type.mono.copy(fontSize = 14.sp, color = c.ink),
                        cursorBrush = SolidColor(c.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { save() }),
                        modifier = Modifier.weight(1f),
                        decorationBox = { inner ->
                            Box {
                                if (text.isEmpty()) {
                                    Text(
                                        text = if (channel == OutboundChannel.CAINIAO) "输入或粘贴菜鸟当前出库码" else "输入或粘贴条码号",
                                        style = Type.mono.copy(fontSize = 14.sp),
                                        color = c.inkFaint,
                                    )
                                }
                                inner()
                            }
                        },
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "粘贴",
                        style = Type.caption.copy(fontWeight = FontWeight.Medium),
                        color = c.accent,
                        modifier = Modifier
                            .clip(MiniBtnShape)
                            .clickable {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                                val clean = clip.trim().take(64)
                                if (clean.isNotEmpty()) {
                                    text = clean
                                } else {
                                    Toast.makeText(context, "剪贴板为空", Toast.LENGTH_SHORT).show()
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                }
                Spacer(Modifier.height(18.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton(
                        label = if (currentValue.isNotEmpty()) "恢复默认" else "取消",
                        primary = false,
                        onClick = {
                            if (currentValue.isNotEmpty()) onSave("") else onDismiss()
                        },
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        label = "保存",
                        primary = true,
                        onClick = { save() },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

