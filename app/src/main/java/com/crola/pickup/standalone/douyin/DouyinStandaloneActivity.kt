package com.crola.pickup.standalone.douyin

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.webkit.CookieManager
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.crola.pickup.model.Apps
import com.crola.pickup.standalone.h5.H5ResponseBridge
import com.crola.pickup.store.CredentialRow
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「内置直取 · 抖音商城」多账号 H5 入口（Compose，与菜鸟/拼多多/京东统一风格）。
 *
 * 双通道采集：
 *  1. 通过抖音官方 H5 登录保存 Cookie 快照（sessionid / sid_tt / uid_tt），自动解析昵称并支持多账号切换；
 *  2. 后台直连抖音电商订单/物流接口，同时在内置 WebView 挂载只读 XHR/fetch 响应镜像实时捕获物流与取件码。
 */
class DouyinStandaloneActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = applicationContext
        setContent {
            PickupTheme {
                DouyinStandaloneScreen(app = app, onBack = { finish() })
            }
        }
    }
}

private const val DY_LOGIN_URL = "https://sso.douyin.com/login/?next=https%3A%2F%2Fwww.douyin.com%2F"
private const val DY_ORDER_URL = "https://haohuo.jinritemai.com/views/order/index.html"
private const val DY_HOME_URL = "https://www.douyin.com/"
private const val DY_LOG_TAG = "DouyinStandalone"
private const val DY_MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

private data class DouyinQuickPage(val label: String, val url: String)

