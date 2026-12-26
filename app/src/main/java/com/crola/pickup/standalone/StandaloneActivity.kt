package com.crola.pickup.standalone

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.crola.pickup.standalone.cainiao.CainiaoCookies
import com.crola.pickup.standalone.cainiao.CainiaoCredential
import com.crola.pickup.standalone.cainiao.CainiaoFetcher
import com.crola.pickup.standalone.cainiao.CainiaoOutbound
import com.crola.pickup.standalone.cainiao.TaobaoAuth
import com.crola.pickup.store.CredentialRow
import com.crola.pickup.store.PickupDb
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.ui.components.ActionButton
import com.crola.pickup.ui.components.ConfirmDialog
import com.crola.pickup.ui.components.Hairline
import com.crola.pickup.ui.standalone.MetaChip
import com.crola.pickup.ui.standalone.Notice
import com.crola.pickup.ui.standalone.RowAction
import com.crola.pickup.ui.standalone.SectionLabel
import com.crola.pickup.ui.standalone.StandaloneCard
import com.crola.pickup.ui.standalone.StandalonePage
import com.crola.pickup.ui.standalone.Tone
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
 * 「内置直取」实验入口（菜鸟，多账号版；Compose，套用主 App 设计体系）。
 *
 *  - WebView 登录淘宝，登录态（unb）出现后把整份 taobao cookie 快照存到 PickupDb.credentials
 *  - 「已保存账号」列表：切换（清本平台 profile 的 jar → 写入快照 → flush）、删除（凭证 + 账号行，带确认）
 *  - WebView 绑定独立 profile（parceldock_cainiao），cookie 读写只落在该 profile，清号/切号不会
 *    影响京东、拼多多、抖音等其它平台的 WebView 会话；设备不支持多 profile 时回退到共享 jar
 *  - 「切换账号」：清本平台 profile 的 jar 后重新登录另一个淘宝号
 *  - 「刷新全部账号」：逐快照调 CainiaoFetcher，不覆盖已有非空数据
 *  - 登录成功或手动同步时，更新当前账号的出库码和包裹
 * 逻辑全部委托给 CainiaoCredential / CainiaoFetcher / CainiaoCookies，本文件只做界面与状态编排。
 */
class StandaloneActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = applicationContext
        setContent {
            PickupTheme {
                CainiaoStandaloneScreen(app = app, onBack = { finish() })
            }
        }
    }
}

