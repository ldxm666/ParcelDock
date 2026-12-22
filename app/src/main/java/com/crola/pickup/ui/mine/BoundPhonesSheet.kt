package com.crola.pickup.ui.mine

import android.widget.Toast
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.crola.pickup.service.AutoFetch
import com.crola.pickup.standalone.cainiao.CainiaoMtopBridge
import com.crola.pickup.standalone.pdd.PddStandalone
import com.crola.pickup.ui.OutboundChannel
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.ConfirmDialog
import com.crola.pickup.ui.components.TinyTag
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SheetCardShape = RoundedCornerShape(Radius.card)
private val PillShape = RoundedCornerShape(Radius.full)
private val InputShape = RoundedCornerShape(12.dp)
private val ActionPillShape = RoundedCornerShape(9.dp)

/**
 * Bound pickup phone manager supporting both 拼多多 (/api/apoc/... & /api/francis/...)
 * and 菜鸟 (in-app MTOP broker). Lets the user view bound numbers, add/edit remarks,
 * set default, unbind, or bind a new family/secondary phone via SMS verification.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoundPhonesSheet(
    onDismiss: () -> Unit,
    onSynced: () -> Unit,
) {
    val c = Tokens.colors
    val context = LocalContext.current
    val appCtx = context.applicationContext
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    var channel by remember { mutableStateOf(OutboundChannel.PDD) }
    var loading by remember { mutableStateOf(true) }
    var errorMsg by remember { mutableStateOf("") }
    var pddList by remember { mutableStateOf<List<PddStandalone.BoundMobile>>(emptyList()) }
    var cnList by remember { mutableStateOf<List<CainiaoMtopBridge.CainiaoBoundMobile>>(emptyList()) }
    var cnHint by remember { mutableStateOf("") }

    var showBindDialog by remember { mutableStateOf(false) }
    var editingAlias by remember { mutableStateOf<PddStandalone.BoundMobile?>(null) }
    var confirmUnbindPdd by remember { mutableStateOf<PddStandalone.BoundMobile?>(null) }
    var confirmUnbindCn by remember { mutableStateOf<CainiaoMtopBridge.CainiaoBoundMobile?>(null) }

    fun toast(msg: String) = Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()

    fun reload(ch: OutboundChannel = channel) {
        scope.launch {
            loading = true
            errorMsg = ""
            when (ch) {
                OutboundChannel.PDD -> {
                    val res = withContext(Dispatchers.IO) { PddStandalone.fetchBoundMobiles(appCtx) }
                    if (res.ok) {
                        pddList = res.list
                    } else {
                        errorMsg = res.error
                    }
                }

                OutboundChannel.CAINIAO -> {
                    val res = withContext(Dispatchers.IO) { CainiaoMtopBridge.fetchBoundMobiles(appCtx) }
                    cnList = res.list
                    cnHint = res.hint
                    if (!res.ok && res.list.isEmpty()) {
                        errorMsg = "暂无已记录的菜鸟绑定号，请先在菜鸟登录"
                    }
                }
            }
            loading = false
        }
    }

    LaunchedEffect(channel) { reload(channel) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = c.paper,
        dragHandle = null,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.xl)
                .padding(top = 18.dp, bottom = 26.dp)
                .verticalScroll(rememberScrollState()),
        ) {
            // Header
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("绑定手机号取件", style = Type.title, color = c.ink)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = "绑定本人或亲友手机号，自动同步驿站取件包裹",
                        style = Type.caption,
                        color = c.inkFaint,
                    )
                }
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(1.dp, c.hairline, CircleShape)
                        .clickable { reload() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Refresh, "刷新", tint = c.inkSoft, modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .background(c.surface)
                        .border(1.dp, c.hairline, CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.Close, "关闭", tint = c.inkSoft, modifier = Modifier.size(16.dp))
                }
            }

            Spacer(Modifier.height(14.dp))

            // Channel switcher: 拼多多 ⇄ 菜鸟
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(PillShape)
                    .background(c.surfaceAlt)
                    .padding(3.dp),
            ) {
                ChannelTab(
                    label = "拼多多 (${pddList.size}/8)",
                    dotColor = c.pdd,
                    selected = channel == OutboundChannel.PDD,
                    modifier = Modifier.weight(1f),
                    onClick = { channel = OutboundChannel.PDD },
                )
                ChannelTab(
                    label = "菜鸟 (${cnList.size})",
                    dotColor = c.cainiao,
                    selected = channel == OutboundChannel.CAINIAO,
                    modifier = Modifier.weight(1f),
                    onClick = { channel = OutboundChannel.CAINIAO },
                )
            }

            Spacer(Modifier.height(14.dp))

            // List card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(SheetCardShape)
                    .background(c.surface)
                    .border(1.dp, c.hairline, SheetCardShape),
            ) {
                if (loading) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 26.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(strokeWidth = 2.dp, color = c.ink, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text("正在同步已绑定手机号…", style = Type.meta, color = c.inkSoft)
                    }
                } else if (errorMsg.isNotEmpty()) {
                    Text(
                        text = errorMsg,
                        style = Type.meta,
                        color = c.inkSoft,
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                    )
                } else when (channel) {
                    OutboundChannel.PDD -> {
                        if (pddList.isEmpty()) {
                            Text(
                                text = "暂未绑定取件手机号，点击下方按钮绑定后即可查取包裹",
                                style = Type.meta,
                                color = c.inkSoft,
                                modifier = Modifier.fillMaxWidth().padding(18.dp),
                            )
                        } else {
                            pddList.forEachIndexed { idx, item ->
                                if (idx > 0) SheetDivider()
                                PddBoundRow(
                                    item = item,
                                    onEditAlias = { editingAlias = item },
                                    onSetCommon = {
                                        scope.launch {
                                            val r = withContext(Dispatchers.IO) {
                                                PddStandalone.setCommonUsedMobile(appCtx, item.mobileId, item.mobileIdScene)
                                            }
                                            toast(r.message)
                                            if (r.ok) reload(OutboundChannel.PDD)
                                        }
                                    },
                                    onUnbind = { confirmUnbindPdd = item },
                                )
                            }
                        }
                    }

                    OutboundChannel.CAINIAO -> {
                        if (cnList.isEmpty()) {
                            Text(
                                text = "暂未检测到菜鸟绑定手机号",
                                style = Type.meta,
                                color = c.inkSoft,
                                modifier = Modifier.fillMaxWidth().padding(18.dp),
                            )
                        } else {
                            cnList.forEachIndexed { idx, item ->
                                if (idx > 0) SheetDivider()
                                CainiaoBoundRow(
                                    item = item,
                                    onUnbind = if (item.removable) ({ confirmUnbindCn = item }) else null,
                                )
                            }
                        }
                        if (cnHint.isNotEmpty()) {
                            SheetDivider()
                            Text(
                                text = cnHint,
                                style = Type.caption,
                                color = c.inkFaint,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ActionButton(
                    label = "绑定新手机号",
                    onClick = { showBindDialog = true },
                    primary = true,
                    modifier = Modifier.weight(1f).height(46.dp),
                )
                ActionButton(
                    label = "同步包裹",
                    onClick = {
                        AutoFetch.runAsync(appCtx)
                        onSynced()
                        toast("正在按绑定手机号同步包裹…")
                    },
                    primary = false,
                    modifier = Modifier.height(46.dp),
                )
            }
        }
    }

    if (showBindDialog) {
        BindNewPhoneDialog(
            channel = channel,
            onDismiss = { showBindDialog = false },
            onBound = {
                showBindDialog = false
                reload(channel)
                AutoFetch.runAsync(appCtx)
                onSynced()
            },
        )
    }

    editingAlias?.let { item ->
        EditAliasDialog(
            currentAlias = item.alias,
            maskedPhone = item.maskedPhone,
            onDismiss = { editingAlias = null },
            onSave = { newAlias ->
                editingAlias = null
                scope.launch {
                    val r = withContext(Dispatchers.IO) {
                        PddStandalone.updateBoundMobileAlias(appCtx, item.mobileId, item.mobileIdScene, newAlias)
                    }
                    toast(r.message)
                    if (r.ok) reload(OutboundChannel.PDD)
                }
            },
        )
    }

    confirmUnbindPdd?.let { item ->
        ConfirmDialog(
            title = "解绑手机号",
            message = "解绑「${item.maskedPhone}」后，将不再通过拼多多自动同步该号码的驿站取件包裹。",
            confirmLabel = "解绑",
            onDismiss = { confirmUnbindPdd = null },
            onConfirm = {
                confirmUnbindPdd = null
                scope.launch {
                    val r = withContext(Dispatchers.IO) {
                        PddStandalone.unbindMobile(appCtx, item.mobileId, item.mobileIdScene)
                    }
                    toast(r.message)
                    if (r.ok) reload(OutboundChannel.PDD)
                }
            },
        )
    }

    confirmUnbindCn?.let { item ->
        ConfirmDialog(
            title = "解绑手机号",
            message = "从菜鸟解绑「${item.maskedPhone}」？",
            confirmLabel = "解绑",
            onDismiss = { confirmUnbindCn = null },
            onConfirm = {
                confirmUnbindCn = null
                scope.launch {
                    val (ok, msg) = withContext(Dispatchers.IO) {
                        CainiaoMtopBridge.deleteBoundMobile(appCtx, item.id)
                    }
                    toast(msg)
                    if (ok) reload(OutboundChannel.CAINIAO)
                }
            },
        )
    }
}

@Composable
private fun ChannelTab(
    label: String,
    dotColor: Color,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = Tokens.colors
    Row(
        modifier = modifier
            .height(34.dp)
            .clip(PillShape)
            .background(if (selected) c.ink else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        Spacer(Modifier.width(6.dp))
        Text(
            text = label,
            style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
            color = if (selected) c.paper else c.inkSoft,
            maxLines = 1,
        )
    }
}

@Composable
private fun PddBoundRow(
    item: PddStandalone.BoundMobile,
    onEditAlias: () -> Unit,
    onSetCommon: () -> Unit,
    onUnbind: () -> Unit,
) {
    val c = Tokens.colors
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatSpacedPhone(item.maskedPhone),
                style = Type.mono.copy(fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                color = c.ink,
                modifier = Modifier.weight(1f),
            )
            if (item.commonlyUsed) {
                TinyTag("常用", c.accent, c.accentSoft)
            }
            if (item.alias.isNotEmpty()) {
                Spacer(Modifier.width(6.dp))
                TinyTag(item.alias, c.inkSoft, c.surfaceAlt)
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SmallChipAction("备注", onClick = onEditAlias)
            if (!item.commonlyUsed) {
                SmallChipAction("设为常用", onClick = onSetCommon)
            }
            SmallChipAction("解绑", danger = true, onClick = onUnbind)
        }
    }
}

@Composable
private fun CainiaoBoundRow(
    item: CainiaoMtopBridge.CainiaoBoundMobile,
    onUnbind: (() -> Unit)?,
) {
    val c = Tokens.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = formatSpacedPhone(item.maskedPhone),
                style = Type.mono.copy(fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold),
                color = c.ink,
            )
            if (item.alias.isNotEmpty()) {
                Spacer(Modifier.height(2.dp))
                Text(item.alias, style = Type.caption, color = c.inkFaint, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (item.isPrimary) {
            TinyTag("主号", c.cainiao, c.surfaceAlt)
        }
        if (onUnbind != null) {
            Spacer(Modifier.width(8.dp))
            SmallChipAction("解绑", danger = true, onClick = onUnbind)
        }
    }
}

@Composable
private fun SmallChipAction(
    label: String,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val c = Tokens.colors
    Text(
        text = label,
        style = Type.caption.copy(fontWeight = FontWeight.Medium),
        color = if (danger) c.danger else c.inkSoft,
        modifier = Modifier
            .clip(ActionPillShape)
            .background(if (danger) c.dangerSoft.copy(alpha = 0.6f) else c.surfaceAlt)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
    )
}

@Composable
private fun BindNewPhoneDialog(
    channel: OutboundChannel,
    onDismiss: () -> Unit,
    onBound: () -> Unit,
) {
    val c = Tokens.colors
    val context = LocalContext.current
    val appCtx = context.applicationContext
    val scope = rememberCoroutineScope()

    var phone by remember { mutableStateOf("") }
    var smsCode by remember { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
    var pendingMobileId by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var countdown by remember { mutableIntStateOf(0) }
    var statusTip by remember { mutableStateOf("") }

    LaunchedEffect(countdown) {
        if (countdown > 0) {
            delay(1000)
            countdown -= 1
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.hero))
                .background(c.surface)
                .border(1.dp, c.hairline, RoundedCornerShape(Radius.hero))
                .padding(20.dp),
        ) {
            Text(
                text = if (channel == OutboundChannel.PDD) "拼多多绑定新手机号" else "菜鸟绑定新手机号",
                style = Type.title,
                color = c.ink,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "输入本人或亲友手机号并完成短信验证",
                style = Type.caption,
                color = c.inkFaint,
            )
            Spacer(Modifier.height(14.dp))

            SimpleInput(
                value = phone,
                onValueChange = { phone = it.filter(Char::isDigit).take(11) },
                placeholder = "11 位手机号",
                keyboardType = KeyboardType.Phone,
            )
            Spacer(Modifier.height(10.dp))

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SimpleInput(
                    value = smsCode,
                    onValueChange = { smsCode = it.filter(Char::isDigit).take(6) },
                    placeholder = "短信验证码",
                    keyboardType = KeyboardType.Number,
                    modifier = Modifier.weight(1f),
                )
                val canSend = phone.length == 11 && countdown == 0 && !sending
                Box(
                    modifier = Modifier
                        .height(44.dp)
                        .clip(InputShape)
                        .background(if (canSend) c.ink else c.surfaceAlt)
                        .clickable(enabled = canSend) {
                            sending = true
                            statusTip = ""
                            scope.launch {
                                when (channel) {
                                    OutboundChannel.PDD -> {
                                        val r = withContext(Dispatchers.IO) { PddStandalone.sendBindMobileSms(appCtx, phone) }
                                        if (r.ok) {
                                            pendingMobileId = r.mobileId
                                            countdown = 60
                                            statusTip = "验证码已发送，请注意查收"
                                        } else {
                                            statusTip = r.error
                                        }
                                    }

                                    OutboundChannel.CAINIAO -> {
                                        val (ok, msg) = withContext(Dispatchers.IO) { CainiaoMtopBridge.sendBindMobileSms(appCtx, phone) }
                                        if (ok) countdown = 60
                                        statusTip = msg
                                    }
                                }
                                sending = false
                            }
                        }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = when {
                            sending -> "发送中…"
                            countdown > 0 -> "${countdown}s"
                            else -> "获取验证码"
                        },
                        style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
                        color = if (canSend) c.paper else c.inkFaint,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))

            SimpleInput(
                value = alias,
                onValueChange = { alias = it.take(5) },
                placeholder = "备注（选填，最多 5 字，如：副卡/家人）",
                keyboardType = KeyboardType.Text,
            )

            if (statusTip.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(statusTip, style = Type.caption, color = c.inkSoft)
            }

            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton("取消", onClick = onDismiss, primary = false, modifier = Modifier.weight(1f).height(44.dp))
                ActionButton(
                    label = if (submitting) "绑定中…" else "确认绑定",
                    onClick = {
                        if (submitting) return@ActionButton
                        submitting = true
                        statusTip = ""
                        scope.launch {
                            val (ok, msg) = withContext(Dispatchers.IO) {
                                when (channel) {
                                    OutboundChannel.PDD -> {
                                        val r = PddStandalone.verifyAndBindMobile(appCtx, pendingMobileId, smsCode, alias)
                                        r.ok to r.message
                                    }

                                    OutboundChannel.CAINIAO -> {
                                        CainiaoMtopBridge.addBoundMobile(appCtx, phone, smsCode, alias)
                                    }
                                }
                            }
                            submitting = false
                            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                            if (ok) onBound() else statusTip = msg
                        }
                    },
                    primary = true,
                    modifier = Modifier.weight(1f).height(44.dp),
                )
            }
        }
    }
}

@Composable
private fun EditAliasDialog(
    currentAlias: String,
    maskedPhone: String,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    val c = Tokens.colors
    var text by remember(currentAlias) { mutableStateOf(currentAlias) }
    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radius.hero))
                .background(c.surface)
                .border(1.dp, c.hairline, RoundedCornerShape(Radius.hero))
                .padding(20.dp),
        ) {
            Text("修改备注", style = Type.title, color = c.ink)
            Spacer(Modifier.height(4.dp))
            Text(maskedPhone, style = Type.monoSmall, color = c.inkFaint)
            Spacer(Modifier.height(12.dp))
            SimpleInput(
                value = text,
                onValueChange = { text = it.take(5) },
                placeholder = "最多 5 个字，如：本人/家人",
                keyboardType = KeyboardType.Text,
            )
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ActionButton("取消", onClick = onDismiss, primary = false, modifier = Modifier.weight(1f).height(44.dp))
                ActionButton("保存", onClick = { onSave(text) }, primary = true, modifier = Modifier.weight(1f).height(44.dp))
            }
        }
    }
}

@Composable
private fun SimpleInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    keyboardType: KeyboardType,
    modifier: Modifier = Modifier,
) {
    val c = Tokens.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clip(InputShape)
            .background(c.surfaceAlt.copy(alpha = 0.7f))
            .border(1.dp, c.hairline, InputShape)
            .padding(horizontal = 12.dp, vertical = 11.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(placeholder, style = Type.meta, color = c.inkFaint)
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = Type.bodyStrong.copy(color = c.ink),
            cursorBrush = SolidColor(c.ink),
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun SheetDivider() {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .height(1.dp)
            .background(Tokens.colors.hairline),
    )
}

private fun formatSpacedPhone(phone: String): String {
    val clean = phone.replace(" ", "")
    return if (clean.length == 11) {
        "${clean.substring(0, 3)} ${clean.substring(3, 7)} ${clean.substring(7)}"
    } else {
        phone
    }
}
