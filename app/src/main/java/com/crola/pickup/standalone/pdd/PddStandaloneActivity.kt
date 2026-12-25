package com.crola.pickup.standalone.pdd

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.Toast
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
import androidx.compose.foundation.layout.widthIn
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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.crola.pickup.standalone.WebProfiles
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
    val isTablet = LocalConfiguration.current.smallestScreenWidthDp >= 600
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
    val lifecycleOwner = LocalLifecycleOwner.current

    var creds by remember { mutableStateOf<List<CredentialRow>>(emptyList()) }
    var hookEnv by remember { mutableStateOf(PddStandalone.HookEnvStatus(false, false, false, false, 0)) }
    var statusLine by remember { mutableStateOf("正在读取拼多多 Hook 状态与已保存凭证…") }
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
        val (rows, env) = withContext(Dispatchers.IO) {
            val r = runCatching { PickupDb.get(app).credentials("pdd") }.getOrDefault(emptyList())
                .sortedBy { PddStandalone.kindPriority(it.kind) }
            val e = runCatching { PddStandalone.hookEnvStatus(app) }
                .getOrDefault(PddStandalone.HookEnvStatus(false, false, false, false, 0))
            r to e
        }
        creds = rows
        hookEnv = env
        statusLine = when {
            env.hasHookToken -> "Hook 已就绪（同会话不顶号）· 已保存 ${rows.size} 个拼多多账号"
            rows.isNotEmpty() -> "已保存 ${rows.size} 个拼多多账号（建议通过拼多多 App Hook 同步）"
            else -> "请在 LSPosed 勾选拼多多并打开拼多多 App，自动同步快递与取件码"
        }
        Log.i(LOG_TAG, "credentials=${rows.size} hookToken=${env.hasHookToken}")
    }

    fun startRefreshAll(onlyUid: String? = null) {
        if (refreshBusy) return
        refreshBusy = true
        results = emptyList()
        resultsNote = if (onlyUid != null) "正在同步刚登录的账号…" else "正在同步已保存账号的包裹…"
        scope.launch {
            try {
                val attempt = withContext(Dispatchers.IO) {
                    runCatching { PddStandalone.fetchAndStoreAll(app, onlyUid) }
                }
                val list = attempt.getOrDefault(emptyList())
                results = list
                reloadCreds()
                resultsNote = when {
                    attempt.isFailure -> "同步失败，请稍后重试"
                    list.isEmpty() -> "未找到可同步的账号"
                    list.all { it.error.isNotEmpty() && it.parcels == 0 } -> "同步未完成，请检查登录状态"
                    list.any { it.error.isNotEmpty() } -> "部分同步成功，共 ${list.sumOf { it.parcels }} 个包裹"
                    else -> "同步完成，共 ${list.sumOf { it.parcels }} 个包裹，${list.sumOf { it.withCode }} 个取件码"
                }
                statusLine = resultsNote
            } finally {
                refreshBusy = false
            }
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
                runCatching { PddStandalone.clearH5Session(app) }
            }
            Log.i(LOG_TAG, "auto delete credential uid=$uid")
        }
        reloadCreds()
        if (extras.auto) startRefreshAll()
    }

    // Reload hook status & auto-sync whenever the user returns from PDD App.
    DisposableEffect(lifecycleOwner) {
        var skippedInitialResume = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (!skippedInitialResume) {
                    skippedInitialResume = true
                } else {
                    scope.launch {
                        val hadToken = hookEnv.hasHookToken
                        reloadCreds()
                        if (!hadToken && hookEnv.hasHookToken && !refreshBusy) {
                            startRefreshAll()
                        }
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    StandalonePage(
        title = "拼多多 · Hook 优先同步",
        subtitle = if (hookEnv.hasHookToken) "Hook 会话已接管 · 不顶号" else "已保存 ${creds.size} 个拼多多账号",
        onBack = onBack,
    ) {
        item(key = "status") {
            Notice(
                text = statusLine,
                tone = if (hookEnv.hasHookToken) Tone.SUCCESS else Tone.NEUTRAL,
                modifier = Modifier.padding(horizontal = Space.xl).padding(top = Space.xs),
            )
        }

        item(key = "hook-head") {
            SectionLabel("Hook 自动同步（推荐 · 同会话不顶号）")
        }
        item(key = "hook-card") {
            StandaloneCard {
                Text(
                    text = "因拼多多限制多设备登录，模块优先通过 LSPosed Hook 直接复用本机拼多多 App 会话，自动同步包裹、物流、取件码与出库码，不会顶掉手机 App 登录。",
                    style = Type.meta,
                    color = c.inkSoft,
                )
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    MetaChip(
                        text = if (hookEnv.hasHookToken) "App Token 已同步" else "等待 App Token",
                        color = if (hookEnv.hasHookToken) c.success else c.inkSoft,
                        container = if (hookEnv.hasHookToken) c.successSoft else c.surfaceAlt,
                    )
                    Spacer(Modifier.width(6.dp))
                    MetaChip(
                        text = if (hookEnv.hasHeaders && hookEnv.hasEtag) "请求环境已采集" else "待打开拼多多",
                        color = if (hookEnv.hasHeaders && hookEnv.hasEtag) c.success else c.inkSoft,
                        container = if (hookEnv.hasHeaders && hookEnv.hasEtag) c.successSoft else c.surfaceAlt,
                    )
                }
                Spacer(Modifier.height(12.dp))
                ActionButton(
                    label = "打开拼多多 App 同步会话与包裹",
                    primary = !hookEnv.hasHookToken,
                    icon = PickupIcons.OpenExternal,
                    onClick = {
                        val launch = context.packageManager.getLaunchIntentForPackage(PddStandalone.PKG)
                        if (launch != null) {
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                            runCatching { context.startActivity(launch) }
                        } else {
                            Toast.makeText(context, "未安装拼多多 App", Toast.LENGTH_SHORT).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        item(key = "accounts-head") {
            SectionLabel("已保存的拼多多账号", trailing = "${creds.size} 个")
        }
        item(key = "accounts-card") {
            StandaloneCard {
                if (creds.isEmpty()) {
                    Text(
                        text = "暂无凭证。请在 LSPosed 勾选拼多多并打开拼多多 App 登录，模块会自动捕获同会话凭证。",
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
                label = if (refreshBusy) "正在同步全部账号…" else "立即同步包裹与取件码",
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
                StandaloneCard(modifier = Modifier.padding(top = 12.dp), title = "同步结果") {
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
                            Notice(text = r.error, tone = Tone.DANGER)
                        }
                    }
                }
            }
        }

        item(key = "h5-head") { SectionLabel("H5 网页登录（备用 · 可能顶掉 App 登录）") }
        item(key = "h5-card") {
            StandaloneCard {
                Notice(
                    text = "注意：拼多多限制设备登录数，使用 H5 网页登录可能会导致本机拼多多 App 被挤下线。已启用 LSPosed Hook 时无需使用此入口。",
                    tone = Tone.DANGER,
                )
                Spacer(Modifier.height(10.dp))
                ActionButton(
                    label = if (isTablet) "平板网页登录" else "网页登录",
                    primary = false,
                    enabled = !refreshBusy,
                    onClick = {
                        // A fresh login must start from a clean PDD profile: otherwise the old
                        // PDDAccessToken in the cookie jar is re-captured the moment the page
                        // loads, and the user can never get to the login form again.
                        scope.launch {
                            withContext(Dispatchers.IO) { runCatching { PddStandalone.clearH5Session(app) } }
                            h5Open = true
                        }
                    },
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
                        // Also drop the PDD WebView profile's cookies: otherwise opening the login
                        // page would immediately re-capture the stale PDDAccessToken and save it back.
                        runCatching { PddStandalone.clearH5Session(app, row.token) }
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
            // PDD's login page keeps its own WebView profile so signing in here never disturbs the
            // Taobao/Douyin cookie jars; older WebViews without multi-profile fall back to the
            // shared store, which is exactly the previous behaviour.
            val h5Cookies = remember(web) {
                WebProfiles.bind(web, WebProfiles.PDD) ?: CookieManager.getInstance()
            }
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
                    reloadCreds()
                    if (saved) startRefreshAll(s.uid.takeIf { it.isNotBlank() })
                    else statusLine = "登录信息未保存，请重试"
                }
            }

            // Poll cookies every 1s while dialog is open so SPA / post-captcha XHR logins
            // that do not trigger onPageFinished are captured immediately.
            LaunchedEffect(web) {
                while (h5Open && !savedOnce) {
                    delay(1000L)
                    val s = runCatching { PddStandalone.readH5Session(h5Cookies) }.getOrNull()
                    if (s != null) {
                        handleSession(s)
                        break
                    }
                }
            }

            DisposableEffect(web) {
                PddStandalone.setupH5Login(web, h5Cookies) { s -> handleSession(s) }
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
                    .widthIn(max = 760.dp)
                    .fillMaxWidth()
                    .fillMaxHeight(if (isTablet) 0.94f else 0.88f)
                    .padding(horizontal = 14.dp, vertical = 18.dp)
                    .clip(sheetShape)
                    .background(c.surface)
                    .border(1.dp, c.hairline, sheetShape)
                    .padding(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (isTablet) "拼多多平板网页登录" else "拼多多网页登录", style = Type.title, color = c.ink)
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
                            val s = runCatching { PddStandalone.readH5Session(h5Cookies) }.getOrNull()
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
                val kindLabel = when {
                    PddStandalone.isHookAppKind(row.kind) -> "App Hook（不顶号）"
                    row.kind.startsWith("h5", ignoreCase = true) -> "H5 备用"
                    row.kind == "manual" -> "手动导入"
                    else -> row.kind.ifEmpty { "未知来源" }
                }
                MetaChip(
                    text = kindLabel,
                    color = if (PddStandalone.isHookAppKind(row.kind)) c.success else c.inkSoft,
                    container = if (PddStandalone.isHookAppKind(row.kind)) c.successSoft else c.surfaceAlt,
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