private const val LOGIN_URL = "https://login.taobao.com/member/login.jhtml"

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CainiaoStandaloneScreen(app: Context, onBack: () -> Unit) {
    val c = Tokens.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val web = remember { WebView(context) }
    // Bind the login WebView to its own profile so clearing or switching accounts here can
    // never wipe another provider's cookies. Falls back to the shared jar when unsupported.
    val profileManager = remember(web) { WebProfiles.bind(web, WebProfiles.CAINIAO) }
    val cookieManager = profileManager ?: CookieManager.getInstance()
    var showLogin by remember { mutableStateOf(false) }

    var accounts by remember { mutableStateOf<List<CredentialRow>>(emptyList()) }
    var loggedIn by remember { mutableStateOf(false) }
    var authLabel by remember { mutableStateOf("") }
    var currentUid by remember { mutableStateOf("") }
    var resultText by remember {
        mutableStateOf("登录后自动同步当前账号的出库码、包裹和取件码。切换账号后可单独刷新。")
    }
    var resultTone by remember { mutableStateOf(Tone.NEUTRAL) }
    var refreshingAll by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<CredentialRow?>(null) }
    val lastSavedUid = remember { arrayOfNulls<String>(1) }

    fun reloadAccounts() {
        scope.launch {
            accounts = withContext(Dispatchers.IO) {
                runCatching { PickupDb.get(app).credentials("cainiao") }.getOrDefault(emptyList())
            }
        }
    }

    var pendingLogin by remember { mutableStateOf<String?>(null) }

    fun saveSessionIfNeeded(auth: TaobaoAuth, force: Boolean = false) {
        if (!auth.hasLogin || refreshingAll) return
        val uid = auth.uid
        if ((!force && lastSavedUid[0] == uid) || pendingLogin == uid) return
        pendingLogin = uid
        resultText = "正在同步当前账号的出库码和包裹…"
        resultTone = Tone.NEUTRAL
        val snapshot = CainiaoCredential.snapshot(auth.cookies)
        scope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    runCatching {
                        val db = PickupDb.get(app)
                        val now = System.currentTimeMillis()
                        db.upsertCredential("cainiao", uid, snapshot, CainiaoCredential.KIND_TAOBAO_COOKIE, now)
                        db.upsertAccount("cainiao", uid, auth.label, "", now)
                        IngestHandler.notifyDataChanged(app)
                    }.isSuccess
                }
                if (pendingLogin != uid || currentUid != uid) return@launch
                if (!saved) {
                    resultText = "未能保存登录，请重新登录。"
                    resultTone = Tone.DANGER
                    return@launch
                }
                com.crola.pickup.service.AutoFetch.requestStationSync(app)
                lastSavedUid[0] = uid
                if (showLogin) {
                    showLogin = false
                    withContext(Dispatchers.Main.immediate) { web.stopLoading() }
                }
                reloadAccounts()
                val (code, count) = withContext(Dispatchers.IO) {
                    val db = PickupDb.get(app)
                    val code = runCatching {
                        CainiaoOutbound.fetchIdentityCode(app, preferredUid = uid, allowBrokerFallback = false)
                    }.getOrNull()
                    val count = runCatching {
                        val list = CainiaoFetcher.fetch(auth)
                        if (!list.ok || db.credentials("cainiao").none { it.uid == uid }) return@runCatching null
                        val written = db.upsertParcels(list.parcels)
                        IngestHandler.notifyDataChanged(app)
                        written
                    }.getOrNull()
                    code to count
                }
                if (currentUid == uid && pendingLogin == uid) {
                    val codeInfo = if (code?.ok == true) "出库码已同步" else code?.error ?: "出库码同步失败"
                    val parcels = if (count == null) "包裹同步失败，可稍后刷新" else "已同步 $count 条包裹"
                    resultText = "$codeInfo · $parcels"
                    resultTone = if (code?.ok == true && count != null) Tone.SUCCESS else Tone.NEUTRAL
                }
            } finally {
                if (pendingLogin == uid) pendingLogin = null
            }
        }
    }

    fun refreshSessionStatus(persist: Boolean, refreshAccounts: Boolean = true) {
        val cookies = CainiaoCookies.collect(cookieManager)
        val auth = TaobaoAuth.from(cookies)
        loggedIn = auth.hasLogin
        authLabel = if (auth.hasLogin) auth.label else ""
        currentUid = if (auth.hasLogin) auth.uid else ""
        if (persist) saveSessionIfNeeded(auth)
        if (refreshAccounts) reloadAccounts()
    }

    fun clearLogin() {
        pendingLogin = null
        lastSavedUid[0] = null
        CainiaoCredential.clear(cookieManager) {
            scope.launch {
                showLogin = true
                web.loadUrl(LOGIN_URL)
                resultText = "已清除 WebView 登录态（已保存的账号快照不受影响）。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(persist = false)
            }
        }
    }

    fun switchToNewLogin() {
        pendingLogin = null
        CainiaoCredential.clear(cookieManager) {
            scope.launch {
                lastSavedUid[0] = null
                showLogin = true
                web.loadUrl(LOGIN_URL)
                resultText = "已清空当前登录态，请登录另一个淘宝账号；登录成功会自动保存为新账号。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(persist = false)
            }
        }
    }

    fun switchToAccount(row: CredentialRow) {
        val cookies = CainiaoCredential.parse(row.token)
        if (cookies.isEmpty() || TaobaoAuth.from(cookies).uid != row.uid) {
            resultText = "保存的登录信息与账号不符，请重新登录淘宝。"
            resultTone = Tone.DANGER
            return
        }
        lastSavedUid[0] = row.uid
        CainiaoCredential.replaceAll(cookies, cookieManager) {
            scope.launch {
                showLogin = false
                web.loadUrl("about:blank")
                refreshSessionStatus(persist = false)
                val active = TaobaoAuth.from(CainiaoCookies.collect(cookieManager))
                if (active.hasLogin && active.uid == row.uid) {
                    saveSessionIfNeeded(active, force = true)
                } else {
                    resultText = "账号未切换成功，请重新登录淘宝。"
                    resultTone = Tone.DANGER
                }
            }
        }
    }

    fun deleteAccount(row: CredentialRow) {
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching {
                    val db = PickupDb.get(app)
                    db.deleteCredential("cainiao", row.uid)
                    db.deleteAccount("cainiao", row.uid)
                    null
                }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            }
            if (lastSavedUid[0] == row.uid) lastSavedUid[0] = null
            if (err != null) {
                resultText = "删除失败：$err"
                resultTone = Tone.DANGER
            } else {
                resultText = "已删除账号 ${row.label.ifEmpty { row.uid }}（${row.uid}）：凭证与包裹行一并移除。"
                resultTone = Tone.SUCCESS
            }
            reloadAccounts()
        }
    }

    fun startFetch() {
        if (pendingLogin != null || refreshingAll) return
        refreshSessionStatus(persist = false)
        val auth = TaobaoAuth.from(CainiaoCookies.collect(cookieManager))
        if (!auth.hasLogin) {
            resultText = "请先登录淘宝，已有账号可点「刷新全部账号」。"
            resultTone = Tone.NEUTRAL
            return
        }
        saveSessionIfNeeded(auth, force = true)
    }

    fun refreshAllAccounts() {
        if (refreshingAll || pendingLogin != null) return
        val rows = accounts
        if (rows.isEmpty()) {
            resultText = "没有已保存账号可刷新。"
            resultTone = Tone.DANGER
            return
        }
        refreshingAll = true
        val preferredUid = currentUid.takeIf { active -> rows.any { it.uid == active } }
        resultText = "正在同步 ${rows.size} 个账号的包裹…"
        resultTone = Tone.NEUTRAL
        scope.launch {
            val (lines, totalWritten, allOk) = withContext(Dispatchers.IO) {
                val lines = ArrayList<String>()
                var totalWritten = 0
                var completed = 0
                for (row in rows) {
                    val name = row.label.ifEmpty { row.uid }
                    val cookies = CainiaoCredential.parse(row.token)
                    if (cookies.isEmpty()) {
                        lines.add("$name：快照为空，跳过")
                        continue
                    }
                    val base = TaobaoAuth.from(cookies)
                    if (!base.hasLogin || base.uid != row.uid) {
                        lines.add("$name 需要重新登录")
                        continue
                    }
                    val auth = base.copy(label = base.label.ifEmpty { row.label })
                    val outcome = try {
                        CainiaoFetcher.fetch(auth)
                    } catch (_: Throwable) {
                        null
                    }
                    if (outcome == null) {
                        lines.add("$name：请求异常")
                        continue
                    }
                    var written = 0
                    try {
                        val db = PickupDb.get(app)
                        val now = System.currentTimeMillis()
                        if (db.credentials("cainiao").none { it.uid == row.uid }) continue
                        if (outcome.ok) {
                            db.upsertAccount("cainiao", row.uid, outcome.auth.label, "", now)
                            written = db.upsertParcels(outcome.parcels)
                            totalWritten += written
                            completed++
                        }
                    } catch (_: Exception) {
                        lines.add("$name 保存包裹失败")
                        continue
                    }
                    lines.add(if (outcome.ok) "$name 已同步 $written 条包裹" else "$name 同步失败（可稍后重试）")
                }
                // Keep Cainiao outbound identity barcode warm directly from saved cookies.
                val idRes = runCatching {
                    CainiaoOutbound.fetchIdentityCode(app, preferredUid = preferredUid, allowBrokerFallback = false)
                }.getOrNull()
                lines.add(if (idRes?.ok == true) "菜鸟出库码已同步" else idRes?.error ?: "出库码未同步")
                IngestHandler.notifyDataChanged(app)
                if (completed > 0) com.crola.pickup.service.AutoFetch.requestStationSync(app)
                Triple(lines, totalWritten, completed == rows.size && idRes?.ok == true)
            }
            refreshingAll = false
            resultText = buildString {
                append("本次同步 $totalWritten 条包裹")
                lines.forEach { append("\n· ").append(it) }
            }
            resultTone = if (allOk) Tone.SUCCESS else Tone.NEUTRAL
            reloadAccounts()
        }
    }

    // WebView configuration: same settings/client as the pre-Compose version.
    DisposableEffect(web) {
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                cookieManager.flush()
                if (showLogin && !refreshingAll && !url.isNullOrBlank() && url != "about:blank") {
                    refreshSessionStatus(persist = true)
                }
            }
        }
        onDispose {
            runCatching {
                web.loadUrl("about:blank")
                web.destroy()
            }
        }
    }

    // An in-page login may finish without navigating. Recheck only while this app's
    // login page is in the foreground. The normal page callback shares the same guard.
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, showLogin, refreshingAll, loggedIn) {
        if (!showLogin || refreshingAll || loggedIn) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (!loggedIn) {
                delay(1_500L)
                if (loggedIn || !showLogin || refreshingAll) break
                refreshSessionStatus(persist = true, refreshAccounts = false)
            }
        }
    }

    // Initial load: already have a snapshot? Skip the heavy taobao login page (which also keeps
    // us away from a WebView CheckJNI abort seen on Android 16 while the login page renders).
    LaunchedEffect(web) {
        val hasSaved = withContext(Dispatchers.IO) {
            runCatching {
                val db = PickupDb.get(app)
                // One-time cleanup off the main thread for synthetic anonymous accounts from v1.
                db.deleteAccount("cainiao", "cn:web")
                db.deleteAccount("cainiao", "web")
                db.credentials("cainiao").isNotEmpty()
            }.getOrDefault(false)
        }
        withContext(Dispatchers.Main.immediate) {
            if (hasSaved) {
                web.loadUrl("about:blank")
                resultText = "已有账号可以直接同步。需要登录其他淘宝号时，请点「切换账号」。"
                resultTone = Tone.NEUTRAL
            } else {
                showLogin = true
                web.loadUrl(LOGIN_URL)
            }
            refreshSessionStatus(persist = !hasSaved)
        }
    }

    StandalonePage(
        title = "内置直取 · 菜鸟",
        subtitle = if (loggedIn) "已登录：$authLabel" else "尚未登录",
        onBack = onBack,
        trailing = {
            RowAction(label = "清除登录", color = c.inkSoft, onClick = { clearLogin() })
        },
    ) {
        item(key = "session") {
            StandaloneCard(modifier = Modifier.padding(top = 4.dp), title = "登录态") {
                Notice(text = resultText, tone = resultTone)
                if (loggedIn) {
                    Spacer(Modifier.height(10.dp))
                    ActionButton(
                        label = if (pendingLogin != null) "正在同步…" else "同步当前账号的出库码和包裹",
                        onClick = { startFetch() },
                        enabled = pendingLogin == null && !refreshingAll,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        if (showLogin) item(key = "web") {
            StandaloneCard(modifier = Modifier.padding(top = 12.dp), title = "淘宝登录") {
                val webShape = RoundedCornerShape(Radius.plate)
                AndroidView(
                    factory = { web },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(380.dp)
                        .clip(webShape)
                        .border(1.dp, c.hairline, webShape),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "登录后自动同步当前账号的出库码、包裹和取件码。切换账号后可单独刷新。",
                    style = Type.caption,
                    color = c.inkFaint,
                )
            }
        }

        item(key = "accounts-head") {
            SectionLabel("已保存账号", trailing = "${accounts.size} 个")
        }
        item(key = "accounts-card") {
            StandaloneCard(title = "已保存账号（${accounts.size}）") {
                if (accounts.isEmpty()) {
                    Text(
                        text = "暂无已保存账号。登录淘宝后自动保存。",
                        style = Type.meta,
                        color = c.inkFaint,
                    )
                } else {
                    accounts.forEachIndexed { index, row ->
                        if (index > 0) {
                            Spacer(Modifier.height(10.dp))
                            Hairline()
                            Spacer(Modifier.height(10.dp))
                        }
                        CainiaoAccountRow(
                            row = row,
                            isCurrent = currentUid.isNotEmpty() && row.uid == currentUid,
                            onSwitch = { switchToAccount(row) },
                            onDelete = { pendingDelete = row },
                        )
                    }
                }
            }
        }

        item(key = "actions") {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.xl)
                    .padding(top = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ActionButton(
                        label = "切换账号",
                        onClick = { switchToNewLogin() },
                        enabled = pendingLogin == null && !refreshingAll,
                        primary = false,
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        label = if (refreshingAll) "刷新中…" else "刷新全部账号",
                        onClick = { refreshAllAccounts() },
                        primary = false,
                        enabled = !refreshingAll && pendingLogin == null,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (showLogin && !loggedIn) ActionButton(
                    label = if (pendingLogin != null) "同步中…" else "我已登录，同步出库码和包裹",
                    onClick = { startFetch() },
                    enabled = pendingLogin == null && !refreshingAll,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

    }

    pendingDelete?.let { row ->
        val label = row.label.ifEmpty { row.uid }
        ConfirmDialog(
            title = "删除账号",
            message = "删除「$label」（${row.uid}）的凭证与包裹行？该操作不可撤销。",
            confirmLabel = "删除",
            onDismiss = { pendingDelete = null },
            onConfirm = {
                pendingDelete = null
                deleteAccount(row)
            },
        )
    }
}

@Composable
private fun CainiaoAccountRow(
    row: CredentialRow,
    isCurrent: Boolean,
    onSwitch: () -> Unit,
    onDelete: () -> Unit,
) {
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
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (isCurrent) {
                    Spacer(Modifier.width(6.dp))
                    MetaChip(text = "当前", color = c.accent, container = c.accentSoft)
                }
            }
            Spacer(Modifier.height(3.dp))
            Text(
                text = "账号尾号 ${row.uid.takeLast(4)} · 更新 ${fmt.format(Date(row.updatedAt))}",
                style = Type.caption,
                color = c.inkFaint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        RowAction(label = "切换", color = c.accent, onClick = onSwitch)
        Spacer(Modifier.width(6.dp))
        RowAction(label = "删除", color = c.danger, onClick = onDelete)
    }
}
