package com.crola.pickup.standalone.pdd

import android.content.Context
import android.os.Bundle
import android.util.Log
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.crola.pickup.store.CredentialRow
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.CircleIconButton
import com.crola.pickup.ui.components.ConfirmDialog
import com.crola.pickup.ui.components.Hairline
import com.crola.pickup.ui.standalone.MetaChip
import com.crola.pickup.ui.standalone.Notice
import com.crola.pickup.ui.standalone.RowAction
import com.crola.pickup.ui.standalone.SectionLabel
import com.crola.pickup.ui.standalone.StandaloneCard
import com.crola.pickup.ui.standalone.StandaloneField
import com.crola.pickup.ui.standalone.StandalonePage
import com.crola.pickup.ui.standalone.Tone
import com.crola.pickup.ui.theme.PickupIcons
import com.crola.pickup.ui.theme.PickupTheme
import com.crola.pickup.ui.theme.Radius
import com.crola.pickup.ui.theme.Space
import com.crola.pickup.ui.theme.Tokens
import com.crola.pickup.ui.theme.Type
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * PDD 直取 · 多账号入口（Compose，套用主 App 设计体系）。
 *
 * 账号/凭证来自 PickupDb.credentials("pdd")（Hook 侧自动采集）；也支持手动导入
 * pinUserFile JSON / access_token 与 H5 登录（统一登录入口）。
 * 逻辑全部委托给 PddStandalone / PddLogin，本文件只做界面与状态编排。
 */
class PddStandaloneActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = applicationContext
        val extras = PddExtras(
            importJson = intent?.getStringExtra("import_json"),
            accessToken = intent?.getStringExtra("access_token"),
            uid = intent?.getStringExtra("uid"),
            label = intent?.getStringExtra("label") ?: "",
            deleteUid = intent?.getStringExtra("delete_uid"),
            auto = intent?.getBooleanExtra("auto", false) == true,
        )
        setContent {
            PickupTheme {
                PddStandaloneScreen(
                    app = app,
                    extras = extras,
                    onBack = { finish() },
                )
            }
        }
    }
}

private data class PddExtras(
    val importJson: String?,
    val accessToken: String?,
    val uid: String?,
    val label: String,
    val deleteUid: String?,
    val auto: Boolean,
)

