package com.crola.pickup.ui.settings

import android.widget.Toast
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.crola.pickup.BuildConfig
import com.crola.pickup.ui.PhoneResult
import com.crola.pickup.ui.PickupController
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.CircleIconButton
import com.crola.pickup.ui.components.ConfirmDialog
import com.crola.pickup.ui.theme.Motion
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Settings as a modal sheet: guard phone, auto-fetch, refresh, scope reminder and the
 * destructive clear — everything the old long-press layout carried, one thumb away.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConfigSheet(controller: PickupController, onDismiss: () -> Unit) {
    val c = Tokens.colors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        sheetMaxWidth = 640.dp,
        containerColor = c.surface,
        contentColor = c.ink,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet),
        scrimColor = if (c.isDark) Color.Black.copy(alpha = 0.62f) else c.scrim.copy(alpha = 0.34f),
        dragHandle = { SheetHandle() },
    ) {
        ConfigSheetContent(controller = controller, onDismiss = onDismiss)
    }
}

@Composable
private fun SheetHandle() {
    val c = Tokens.colors
    Box(
        Modifier
            .padding(top = 10.dp, bottom = 4.dp)
            .size(width = 34.dp, height = 4.dp)
            .clip(CircleShape)
            .background(c.hairline),
    )
}

@Composable
private fun ConfigSheetContent(controller: PickupController, onDismiss: () -> Unit) {
    val c = Tokens.colors
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    val config = controller.config
    var phone by remember { mutableStateOf(config.guardPhone) }
    var phoneError by remember { mutableStateOf(false) }
    var savedFlash by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    LaunchedEffect(savedFlash) {
        if (savedFlash) {
            delay(1500)
            savedFlash = false
        }
    }

    fun toast(text: String) {
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    }

    val savePhone: () -> Unit = {
        val digits = phone.filter { it.isDigit() }
        if (digits.isNotEmpty() && digits.length < 7) {
            phoneError = true
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            toast("手机号位数不对（至少 7 位）")
        } else {
            phoneError = false
            scope.launch {
                when (val result = controller.savePhone(digits)) {
                    is PhoneResult.Invalid -> {
                        phoneError = true
                        toast("手机号位数不对（至少 7 位）")
                    }

                    is PhoneResult.Saved -> {
                        phone = result.phone
                        savedFlash = true
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        toast("已保存常驻手机号：${result.phone}")
                    }

                    PhoneResult.Cleared -> {
                        phone = ""
                        toast("已清除常驻手机号")
                    }
                }
            }
        }
    }

    val clearPhone: () -> Unit = {
        phone = ""
        phoneError = false
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        scope.launch {
            controller.savePhone("")
            toast("已清除常驻手机号")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .imePadding()
            .navigationBarsPadding()
            .padding(horizontal = 22.dp)
            .padding(bottom = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("设置", style = Type.headline, color = c.ink, modifier = Modifier.weight(1f))
            CircleIconButton(
                icon = Icons.Filled.Close,
                contentDescription = "关闭设置",
                onClick = onDismiss,
            )
        }
        Spacer(Modifier.height(18.dp))

        // ── guard phone ─────────────────────────────────────────────────────────────
        Text("常驻手机号", style = Type.eyebrow, color = c.inkFaint)
        Spacer(Modifier.height(8.dp))
        Text(
            text = "用于按尾号匹配已采集/已保存凭证的账号并自动刷新；只保存数字，留空即不启用（注：拼多多/菜鸟无公开按纯手机号查件接口，仍需先登录账号或启用 Hook）。",
            style = Type.meta,
            color = c.inkSoft,
        )
        Spacer(Modifier.height(12.dp))
        val fieldShape = RoundedCornerShape(Radius.plate)
        val borderColor = when {
            phoneError -> c.danger
            phone.isNotEmpty() -> c.ink.copy(alpha = 0.35f)
            else -> c.hairline
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(fieldShape)
                .background(c.surfaceAlt.copy(alpha = 0.55f))
                .border(1.dp, borderColor, fieldShape)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = phone,
                onValueChange = { value ->
                    phone = value.filter { it.isDigit() }.take(18)
                    phoneError = false
                    savedFlash = false
                },
                singleLine = true,
                textStyle = Type.mono.copy(fontSize = 17.sp, fontWeight = FontWeight.Medium, color = c.ink, letterSpacing = 0.6.sp),
                cursorBrush = SolidColor(c.accent),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { savePhone() }),
                modifier = Modifier.weight(1f).padding(vertical = 14.dp),
                decorationBox = { inner ->
                    Box {
                        if (phone.isEmpty()) {
                            Text(
                                text = "138 0000 0000",
                                style = Type.mono.copy(fontSize = 17.sp, letterSpacing = 0.6.sp),
                                color = c.inkFaint,
                            )
                        }
                        inner()
                    }
                },
            )
            if (phone.isNotEmpty()) {
                Text(
                    text = "清除",
                    style = Type.caption,
                    color = c.inkSoft,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable {
                            phone = ""
                            phoneError = false
                        }
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                )
            }
        }
        AnimatedVisibility(visible = phoneError) {
            Text(
                text = "至少 7 位数字",
                style = Type.caption,
                color = c.danger,
                modifier = Modifier.padding(top = 6.dp),
            )
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            ActionButton(
                label = "清除",
                onClick = clearPhone,
                primary = false,
                enabled = phone.isNotEmpty() || config.guardPhone.isNotEmpty(),
                modifier = Modifier.weight(1f),
            )
            ActionButton(
                label = if (savedFlash) "已保存" else "保存",
                icon = if (savedFlash) Icons.Filled.Check else null,
                onClick = savePhone,
                modifier = Modifier.weight(1.4f),
            )
        }

        Spacer(Modifier.height(22.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(c.hairline))
        Spacer(Modifier.height(4.dp))

        // ── auto fetch ─────────────────────────────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("自动获取", style = Type.bodyStrong, color = c.ink)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "打开拼多多 / 菜鸟的取件码页面时自动捕获并回填",
                    style = Type.caption,
                    color = c.inkFaint,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = config.autoFetch,
                onCheckedChange = { on ->
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    scope.launch { controller.setAutoFetch(on) }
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

        // ── refresh ───────────────────────────────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("重新读取", style = Type.bodyStrong, color = c.ink)
                Spacer(Modifier.height(2.dp))
                Text("从本机数据库重新加载已采集的数据", style = Type.caption, color = c.inkFaint)
            }
            Spacer(Modifier.width(12.dp))
            RefreshButton(refreshing = controller.refreshing) {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                scope.launch { controller.refresh() }
            }
        }

        Spacer(Modifier.height(10.dp))
        // ── scope reminder ────────────────────────────────────────────────────────
        val noteShape = RoundedCornerShape(16.dp)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(noteShape)
                .background(c.surfaceAlt.copy(alpha = 0.5f))
                .border(1.dp, c.hairline, noteShape)
                .padding(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(c.accent))
                Spacer(Modifier.width(7.dp))
                Text("作用域", style = Type.eyebrow, color = c.inkFaint)
                Spacer(Modifier.weight(1f))
                Text("拼多多 · 菜鸟", style = Type.monoSmall, color = c.inkSoft)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = "需在 LSPosed 管理器中启用本模块并勾选这两个作用域；未勾选时不会采集到任何数据。",
                style = Type.caption,
                color = c.inkSoft,
            )
        }

        Spacer(Modifier.height(16.dp))
        // ── clear ─────────────────────────────────────────────────────────────────
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.chip))
                .clickable {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    confirmClear = true
                }
                .padding(horizontal = 4.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = Icons.Filled.Delete,
                contentDescription = null,
                tint = c.danger,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text("清空本地数据", style = Type.bodyStrong, color = c.danger)
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "删除已采集的账号与取件码，不影响手机上的拼多多 / 菜鸟",
                    style = Type.caption,
                    color = c.inkFaint,
                )
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = "取件码助手 ${BuildConfig.VERSION_NAME} · libxposed API 102",
            style = Type.caption,
            color = c.inkFaint,
            modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        )
    }

    if (confirmClear) {
        ConfirmDialog(
            title = "清空本地数据",
            message = "将删除已采集的账号、取件码与登录凭证，不影响手机上的拼多多 / 菜鸟，也无法恢复。",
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

@Composable
private fun RefreshButton(refreshing: Boolean, onClick: () -> Unit) {
    val c = Tokens.colors
    Box(
        modifier = Modifier
            .size(42.dp)
            .clip(CircleShape)
            .background(c.surface)
            .border(1.dp, c.hairline, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        // Only spin while a refresh is in flight (no idle frame loop).
        if (refreshing) {
            SpinningRefreshGlyph(tint = c.accent)
        } else {
            Icon(
                imageVector = Icons.Filled.Refresh,
                contentDescription = "刷新",
                tint = c.ink,
                modifier = Modifier.size(19.dp),
            )
        }
    }
}

@Composable
private fun SpinningRefreshGlyph(tint: Color) {
    val transition = rememberInfiniteTransition(label = "refreshSpin")
    val spin by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(900, easing = LinearEasing)),
        label = "spin",
    )
    Icon(
        imageVector = Icons.Filled.Refresh,
        contentDescription = "刷新",
        tint = tint,
        modifier = Modifier.size(19.dp).graphicsLayer { rotationZ = spin },
    )
}
