package com.crola.pickup.standalone.jd

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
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
import com.crola.pickup.model.Apps
import com.crola.pickup.service.AutoFetch
import com.crola.pickup.standalone.WebProfiles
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「内置直取 · 京东快递」多账号 H5 登录与后台自动同步入口（Compose，与菜鸟/拼多多/抖音统一风格）。
 *
 *  - 使用京东官方生产登录页 `plogin.m.jd.com`（appid=158），杜绝预发查件页 401 无限刷新循环；
 *  - 登录成功后 1 秒内自动检测 `pt_key` + `pt_pin` 并持久化凭证、收起登录框，随后自动通过
 *    京东快递生产网关在后台拉取快递物流与取件码，无需手动抓取或停留网页。
 */
class JdStandaloneActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = applicationContext
        setContent {
            PickupTheme {
                JdStandaloneScreen(app = app, onBack = { finish() })
            }
        }
    }
}

private const val JD_LOGIN_URL =
    "https://plogin.m.jd.com/login/login?appid=158&returnurl=https%3A%2F%2Fm.jdl.com%2Fcheck-express"
private const val JD_CHECK_URL = "https://m.jdl.com/check-express"
private const val JD_LOG_TAG = "JdStandalone"
private const val JD_MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
private fun JdStandaloneScreen(app: Context, onBack: () -> Unit) {
    val c = Tokens.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val web = remember { WebView(context) }
    // Bind the login WebView to its own profile so clearing or switching accounts here can
    // never wipe another provider's cookies. Falls back to the shared jar when unsupported.
    val profileManager = remember(web) { WebProfiles.bind(web, WebProfiles.JD) }
    val cookieManager = profileManager ?: CookieManager.getInstance()

    var accounts by remember { mutableStateOf<List<CredentialRow>>(emptyList()) }
    var loggedIn by remember { mutableStateOf(false) }
    var showLoginWeb by remember { mutableStateOf(false) }
    var authLabel by remember { mutableStateOf("") }
    var currentUid by remember { mutableStateOf("") }
    var cookieSummary by remember { mutableStateOf("") }
    var resultText by remember {
        mutableStateOf("完成京东 H5 登录后自动保存凭证并在后台自动同步快递物流与取件码；支持多账号切换与定期自动刷新。")
    }
    var resultTone by remember { mutableStateOf(Tone.NEUTRAL) }
    var busy by remember { mutableStateOf(false) }
    var refreshingAll by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<CredentialRow?>(null) }
    val lastSyncedUid = remember { arrayOfNulls<String>(1) }

    fun reloadAccounts() {
        scope.launch {
            accounts = withContext(Dispatchers.IO) {
                runCatching { PickupDb.get(app).credentials(Apps.JD) }.getOrDefault(emptyList())
            }
        }
    }

    /** Persists JD cookie snapshot and immediately runs background JD Express API sync. */
    fun syncAccountNow(auth: JdAuth, triggerReason: String) {
        if (!auth.hasLogin || busy) return
        busy = true
        resultText = "$triggerReason：正在后台同步京东快递与取件码…"
        resultTone = Tone.NEUTRAL
        scope.launch {
            val (outcome, written) = withContext(Dispatchers.IO) {
                JdCredential.apply(auth.cookies, cookieManager)
                val db = PickupDb.get(app)
                val now = System.currentTimeMillis()
                runCatching {
                    db.upsertCredential(Apps.JD, auth.uid, JdCredential.snapshot(auth.cookies), JdCredential.KIND_JD_COOKIE, now)
                    db.upsertAccount(Apps.JD, auth.uid, auth.label, "", now)
                    lastSyncedUid[0] = auth.uid
                }
                val out = runCatching { JdFetcher.fetch(auth) }.getOrNull()
                var count = 0
                if (out != null && out.parcels.isNotEmpty()) {
                    count = runCatching { db.upsertParcels(out.parcels) }.getOrDefault(0)
                }
                IngestHandler.notifyDataChanged(app)
                AutoFetch.onCredentialCaptured(app)
                out to count
            }
            busy = false
            if (outcome == null) {
                resultText = "同步异常，请稍后点击「立即同步」重试。"
                resultTone = Tone.DANGER
            } else {
                loggedIn = outcome.auth.hasLogin
                authLabel = outcome.auth.label
                currentUid = outcome.auth.uid
                if (outcome.auth.hasLogin && !outcome.needsWebSync) {
                    showLoginWeb = false
                    web.stopLoading()
                }
                resultText = buildString {
                    append("账号：").append(outcome.auth.label).append("\n")
                    append(outcome.message)
                    if (written > 0) append("\n已写入本地数据库：").append(written).append(" 条")
                }
                resultTone = if (outcome.ok) Tone.SUCCESS else Tone.DANGER
                if (written > 0) {
                    Toast.makeText(context, "已自动同步 $written 条京东包裹", Toast.LENGTH_SHORT).show()
                }
            }
            reloadAccounts()
        }
    }

    fun refreshSessionStatus(autoSyncIfNew: Boolean) {
        val cookies = JdCookies.collect(cookieManager)
        val auth = JdAuth.from(cookies)
        loggedIn = auth.hasLogin
        authLabel = if (auth.hasLogin) auth.label else ""
        currentUid = if (auth.hasLogin) auth.uid else ""
        cookieSummary = JdCookies.summary(cookies)
        if (autoSyncIfNew && auth.hasLogin && lastSyncedUid[0] != auth.uid) {
            lastSyncedUid[0] = auth.uid
            showLoginWeb = false
            web.stopLoading()
            syncAccountNow(auth, "已检测到京东登录态")
        }
        reloadAccounts()
    }

    fun openLoginPage(url: String = JD_LOGIN_URL) {
        showLoginWeb = true
        web.stopLoading()
        web.loadUrl(url)
    }

    fun clearLogin() {
        JdCredential.clear(cookieManager) {
            scope.launch {
                lastSyncedUid[0] = null
                loggedIn = false
                authLabel = ""
                currentUid = ""
                openLoginPage(JD_LOGIN_URL)
                resultText = "已清除当前 WebView 登录态（已保存的京东账号快照不受影响）。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(autoSyncIfNew = false)
            }
        }
    }

    fun switchToNewLogin() {
        JdCredential.clear(cookieManager) {
            scope.launch {
                lastSyncedUid[0] = null
                loggedIn = false
                authLabel = ""
                currentUid = ""
                openLoginPage(JD_LOGIN_URL)
                resultText = "已清空当前登录态，请在上方登录另一个京东账号；登录成功后自动保存并同步。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(autoSyncIfNew = false)
            }
        }
    }

    fun switchToAccount(row: CredentialRow) {
        val cookies = JdCredential.parse(row.token)
        val base = JdAuth.from(cookies)
        if (cookies.isEmpty() || !base.hasLogin) {
            resultText = "该账号快照不完整（缺少 pt_key / pt_pin），请重新登录京东。"
            resultTone = Tone.DANGER
            return
        }

        lastSyncedUid[0] = row.uid
        currentUid = row.uid
        authLabel = row.label.ifEmpty { row.uid }
        showLoginWeb = false
        web.stopLoading()
        JdCredential.replaceAll(cookies, cookieManager) {
            scope.launch {
                val auth = base.copy(uid = row.uid, label = base.label.ifEmpty { row.label })
                refreshSessionStatus(autoSyncIfNew = false)
                syncAccountNow(auth, "已切换到 ${auth.label}")
            }
        }
    }

    fun deleteAccount(row: CredentialRow) {
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching {
                    val db = PickupDb.get(app)
                    db.deleteCredential(Apps.JD, row.uid)
                    db.deleteAccount(Apps.JD, row.uid)
                    IngestHandler.notifyDataChanged(app)
                    null
                }.exceptionOrNull()?.let { it.message ?: it.javaClass.simpleName }
            }
            if (lastSyncedUid[0] == row.uid) lastSyncedUid[0] = null
            if (err != null) {
                resultText = "删除失败：$err"
                resultTone = Tone.DANGER
            } else {
                resultText = "已删除京东账号 ${row.label.ifEmpty { row.uid }}。"
                resultTone = Tone.SUCCESS
            }
            reloadAccounts()
        }
    }

    fun refreshAllAccounts() {
        if (refreshingAll) return
        val rows = accounts
        if (rows.isEmpty()) {
            resultText = "没有已保存的京东账号。"
            resultTone = Tone.DANGER
            return
        }
        refreshingAll = true
        resultText = "正在后台刷新 ${rows.size} 个京东账号…"
        resultTone = Tone.NEUTRAL
        scope.launch {
            val (lines, totalWritten) = withContext(Dispatchers.IO) {
                val outLines = ArrayList<String>()
                var total = 0
                val db = PickupDb.get(app)
                for (row in rows) {
                    val cookies = JdCredential.parse(row.token)
                    val base = JdAuth.from(cookies)
                    val auth = base.copy(uid = row.uid, label = base.label.ifEmpty { row.label })
                    val res = runCatching { JdFetcher.fetch(auth) }.getOrNull()
                    if (res == null) {
                        outLines.add("${auth.label}：请求异常")
                        continue
                    }
                    var w = 0
                    if (res.parcels.isNotEmpty()) {
                        w = runCatching { db.upsertParcels(res.parcels) }.getOrDefault(0)
                        total += w
                    }
                    outLines.add("${auth.label}：${res.message}（写入 $w 条）")
                }
                if (total > 0) IngestHandler.notifyDataChanged(app)
                outLines to total
            }
            refreshingAll = false
            resultText = buildString {
                append("后台刷新完成（${rows.size} 个账号）：\n")
                lines.forEach { append("· ").append(it).append("\n") }
                append("共写入 $totalWritten 条。")
            }
            resultTone = if (totalWritten > 0) Tone.SUCCESS else Tone.INFO
            reloadAccounts()
        }
    }

    DisposableEffect(web) {
        val cm = cookieManager
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(web, true)
        web.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(false)
            allowContentAccess = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = JD_MOBILE_UA
        }
        H5ResponseBridge.attach(
            web = web,
            onJsonResponse = { _, body ->
                scope.launch(Dispatchers.IO) {
                    val cookies = JdCookies.collect(cookieManager)
                    val auth = JdAuth.from(cookies)
                    if (!auth.hasLogin) return@launch
                    val parcels = JdParcelParser.parseJson(body, auth.uid, auth.label)
                    if (parcels.isNotEmpty()) {
                        val written = PickupDb.get(app).upsertParcels(parcels)
                        if (written > 0) IngestHandler.notifyDataChanged(app)
                    }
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
                    Log.d(JD_LOG_TAG, "blocked non-http scheme: ${url.take(60)}")
                    return true
                }
                // Guard against login <-> returnurl redirect loops once pt_key is already present.
                if (url.contains("plogin.m.jd.com") && JdAuth.from(JdCookies.collect(cookieManager)).hasLogin) {
                    Log.i(JD_LOG_TAG, "stopped plogin redirect loop (already logged in)")
                    view?.stopLoading()
                    view?.post { refreshSessionStatus(autoSyncIfNew = true) }
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                cm.flush()
                H5ResponseBridge.inject(view)
                refreshSessionStatus(autoSyncIfNew = true)
            }
        }
        onDispose {
            runCatching {
                web.loadUrl("about:blank")
                web.destroy()
            }
        }
    }

    // Poll cookies every 1s while not yet logged in so AJAX/SPA JD logins save & auto-sync immediately.
    LaunchedEffect(loggedIn) {
        if (!loggedIn) {
            while (!loggedIn) {
                delay(1000L)
                val cookies = JdCookies.collect(cookieManager)
                if (JdAuth.from(cookies).hasLogin) {
                    refreshSessionStatus(autoSyncIfNew = true)
                    break
                }
            }
        }
    }

    LaunchedEffect(web) {
        val savedRows = withContext(Dispatchers.IO) {
            runCatching { PickupDb.get(app).credentials(Apps.JD) }.getOrDefault(emptyList())
        }
        accounts = savedRows
        if (savedRows.isNotEmpty()) {
            val first = savedRows.first()
            currentUid = first.uid
            authLabel = first.label.ifEmpty { first.uid }
            lastSyncedUid[0] = first.uid
            showLoginWeb = false
            val firstCookies = JdCredential.parse(first.token)
            if (firstCookies.isNotEmpty()) {
                JdCredential.apply(firstCookies, cookieManager)
            }
            refreshSessionStatus(autoSyncIfNew = false)
            // Automatically run a background sync once upon entering when already logged in.
            val base = JdAuth.from(firstCookies)
            val auth = base.copy(uid = first.uid, label = base.label.ifEmpty { first.label })
            if (auth.hasLogin) syncAccountNow(auth, "已连接京东账号")
        } else {
            openLoginPage(JD_LOGIN_URL)
            refreshSessionStatus(autoSyncIfNew = false)
        }
    }

    StandalonePage(
        title = "内置直取 · 京东快递",
        subtitle = if (loggedIn) "已登录：$authLabel" else "尚未登录",
        onBack = onBack,
        trailing = {
            RowAction(label = "清除登录", color = c.inkSoft, onClick = { clearLogin() })
        },
    ) {
        item(key = "session") {
            StandaloneCard(modifier = Modifier.padding(top = 4.dp), title = "登录态") {
                Notice(
                    text = if (loggedIn) "已检测到京东登录态：$authLabel（后台自动同步已开启）" else "尚未检测到京东登录态（请在下方完成 H5 登录）",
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
            if (!loggedIn || showLoginWeb) {
                StandaloneCard(
                    modifier = Modifier.padding(top = 12.dp),
                    title = "京东账号登录",
                    trailing = {
                        RowAction(
                            label = if (loggedIn) "收起网页" else "刷新页面",
                            color = c.inkSoft,
                            onClick = {
                                if (loggedIn) {
                                    showLoginWeb = false
                                    web.stopLoading()
                                } else {
                                    openLoginPage(JD_LOGIN_URL)
                                }
                            },
                        )
                    },
                ) {
                    val webShape = RoundedCornerShape(Radius.plate)
                    AndroidView(
                        factory = { web },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(460.dp)
                            .clip(webShape)
                            .border(1.dp, c.hairline, webShape),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "登录成功后自动保存凭证并收起网页，系统将在后台自动同步京东快递物流与取件码。",
                        style = Type.caption,
                        color = c.inkFaint,
                    )
                }
            } else {
                StandaloneCard(
                    modifier = Modifier.padding(top = 12.dp),
                    title = "后台自动同步",
                    trailing = {
                        RowAction(
                            label = "打开查件页",
                            color = c.inkSoft,
                            onClick = { openLoginPage(JD_CHECK_URL) },
                        )
                    },
                ) {
                    Text(
                        text = "已使用「$authLabel」的登录态开启后台自动同步，系统会在后台及下拉刷新时自动获取最新京东快递与取件码，无需停留网页手动抓取。",
                        style = Type.meta,
                        color = c.inkSoft,
                    )
                }
            }
        }

        item(key = "accounts-head") {
            SectionLabel("已保存京东账号", trailing = "${accounts.size} 个")
        }
        item(key = "accounts-card") {
            StandaloneCard {
                if (accounts.isEmpty()) {
                    Text(
                        text = "暂无已保存账号。完成上方 H5 登录后自动保存并启用后台同步。",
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
                        JdAccountRow(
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
                    label = if (busy) "正在后台同步…" else "立即同步京东快递",
                    onClick = {
                        val auth = JdAuth.from(JdCookies.collect(cookieManager))
                        if (auth.hasLogin) {
                            syncAccountNow(auth, "手动触发")
                        } else {
                            resultText = "尚未检测到登录态，请先在上方完成京东登录。"
                            resultTone = Tone.DANGER
                        }
                    },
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
            message = "删除京东账号「$label」的登录凭证与已采集包裹？该操作不可撤销。",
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
private fun JdAccountRow(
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
                text = "${JdCredential.count(row.token)} 个 cookie · 更新 ${fmt.format(Date(row.updatedAt))}",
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