private const val LOG_TAG = "PddStandalone"

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PddStandaloneScreen(app: Context, extras: PddExtras, onBack: () -> Unit) {
    val c = Tokens.colors
    val context = LocalContext.current
    // With the keyboard open, Back should dismiss the IME, not finish the page.
    val imeVisible = WindowInsets.isImeVisible
    val keyboard = LocalSoftwareKeyboardController.current
    BackHandler(enabled = true) {
        if (imeVisible) {
            keyboard?.hide()
        } else {
            onBack()
        }
    }
    val scope = rememberCoroutineScope()

    var creds by remember { mutableStateOf<List<CredentialRow>>(emptyList()) }
    var statusLine by remember { mutableStateOf("正在读取已保存的拼多多凭证…") }
    var refreshBusy by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<PddStandalone.AccountFetch>>(emptyList()) }
    var resultsNote by remember { mutableStateOf("") }

    var importText by rememberSaveable { mutableStateOf("") }
    var uidText by rememberSaveable { mutableStateOf("") }
    var importMsg by remember { mutableStateOf("") }
    var importTone by remember { mutableStateOf(Tone.NEUTRAL) }

    var pendingDelete by remember { mutableStateOf<CredentialRow?>(null) }
    var h5Open by remember { mutableStateOf(false) }

    suspend fun reloadCreds() {
        val rows = withContext(Dispatchers.IO) {
            runCatching { PickupDb.get(app).credentials("pdd") }.getOrDefault(emptyList())
        }
        creds = rows
        statusLine = "已保存 ${rows.size} 个拼多多账号"
        Log.i(LOG_TAG, "credentials=${rows.size}")
    }

    fun startRefreshAll() {
        if (refreshBusy) return
        refreshBusy = true
        results = emptyList()
        resultsNote = "正在刷新全部账号（order_list_v4 → shipping/track）…"
        scope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { PddStandalone.fetchAndStoreAll(app) }.getOrDefault(emptyList())
            }
            for (r in list) {
                Log.i(
                    LOG_TAG,
                    "refresh uid=${r.uid} label=${r.label} orders=${r.orders} shipped=${r.shipped} " +
                        "parcels=${r.parcels} withCode=${r.withCode} error=${r.error}",
                )
            }
            refreshBusy = false
            results = list
            resultsNote = if (list.isEmpty()) "没有可刷新的账号" else "刷新完成：${list.size} 个账号"
            reloadCreds()
        }
    }

    fun doImport() {
        val input = importText.trim()
        if (input.isEmpty()) {
            importMsg = "请输入 pinUserFile JSON 或 access_token"
            importTone = Tone.DANGER
            return
        }
        val uid = uidText.trim()
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    if (input.startsWith("{")) {
                        PddStandalone.importPinUserJson(app, input)
                    } else {
                        PddStandalone.importToken(app, input, uid)
                    }
                }.getOrDefault(false)
            }
            importMsg = if (ok) "凭证已导入" else "导入失败：需要 access_token + uid"
            importTone = if (ok) Tone.SUCCESS else Tone.DANGER
            Log.i(LOG_TAG, "manual import ok=$ok")
            if (ok) {
                importText = ""
                uidText = ""
                reloadCreds()
            }
        }
    }

    LaunchedEffect(Unit) {
        // 自动化/调试入口：--es import_json '{"access_token":"...","uid":"..."}' 等
        extras.importJson?.takeIf { it.isNotBlank() }?.let { json ->
            val ok = withContext(Dispatchers.IO) {
                runCatching { PddStandalone.importPinUserJson(app, json) }.getOrDefault(false)
            }
            Log.i(LOG_TAG, "auto import json ok=$ok")
        }
        val tokenExtra = extras.accessToken
        val uidExtra = extras.uid
        if (!tokenExtra.isNullOrBlank() && !uidExtra.isNullOrBlank()) {
            val label = extras.label
            val ok = withContext(Dispatchers.IO) {
                runCatching { PddStandalone.importToken(app, tokenExtra, uidExtra, label) }.getOrDefault(false)
            }
            Log.i(LOG_TAG, "auto import token ok=$ok uid=$uidExtra")
        }
        extras.deleteUid?.takeIf { it.isNotBlank() }?.let { uid ->
            withContext(Dispatchers.IO) {
                runCatching { PickupDb.get(app).deleteCredential("pdd", uid) }
            }
            Log.i(LOG_TAG, "auto delete credential uid=$uid")
        }
        reloadCreds()
        if (extras.auto) startRefreshAll()
    }

    StandalonePage(
        title = "PDD 直取 · 多账号",
        subtitle = "已保存 ${creds.size} 个拼多多账号",
        onBack = onBack,
    ) {
        item(key = "status") {
            Notice(
                text = statusLine,
                tone = Tone.NEUTRAL,
                modifier = Modifier.padding(horizontal = Space.xl).padding(top = Space.xs),
            )
        }

        item(key = "accounts-head") {
            SectionLabel("已保存的拼多多账号", trailing = "${creds.size} 个")
        }
        item(key = "accounts-card") {
            StandaloneCard {
                if (creds.isEmpty()) {
                    Text(
                        text = "暂无凭证。请在拼多多 App 登录，或手动导入 pinUserFile JSON。",
                        style = Type.meta,
                        color = c.inkFaint,
                    )
                } else {
                    creds.forEachIndexed { index, row ->
                        if (index > 0) {
                            Spacer(Modifier.height(10.dp))
                            Hairline()
                            Spacer(Modifier.height(10.dp))
                        }
                        PddCredentialRow(row = row, onDelete = { pendingDelete = row })
                    }
                }
            }
        }
        item(key = "refresh") {
            ActionButton(
                label = if (refreshBusy) "正在刷新全部账号…" else "刷新全部账号",
                onClick = { startRefreshAll() },
                enabled = !refreshBusy,
                icon = Icons.Filled.Refresh,
                modifier = Modifier
                    .padding(horizontal = Space.xl)
                    .padding(top = 12.dp)
                    .fillMaxWidth(),
            )
        }
        if (results.isNotEmpty() || resultsNote.isNotEmpty()) {
            item(key = "results") {
                StandaloneCard(modifier = Modifier.padding(top = 12.dp), title = "刷新结果") {
                    if (resultsNote.isNotEmpty()) {
                        Text(
                            text = resultsNote,
                            style = Type.meta,
                            color = if (results.isEmpty() && !refreshBusy) c.danger else c.inkSoft,
                        )
                    }
                    results.forEachIndexed { index, r ->
                        if (index > 0 || resultsNote.isNotEmpty()) Spacer(Modifier.height(8.dp))
                        val label = r.label.ifEmpty { r.uid.take(8) }
                        Text(
                            text = "$label（${r.uid.takeLast(4)}）",
                            style = Type.bodyStrong,
                            color = c.ink,
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "订单 ${r.orders} · 已发货 ${r.shipped} · 物流 ${r.parcels} · 取件码 ${r.withCode}",
                            style = Type.meta,
                            color = c.inkSoft,
                        )
                        if (r.error.isNotEmpty()) {
                            Spacer(Modifier.height(4.dp))
                            Notice(text = "失败：${r.error}", tone = Tone.DANGER)
                        }
                    }
                }
            }
        }

        item(key = "h5-head") { SectionLabel("拼多多账号登录（H5）") }
        item(key = "h5-card") {
            StandaloneCard {
                Text(
                    text = "在 H5 页面完成登录，登录成功后自动保存账号凭证。",
                    style = Type.meta,
                    color = c.inkFaint,
                )
                Spacer(Modifier.height(10.dp))
                ActionButton(
                    label = "H5 登录",
                    onClick = { h5Open = true },
                    icon = PickupIcons.OpenExternal,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        item(key = "import-head") { SectionLabel("手动导入（无 PDD App 时兜底）") }
        item(key = "import-card") {
            StandaloneCard {
                StandaloneField(
                    value = importText,
                    onValueChange = { importText = it },
                    placeholder = "粘贴 pinUserFile JSON（含 access_token/uid），或只粘贴 access_token",
                    singleLine = false,
                    maxLines = 5,
                )
                Spacer(Modifier.height(10.dp))
                StandaloneField(
                    value = uidText,
                    onValueChange = { uidText = it },
                    placeholder = "只粘贴 token 时填 uid（JSON 导入可留空）",
                )
                Spacer(Modifier.height(10.dp))
                ActionButton(
                    label = "导入凭证",
                    onClick = { doImport() },
                    primary = false,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (importMsg.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Notice(text = importMsg, tone = importTone)
                }
            }
        }

    }

    pendingDelete?.let { row ->
        val label = row.label.ifEmpty { "未命名" }
        ConfirmDialog(
            title = "删除凭证",
            message = "删除「$label」（uid 尾号 ${row.uid.takeLast(4)}）的拼多多凭证？账号与包裹数据保留。",
            confirmLabel = "删除",
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching { PickupDb.get(app).deleteCredential("pdd", row.uid) }
                    }
                    Log.i(LOG_TAG, "delete credential uid=${row.uid}")
                    reloadCreds()
                }
            },
        )
    }

    if (h5Open) {
        Dialog(
            onDismissRequest = { h5Open = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            val web = remember { WebView(context) }
            var savedOnce by remember { mutableStateOf(false) }

            fun handleSession(s: PddStandalone.Session?) {
                if (s == null || savedOnce) return
                savedOnce = true
                scope.launch {
                    h5Open = false
                    val saved = withContext(Dispatchers.IO) {
                        runCatching { PddStandalone.saveH5Session(app, s) }.getOrDefault(false)
                    }
                    statusLine = if (saved) {
                        "H5 已登录：已保存账号（尾号 ${s.uid.takeLast(4)}），正在同步包裹…"
                    } else {
                        "H5 登录成功但未能写入凭证"
                    }
                    Log.i(LOG_TAG, "h5 login saved=$saved uidTail=${s.uid.takeLast(4)} tokenLen=${s.accessToken.length}")
                    reloadCreds()
                    if (saved) startRefreshAll()
                }
            }

            // Poll cookies every 1s while dialog is open so SPA / post-captcha XHR logins
            // that do not trigger onPageFinished are captured immediately.
            LaunchedEffect(web) {
                while (h5Open && !savedOnce) {
                    delay(1000L)
                    val s = runCatching { PddStandalone.readH5Session() }.getOrNull()
                    if (s != null) {
                        handleSession(s)
                        break
                    }
                }
            }

            DisposableEffect(web) {
                PddStandalone.setupH5Login(web) { s -> handleSession(s) }
                onDispose {
                    runCatching {
                        web.loadUrl("about:blank")
                        web.destroy()
                    }
                }
            }
            val sheetShape = RoundedCornerShape(Radius.sheet)
            val webShape = RoundedCornerShape(Radius.plate)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.88f)
                    .padding(horizontal = 14.dp, vertical = 18.dp)
                    .clip(sheetShape)
                    .background(c.surface)
                    .border(1.dp, c.hairline, sheetShape)
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("拼多多 H5 登录", style = Type.title, color = c.ink)
                        Text("通过验证或登录成功后自动保存并同步", style = Type.caption, color = c.inkFaint)
                    }
                    RowAction(
                        label = "刷新",
                        color = c.inkSoft,
                        onClick = { web.reload() },
                    )
                    Spacer(Modifier.width(6.dp))
                    RowAction(
                        label = "检测登录",
                        color = c.accent,
                        onClick = {
                            val s = runCatching { PddStandalone.readH5Session() }.getOrNull()
                            if (s != null) {
                                handleSession(s)
                            } else {
                                web.loadUrl(PddStandalone.H5_PERSONAL_URL)
                            }
                        },
                    )
                    Spacer(Modifier.width(6.dp))
                    CircleIconButton(
                        icon = PickupIcons.Close,
                        contentDescription = "关闭",
                        onClick = { h5Open = false },
                    )
                }
                Spacer(Modifier.height(10.dp))
                AndroidView(
                    factory = { web },
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(webShape)
                        .border(1.dp, c.hairline, webShape),
                )
            }
        }
    }
}

@Composable
private fun PddCredentialRow(row: CredentialRow, onDelete: () -> Unit) {
    val c = Tokens.colors
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = row.label.ifEmpty { "未命名" },
                    style = Type.bodyStrong,
                    color = c.ink,
                    maxLines = 1,
                )
                Spacer(Modifier.width(6.dp))
                MetaChip(
                    text = row.kind.ifEmpty { "未知来源" },
                    color = c.inkSoft,
                    container = c.surfaceAlt,
                )
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = buildString {
                    append("uid 尾号 ").append(row.uid.takeLast(4))
                    append(" · ")
                    append(if (row.token.isEmpty()) "无 token" else "token ${row.token.length} 位")
                    append(" · ")
                    append(fmt.format(Date(row.updatedAt)))
                },
                style = Type.caption,
                color = c.inkFaint,
            )
        }
        Spacer(Modifier.width(8.dp))
        RowAction(label = "删除凭证", color = c.danger, onClick = onDelete)
    }
}