private val DY_PAGES = listOf(
    DouyinQuickPage("抖音登录", DY_LOGIN_URL),
    DouyinQuickPage("订单物流", DY_ORDER_URL),
    DouyinQuickPage("抖音主页", DY_HOME_URL),
)

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun DouyinStandaloneScreen(app: Context, onBack: () -> Unit) {
    val c = Tokens.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val web = remember { WebView(context) }

    var accounts by remember { mutableStateOf<List<CredentialRow>>(emptyList()) }
    var loggedIn by remember { mutableStateOf(false) }
    var authLabel by remember { mutableStateOf("") }
    var currentUid by remember { mutableStateOf("") }
    var cookieSummary by remember { mutableStateOf("") }
    var activePage by remember { mutableStateOf(DY_PAGES[0].url) }
    var liveCaptured by remember { mutableIntStateOf(0) }
    var resultText by remember {
        mutableStateOf("登录后自动保存抖音账号凭证；点击下方「同步抖音商城包裹」或打开「订单物流」页即可同步运单与取件码。")
    }
    var resultTone by remember { mutableStateOf(Tone.NEUTRAL) }
    var busy by remember { mutableStateOf(false) }
    var refreshingAll by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<CredentialRow?>(null) }
    val lastSavedUid = remember { arrayOfNulls<String>(1) }

    fun reloadAccounts() {
        scope.launch {
            accounts = withContext(Dispatchers.IO) {
                runCatching { PickupDb.get(app).credentials(Apps.DOUYIN) }.getOrDefault(emptyList())
            }
        }
    }

    fun saveSessionIfNeeded(auth: DouyinAuth) {
        if (!auth.hasLogin) return
        if (lastSavedUid[0] == auth.uid && accounts.any { it.uid == auth.uid }) return
        val snapshot = DouyinCredential.snapshot(auth.cookies)
        scope.launch {
            val resolved = withContext(Dispatchers.IO) {
                val profile = runCatching { DouyinFetcher.fetchAccountProfile(auth.cookieHeader) }.getOrNull()
                val effUid = profile?.uid?.takeIf { it.isNotEmpty() } ?: auth.uid
                val effLabel = profile?.label?.takeIf { it.isNotEmpty() } ?: auth.label
                runCatching {
                    val db = PickupDb.get(app)
                    val now = System.currentTimeMillis()
                    // Mirror session cookies across jinritemai / ecombdapi / snssdk hosts so order pages inherit login.
                    DouyinCredential.apply(auth.cookies)
                    if (effUid != auth.uid && auth.uid.startsWith("dy_")) {
                        db.mergeAccount(Apps.DOUYIN, auth.uid, effUid)
                    }
                    db.upsertCredential(Apps.DOUYIN, effUid, snapshot, DouyinCredential.KIND_DOUYIN_COOKIE, now)
                    db.upsertAccount(Apps.DOUYIN, effUid, effLabel, "", now)
                    IngestHandler.notifyDataChanged(app)
                    lastSavedUid[0] = effUid
                    Log.i(DY_LOG_TAG, "douyin credential saved uidTail=${effUid.takeLast(4)} cookies=${auth.cookies.size}")
                }
                effUid to effLabel
            }
            currentUid = resolved.first
            authLabel = resolved.second
            reloadAccounts()
        }
    }

    fun refreshSessionStatus(persist: Boolean) {
        val cookies = DouyinCookies.collect()
        val auth = DouyinAuth.from(cookies)
        loggedIn = auth.hasLogin
        if (auth.hasLogin) {
            if (authLabel.isEmpty()) authLabel = auth.label
            if (currentUid.isEmpty()) currentUid = auth.uid
        } else {
            authLabel = ""
            currentUid = ""
        }
        cookieSummary = DouyinCookies.summary(cookies)
        if (persist) saveSessionIfNeeded(auth)
        reloadAccounts()
    }

    fun navigateTo(url: String) {
        activePage = url
        web.loadUrl(url)
    }

    fun clearLogin() {
        DouyinCredential.clear {
            scope.launch {
                lastSavedUid[0] = null
                navigateTo(DY_LOGIN_URL)
                resultText = "已清除 WebView 登录态（已保存的抖音账号快照不受影响）。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(persist = false)
            }
        }
    }

    fun switchToNewLogin() {
        DouyinCredential.clear {
            scope.launch {
                lastSavedUid[0] = null
                navigateTo(DY_LOGIN_URL)
                resultText = "已清空当前登录态，请登录另一个抖音账号；登录成功会自动保存。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(persist = false)
            }
        }
    }

    fun switchToAccount(row: CredentialRow) {
        val cookies = DouyinCredential.parse(row.token)
        if (cookies.isEmpty()) {
            resultText = "该账号快照为空，无法切换。"
            resultTone = Tone.DANGER
            return
        }
        lastSavedUid[0] = row.uid
        currentUid = row.uid
        authLabel = row.label.ifEmpty { row.uid }
        DouyinCredential.replaceAll(cookies) {
            scope.launch {
                navigateTo(DY_ORDER_URL)
                resultText = "已切换到 ${row.label.ifEmpty { row.uid }}（${cookies.size} 个 cookie）。"
                resultTone = Tone.SUCCESS
                refreshSessionStatus(persist = false)
            }
        }
    }

    fun deleteAccount(row: CredentialRow) {
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching {
                    val db = PickupDb.get(app)
                    db.deleteCredential(Apps.DOUYIN, row.uid)
                    db.deleteAccount(Apps.DOUYIN, row.uid)
                    IngestHandler.notifyDataChanged(app)
                    null
                }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            }
            if (lastSavedUid[0] == row.uid) lastSavedUid[0] = null
            if (err != null) {
                resultText = "删除失败：$err"
                resultTone = Tone.DANGER
            } else {
                resultText = "已删除抖音账号 ${row.label.ifEmpty { row.uid }}。"
                resultTone = Tone.SUCCESS
            }
            reloadAccounts()
        }
    }

    fun startFetch() {
        if (busy) return
        busy = true
        val auth = DouyinAuth.from(DouyinCookies.collect(), currentUid, authLabel)
        refreshSessionStatus(persist = true)
        resultText = "正在同步抖音商城订单与物流…"
        resultTone = Tone.NEUTRAL
        scope.launch {
            val (outcome, written) = withContext(Dispatchers.IO) {
                val out = runCatching { DouyinFetcher.fetch(auth) }.getOrNull()
                var count = 0
                if (out != null) {
                    val db = PickupDb.get(app)
                    val now = System.currentTimeMillis()
                    if (out.auth.hasLogin) {
                        if (out.auth.uid != auth.uid && auth.uid.startsWith("dy_")) {
                            db.mergeAccount(Apps.DOUYIN, auth.uid, out.auth.uid)
                        }
                        db.upsertCredential(
                            Apps.DOUYIN,
                            out.auth.uid,
                            DouyinCredential.snapshot(out.auth.cookies),
                            DouyinCredential.KIND_DOUYIN_COOKIE,
                            now,
                        )
                        db.upsertAccount(Apps.DOUYIN, out.auth.uid, out.auth.label, "", now)
                        lastSavedUid[0] = out.auth.uid
                    }
                    if (out.parcels.isNotEmpty()) {
                        count = runCatching { db.upsertParcels(out.parcels) }.getOrDefault(0)
                    }
                    IngestHandler.notifyDataChanged(app)
                }
                out to count
            }
            busy = false
            if (outcome == null) {
                resultText = "同步异常，请在下方切换至「订单物流」页浏览以实时捕获。"
                resultTone = Tone.DANGER
            } else {
                currentUid = outcome.auth.uid
                authLabel = outcome.auth.label
                resultText = buildString {
                    append("账号：").append(outcome.auth.label).append("\n")
                    append(outcome.message).append("\n")
                    append("本次直连写入：").append(written).append(" 条 · 页面实时捕获：").append(liveCaptured).append(" 条")
                }
                resultTone = if (outcome.ok || liveCaptured > 0) Tone.SUCCESS else Tone.INFO
                if (outcome.auth.hasLogin && outcome.needsWebSync && activePage == DY_LOGIN_URL) {
                    navigateTo(DY_ORDER_URL)
                }
            }
            Toast.makeText(context, if (written > 0) "已同步 $written 条抖音包裹" else "已刷新（页面浏览自动捕获）", Toast.LENGTH_SHORT).show()
            reloadAccounts()
        }
    }

    fun refreshAllAccounts() {
        if (refreshingAll) return
        val rows = accounts
        if (rows.isEmpty()) {
            resultText = "没有已保存的抖音账号。"
            resultTone = Tone.DANGER
            return
        }
        refreshingAll = true
        resultText = "正在刷新 ${rows.size} 个抖音账号…"
        resultTone = Tone.NEUTRAL
        scope.launch {
            val (lines, totalWritten) = withContext(Dispatchers.IO) {
                val outLines = ArrayList<String>()
                var total = 0
                val db = PickupDb.get(app)
                for (row in rows) {
                    val cookies = DouyinCredential.parse(row.token)
                    val auth = DouyinAuth.from(cookies, row.uid, row.label)
                    val res = runCatching { DouyinFetcher.fetch(auth) }.getOrNull()
                    if (res == null) {
                        outLines.add("${auth.label}：请求异常")
                        continue
                    }
                    var w = 0
                    if (res.parcels.isNotEmpty()) {
                        w = runCatching { db.upsertParcels(res.parcels) }.getOrDefault(0)
                        total += w
                    }
                    outLines.add("${res.auth.label}：${res.message}（写入 $w 条）")
                }
                if (total > 0) IngestHandler.notifyDataChanged(app)
                outLines to total
            }
            refreshingAll = false
            resultText = buildString {
                append("刷新完成（${rows.size} 个账号）：\n")
                lines.forEach { append("· ").append(it).append("\n") }
                append("共写入 $totalWritten 条。")
            }
            resultTone = if (totalWritten > 0) Tone.SUCCESS else Tone.INFO
            reloadAccounts()
        }
    }

    DisposableEffect(web) {
        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = DY_MOBILE_UA
        }
        fun persistCapturedParcels(parcels: List<com.crola.pickup.model.Parcel>, sourceLabel: String) {
            if (parcels.isEmpty()) return
            scope.launch(Dispatchers.IO) {
                val cookies = DouyinCookies.collect()
                val auth = DouyinAuth.from(cookies, currentUid, authLabel)
                val uid = auth.uid.takeIf { it.isNotEmpty() && it != "dy_web" }
                    ?: accounts.firstOrNull()?.uid
                    ?: return@launch
                val label = auth.label.ifEmpty { uid }
                val db = PickupDb.get(app)
                val now = System.currentTimeMillis()
                if (auth.hasLogin) {
                    db.upsertCredential(Apps.DOUYIN, uid, DouyinCredential.snapshot(auth.cookies), DouyinCredential.KIND_DOUYIN_COOKIE, now)
                    db.upsertAccount(Apps.DOUYIN, uid, label, "", now)
                }
                val written = db.upsertParcels(parcels)
                if (written > 0) {
                    IngestHandler.notifyDataChanged(app)
                    withContext(Dispatchers.Main) {
                        liveCaptured += written
                        resultText = "已从当前抖音页面（$sourceLabel）捕获 $written 条包裹/取件码（累计 $liveCaptured 条）"
                        resultTone = Tone.SUCCESS
                    }
                }
            }
        }
        H5ResponseBridge.attach(
            web = web,
            onJsonResponse = { _, body ->
                scope.launch(Dispatchers.IO) {
                    val cookies = DouyinCookies.collect()
                    val auth = DouyinAuth.from(cookies, currentUid, authLabel)
                    val uid = auth.uid.takeIf { it.isNotEmpty() && it != "dy_web" }
                        ?: accounts.firstOrNull()?.uid
                        ?: return@launch
                    val label = auth.label.ifEmpty { uid }
                    val parcels = DouyinParcelParser.parseJson(body, uid, label)
                    persistCapturedParcels(parcels, "接口")
                }
            },
            onDomText = { _, text ->
                scope.launch(Dispatchers.IO) {
                    val cookies = DouyinCookies.collect()
                    val auth = DouyinAuth.from(cookies, currentUid, authLabel)
                    val uid = auth.uid.takeIf { it.isNotEmpty() && it != "dy_web" }
                        ?: accounts.firstOrNull()?.uid
                        ?: return@launch
                    val label = auth.label.ifEmpty { uid }
                    val parcels = H5ResponseBridge.parseDomToParcels(Apps.DOUYIN, uid, label, text)
                    persistCapturedParcels(parcels, "页面识码")
                }
            },
        )
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.confirm()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.confirm()
                return true
            }
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val url = request?.url?.toString() ?: return false
                val http = url.startsWith("http://", true) || url.startsWith("https://", true)
                if (!http) {
                    Log.d(DY_LOG_TAG, "blocked non-http scheme: ${url.take(60)}")
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                cm.flush()
                H5ResponseBridge.inject(view)
                refreshSessionStatus(persist = true)
                if (url != null && !url.contains("sso.douyin.com")) {
                    view?.postDelayed({ H5ResponseBridge.requestDomSnapshot(view) }, 2200L)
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

    LaunchedEffect(web) {
        val savedRows = withContext(Dispatchers.IO) {
            runCatching { PickupDb.get(app).credentials(Apps.DOUYIN) }.getOrDefault(emptyList())
        }
        accounts = savedRows
        if (savedRows.isNotEmpty()) {
            val first = savedRows.first()
            currentUid = first.uid
            authLabel = first.label.ifEmpty { first.uid }
            val firstCookies = DouyinCredential.parse(first.token)
            if (firstCookies.isNotEmpty()) {
                DouyinCredential.apply(firstCookies)
            }
            navigateTo(DY_ORDER_URL)
        } else {
            navigateTo(DY_LOGIN_URL)
        }
        refreshSessionStatus(persist = false)
    }

    StandalonePage(
        title = "内置直取 · 抖音商城",
        subtitle = if (loggedIn) "已登录：$authLabel" else "尚未登录",
        onBack = onBack,
        trailing = {
            RowAction(label = "清除登录", color = c.inkSoft, onClick = { clearLogin() })
        },
    ) {
        item(key = "session") {
            StandaloneCard(modifier = Modifier.padding(top = 4.dp), title = "登录态") {
                Notice(
                    text = if (loggedIn) "已检测到抖音登录态：$authLabel" else "尚未检测到抖音登录态（请在下方完成 H5 登录）",
                    tone = if (loggedIn) Tone.SUCCESS else Tone.NEUTRAL,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "关键 cookie：${cookieSummary.ifEmpty { "—" }}",
                    style = Type.monoSmall,
                    color = c.inkSoft,
                )
            }
        }

        item(key = "web") {
            StandaloneCard(
                modifier = Modifier.padding(top = 12.dp),
                title = "抖音商城 H5 登录与订单",
                trailing = {
                    RowAction(
                        label = "抓取当前页",
                        color = c.accent,
                        onClick = {
                            H5ResponseBridge.inject(web)
                            H5ResponseBridge.requestDomSnapshot(web)
                            Toast.makeText(context, "正在提取当前页面包裹与取件码…", Toast.LENGTH_SHORT).show()
                        },
                    )
                },
            ) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    items(DY_PAGES, key = { it.url }) { page ->
                        val selected = activePage == page.url
                        val shape = RoundedCornerShape(Radius.full)
                        Text(
                            text = page.label,
                            style = Type.caption.copy(fontWeight = FontWeight.SemiBold),
                            color = if (selected) c.paper else c.inkSoft,
                            modifier = Modifier
                                .clip(shape)
                                .background(if (selected) c.ink else c.surfaceAlt)
                                .border(1.dp, if (selected) c.ink else c.hairline, shape)
                                .clickable { navigateTo(page.url) }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                val webShape = RoundedCornerShape(Radius.plate)
                AndroidView(
                    factory = { web },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(420.dp)
                        .clip(webShape)
                        .border(1.dp, c.hairline, webShape),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "完成登录后自动保存凭证；支持直连同步订单物流，也可在「订单物流」页浏览时实时捕获取件码。",
                    style = Type.caption,
                    color = c.inkFaint,
                )
            }
        }

        item(key = "accounts-head") {
            SectionLabel("已保存抖音账号", trailing = "${accounts.size} 个")
        }
        item(key = "accounts-card") {
            StandaloneCard {
                if (accounts.isEmpty()) {
                    Text(
                        text = "暂无已保存账号。完成上方 H5 登录后自动保存。",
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
                        DouyinAccountRow(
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
                        primary = false,
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        label = if (refreshingAll) "刷新中…" else "刷新全部账号",
                        onClick = { refreshAllAccounts() },
                        primary = false,
                        enabled = !refreshingAll,
                        modifier = Modifier.weight(1f),
                    )
                }
                ActionButton(
                    label = if (busy) "正在同步…" else "我已登录，同步抖音商城包裹",
                    onClick = { startFetch() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        item(key = "result") {
            StandaloneCard(modifier = Modifier.padding(top = 12.dp), title = "同步状态") {
                Text(
                    text = resultText,
                    style = Type.monoSmall,
                    color = if (resultTone == Tone.DANGER) c.danger else c.inkSoft,
                )
            }
        }
    }

    pendingDelete?.let { row ->
        val label = row.label.ifEmpty { row.uid }
        ConfirmDialog(
            title = "删除账号",
            message = "删除抖音账号「$label」的登录凭证与已采集包裹？该操作不可撤销。",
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
private fun DouyinAccountRow(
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
                    text = row.label.ifEmpty { row.uid },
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
                text = "${DouyinCredential.count(row.token)} 个 cookie · 更新 ${fmt.format(Date(row.updatedAt))}",
                style = Type.caption,
                color = c.inkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        RowAction(label = "切换", color = c.accent, onClick = onSwitch)
        Spacer(Modifier.width(6.dp))
        RowAction(label = "删除", color = c.danger, onClick = onDelete)
    }
}
