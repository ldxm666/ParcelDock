package com.crola.pickup.ui.detail

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.crola.pickup.service.TaobaoParcels
import com.crola.pickup.core.ImportPolicy
import com.crola.pickup.service.ParcelImport
import com.crola.pickup.core.StationMatch
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.service.AutoFetch
import com.crola.pickup.store.PickupDb
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.ui.components.CoverImages
import com.crola.pickup.ui.components.ParcelCover
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ParcelExtras(parcel: Parcel, onChanged: suspend () -> Unit) {
    val colors = Tokens.colors
    val shape = RoundedCornerShape(Radius.card)
    var editing by rememberSaveable(parcel.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().background(colors.surface, shape).border(1.dp, colors.hairline, shape)
        .padding(horizontal = 14.dp, vertical = 12.dp)) {
        if (editing) {
            AppearanceEditor(parcel, onClose = { editing = false }, onChanged = onChanged)
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            ParcelCover(parcel, Modifier.size(84.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                if (parcel.note.isNotEmpty()) {
                    Text(parcel.note, style = Type.bodyStrong, color = colors.accent)
                    Spacer(Modifier.height(5.dp))
                }
                if (parcel.purchase.items.isEmpty()) {
                    Text("暂无商品信息", style = Type.body, color = colors.inkSoft)
                }
                parcel.purchase.items.forEachIndexed { index, goods ->
                    if (index > 0) Spacer(Modifier.height(8.dp))
                    Text(goods.name.ifEmpty { "商品 ${index + 1}" }, style = Type.bodyStrong, color = colors.ink)
                    val spec = listOfNotNull(goods.spec.takeIf { it.isNotEmpty() },
                        goods.quantity.takeIf { it > 0 }?.let { "× $it" }).joinToString("   ")
                    if (spec.isNotEmpty()) Text(spec, style = Type.meta, color = colors.inkSoft)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val caption = when {
                parcel.coverId.isNotEmpty() -> "自定义封面"
                parcel.purchase.cover.isNotEmpty() -> "平台封面"
                else -> "可从相册选择图片"
            }
            Text(caption, maxLines = 1, overflow = TextOverflow.Ellipsis, style = Type.caption, color = colors.inkSoft,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { editing = true }) { Text("编辑备注和封面") }
        }
    }
}

@Composable
private fun AppearanceEditor(parcel: Parcel, onClose: () -> Unit, onChanged: suspend () -> Unit) {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var note by rememberSaveable(parcel.key) { mutableStateOf(parcel.note) }
    var image by remember(parcel.key) { mutableStateOf<ByteArray?>(null) }
    var reset by rememberSaveable(parcel.key) { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                val bytes = withContext(Dispatchers.IO) { runCatching { CoverImages.import(context, uri) }.getOrNull() }
                if (bytes == null) {
                    error = "无法读取这张图片，请重新选择"
                } else {
                    image = bytes
                    reset = false
                    error = ""
                }
                busy = false
            }
        }
    }
    androidx.activity.compose.BackHandler { if (!busy) onClose() }
    Text("备注和封面", style = Type.bodyStrong, color = Tokens.colors.ink)
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        ParcelCover(if (reset) parcel.copy(coverId = "") else parcel, Modifier.size(88.dp), image)
        Spacer(Modifier.width(10.dp))
        Column {
            TextButton(onClick = {
                runCatching { picker.launch("image/*") }.onFailure { error = "无法打开图片选择器" }
            }, enabled = !busy) { Text("从相册选择") }
            TextButton(onClick = { image = null; reset = true; error = "" },
                enabled = !busy && (image != null || parcel.coverId.isNotBlank() && !reset)) {
                Text(if (parcel.purchase.cover.isNotEmpty()) "恢复平台封面" else "恢复默认封面")
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(value = note, onValueChange = { note = it.take(160) },
        label = { Text("快递备注") }, placeholder = { Text("例如，送给家人的礼物") },
        supportingText = { Text("${note.length} / 160") },
        modifier = Modifier.fillMaxWidth(), maxLines = 4, minLines = 2)
    if (error.isNotEmpty()) Text(error, style = Type.meta, color = Tokens.colors.danger)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = !busy, onClick = onClose) { Text("取消") }
        Spacer(Modifier.width(10.dp))
        Button(enabled = !busy, onClick = {
            busy = true
            scope.launch {
                val saved = withContext(Dispatchers.IO) {
                    runCatching { PickupDb.get(context).saveAppearance(parcel.key, note, image, reset) }.getOrDefault(false)
                }
                busy = false
                if (saved) {
                    onChanged()
                    onClose()
                } else error = "未能保存，请确认包裹仍在列表中"
            }
        }) { Text(if (busy) "处理中…" else "保存") }
    }
}

@Composable
internal fun StationLookup(parcel: Parcel, onChanged: suspend () -> Unit) {
    val now = System.currentTimeMillis()
    val check = parcel.pickupCode.isNotEmpty()
    if (check) {
        if (!StationMatch.canVerify(parcel, now)) return
    } else if (!StationMatch.canQuery(parcel, now)) return
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    var busy by remember(parcel.key) { mutableStateOf(false) }
    var message by remember(parcel.key, check) { mutableStateOf("") }
    var noticeCode by remember(parcel.key, check) { mutableStateOf("") }
    val client = remember(context) { context.packageManager.getLaunchIntentForPackage(Apps.PKG_CAINIAO) }
    val taobao = remember(context) { context.packageManager.getLaunchIntentForPackage(Apps.PKG_TAOBAO) }
    val search = if (!check && taobao != null) TaobaoParcels.search(parcel, now) else null
    var returnFromTaobao by rememberSaveable(parcel.key, parcel.trackingNo) { mutableStateOf(false) }
    var showManualSearch by remember(parcel.key) { mutableStateOf(false) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, parcel.key, parcel.trackingNo, check) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME && returnFromTaobao && !check) {
                returnFromTaobao = false
                busy = true
                scope.launch {
                    message = withContext(Dispatchers.IO) {
                        runCatching { AutoFetch.lookupStationCode(app, parcel.key, parcel.trackingNo) }
                            .getOrDefault("未能核对取件码，请重试")
                    }
                    busy = false
                    onChanged()
                }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(parcel.key, check) {
        if (!check && StationMatch.needsCode(parcel, now)) AutoFetch.requestStationSync(app)
    }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
            busy = true
            scope.launch {
                message = withContext(Dispatchers.IO) {
                    runCatching {
                        if (check) AutoFetch.verifyStationCode(app, parcel)
                        else AutoFetch.lookupStationCode(app, parcel.key)
                    }.getOrDefault("查询失败，请稍后重试")
                }
                busy = false
                onChanged()
            }
        }) { Text(if (busy) "正在查询菜鸟…" else if (check) "用内置账号核对取件码" else "用菜鸟查取件码") }
        if (search != null && taobao != null) {
            OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                showManualSearch = true
                returnFromTaobao = true
                runCatching { context.startActivity(search) }.onFailure {
                    returnFromTaobao = false
                    message = "此版本无法直达，请复制单号后在淘宝搜「菜鸟包裹」"
                }
            }) { Text("在淘宝「菜鸟包裹」查件") }
            Text("将单号带到淘宝。查询后如需加入，请在淘宝内确认，返回助手会用内置账号核对。", style = Type.caption, color = Tokens.colors.inkSoft)
            if (showManualSearch) TextButton(enabled = !busy, onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("运单号", ParcelFields.tracking(parcel.trackingNo)))
                returnFromTaobao = true
                runCatching { context.startActivity(taobao) }.onFailure {
                    returnFromTaobao = false
                    message = "无法打开淘宝"
                }
            }) { Text("复制单号并打开淘宝") }
        }
        if (!check && client != null && ImportPolicy.eligible(parcel, now)) {
            OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    message = ParcelImport.start(context, parcel)
                    busy = false
                }
            }) { Text("加入菜鸟并查码") }
            Text("将此运单保存到菜鸟客户端当前登录的账号。", style = Type.caption, color = Tokens.colors.inkSoft)
        }
        if (!check) {
            TextButton(enabled = !busy, onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val notice = runCatching { clipboard.primaryClip?.getItemAt(0)?.text?.toString() }.getOrNull()
                noticeCode = ParcelFields.noticeCode(notice.orEmpty(), parcel.trackingNo)
                if (noticeCode.isEmpty()) message = "未识别到唯一取件码，请复制本件取件通知或取件码"
            }) { Text("粘贴取件通知") }
        }
        if (noticeCode.isNotEmpty()) {
            AlertDialog(
                onDismissRequest = { noticeCode = "" },
                title = { Text("确认取件码") },
                text = { Text("将「$noticeCode」添加到尾号 ${parcel.trackingNo.takeLast(4)} 的包裹。只保存取件码。") },
                dismissButton = { TextButton(onClick = { noticeCode = "" }) { Text("取消") } },
                confirmButton = {
                    TextButton(onClick = {
                        val code = noticeCode
                        noticeCode = ""
                        busy = true
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) {
                                runCatching {
                                    PickupDb.get(app).confirmNotice(parcel.key, parcel.trackingNo, code)
                                }.getOrDefault(false)
                            }
                            if (ok) IngestHandler.notifyDataChanged(app)
                            else message = "包裹状态已变化，请刷新后再试"
                            busy = false
                            onChanged()
                        }
                    }) { Text("确认添加") }
                },
            )
        }
        if (message.isNotEmpty()) {
            Text(message, color = Tokens.colors.inkSoft, style = Type.meta)
            if ("登录" in message || "绑定" in message || "验证" in message) {
                TextButton(onClick = {
                    context.startActivity(android.content.Intent(context, com.crola.pickup.standalone.StandaloneActivity::class.java))
                }) { Text("在模块内登录菜鸟 / 淘宝") }
            }
            if (!check && client != null) TextButton(onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("运单号", parcel.trackingNo))
                runCatching { context.startActivity(client) }.onFailure { message = "无法打开菜鸟" }
            }) { Text("复制运单号并打开菜鸟") }
        }
    }
}
