package com.crola.pickup.standalone.douyin

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.view.MotionEvent
import android.webkit.ConsoleMessage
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
 * 「内置直取 · 抖音商城」多账号 H5 登录与后台自动同步入口（Compose，与菜鸟/拼多多/京东统一风格）。
 *
 *  - 使用抖音官方独立登录页 `https://www.douyin.com/login_page` 搭配标准移动浏览器 UA，
 *    原生触发 H5 单列移动端登录面板（283px 居中自适应，支持缩放与内部滚动，不裁切、不白屏）；
 *  - 登录成功后 1 秒内自动检测 Cookie、解析昵称/UID 并持久化凭证，随即收起登录框并在后台自动同步
 *    订单、快递物流与取件码，无需任何手动抓取操作。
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

private const val DY_LOGIN_URL = "https://www.douyin.com/login_page?service=https%3A%2F%2Fwww.douyin.com%2F"
private const val DY_LOG_TAG = "DouyinStandalone"
// Standard Android Mobile Chrome UA activates Douyin login_page's native single-column H5 panel
// (`isH5 = /Mobi|Android|iPhone/i.test(navigator.userAgent)` -> `douyin_login_comp_h5_panel`, 283px wide)
// instead of the 726px two-column desktop modal that clips on phone screens.
private const val DY_MOBILE_UA =
    "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

// Unlocks scrolling/zooming and eliminates Douyin login_page's `body { height: 100vh; display: flex; align-items: center }`
// rule which otherwise pushes the top of the H5 login card above y=0 (unreachable by scroll).
private const val DY_LAYOUT_POLISH_JS = """
(function(){
  try {
    var vp = document.querySelector('meta[name="viewport"]');
    if (vp) {
      vp.setAttribute('content', 'width=device-width,initial-scale=1,minimum-scale=0.5,maximum-scale=2.0,user-scalable=yes');
    }
    var css =
      'html,body{display:block!important;position:static!important;height:auto!important;min-height:100%!important;width:100%!important;margin:0!important;padding:0!important;background:#ffffff!important;overflow-x:hidden!important;overflow-y:auto!important;-webkit-overflow-scrolling:touch!important;align-items:flex-start!important;justify-content:flex-start!important;}' +
      '#root{display:block!important;position:static!important;width:100%!important;height:auto!important;min-height:100%!important;margin:0!important;padding:12px 8px 28px!important;box-sizing:border-box!important;background:#ffffff!important;transform:none!important;}' +
      '#douyin_login_comp_h5_panel{position:relative!important;top:0!important;left:0!important;right:auto!important;bottom:auto!important;transform:none!important;margin:0 auto!important;width:min(320px,100%)!important;max-width:100%!important;height:auto!important;box-shadow:none!important;}';
    var st = document.getElementById('__pd_dy_style');
    if (!st) {
      st = document.createElement('style');
      st.id = '__pd_dy_style';
      st.textContent = css;
      (document.head || document.documentElement).appendChild(st);
    }
    var panel = document.getElementById('douyin_login_comp_h5_panel')
      || document.getElementById('douyin_login_comp_tab_panel')
      || document.getElementById('douyin_login_comp_flat_panel');
    if (panel) {
      var cur = panel.parentElement;
      while (cur && cur !== document.body && cur !== document.documentElement) {
        var cs = window.getComputedStyle(cur);
        if (cs.position === 'fixed' || cs.position === 'absolute') {
          cur.style.setProperty('position', 'relative', 'important');
          cur.style.setProperty('top', '0', 'important');
          cur.style.setProperty('left', '0', 'important');
        }
        if (cs.transform && cs.transform !== 'none') {
          cur.style.setProperty('transform', 'none', 'important');
        }
        if (cs.alignItems === 'center' || cs.display === 'flex') {
          cur.style.setProperty('display', 'block', 'important');
          cur.style.setProperty('height', 'auto', 'important');
        }
        cur.style.setProperty('overflow', 'visible', 'important');
        cur = cur.parentElement;
      }
      var r = panel.getBoundingClientRect();
      var vh = window.innerHeight || 480;
      var rootEl = document.getElementById('root');
      if (rootEl && r.height > 40) {
        var idealTop = Math.max(12, Math.floor((vh - r.height) / 2));
        rootEl.style.setProperty('padding-top', idealTop + 'px', 'important');
      }
      var r2 = panel.getBoundingClientRect();
      if (r2.top < 4) {
        var extra = Math.ceil(12 - r2.top);
        panel.style.setProperty('margin-top', extra + 'px', 'important');
      }
      window.scrollTo(0, 0);
      if (!window.__pdDyRectLogged) {
        window.__pdDyRectLogged = true;
        var r3 = panel.getBoundingClientRect();
        console.log('__PD_DY_RECT__ ' + panel.id + ' top=' + Math.round(r3.top) + ' left=' + Math.round(r3.left) + ' w=' + Math.round(r3.width) + ' h=' + Math.round(r3.height) + ' vw=' + window.innerWidth + ' vh=' + vh);
      }
    }
  } catch(e) {}
})();
"""

@SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
@Composable
private fun DouyinStandaloneScreen(app: Context, onBack: () -> Unit) {
    val c = Tokens.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val web = remember { WebView(context) }

    var accounts by remember { mutableStateOf<List<CredentialRow>>(emptyList()) }
    var loggedIn by remember { mutableStateOf(false) }
    var showLoginWeb by remember { mutableStateOf(true) }
    var authLabel by remember { mutableStateOf("") }
    var currentUid by remember { mutableStateOf("") }
    var cookieSummary by remember { mutableStateOf("") }
    var resultText by remember {
        mutableStateOf("完成抖音 H5 登录后自动保存凭证并在后台自动同步订单物流与取件码；支持多账号切换与定期自动刷新。")
    }
    var resultTone by remember { mutableStateOf(Tone.NEUTRAL) }
    var busy by remember { mutableStateOf(false) }
    var refreshingAll by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<CredentialRow?>(null) }
    val lastSyncedUid = remember { arrayOfNulls<String>(1) }

    fun reloadAccounts() {
        scope.launch {
            accounts = withContext(Dispatchers.IO) {
                runCatching { PickupDb.get(app).credentials(Apps.DOUYIN) }.getOrDefault(emptyList())
            }
        }
    }

    /** Persists login state and immediately runs background API sync for orders, logistics & pickup codes. */
    fun syncAccountNow(auth: DouyinAuth, triggerReason: String) {
        if (!auth.hasLogin || busy) return
        busy = true
        resultText = "$triggerReason：正在自动拉取抖音商城订单与快递物流…"
        resultTone = Tone.NEUTRAL
        scope.launch {
            val (outcome, written) = withContext(Dispatchers.IO) {
                DouyinCredential.apply(auth.cookies)
                val out = runCatching { DouyinFetcher.fetch(auth) }.getOrNull()
                var count = 0
                if (out != null) {
                    val db = PickupDb.get(app)
                    val now = System.currentTimeMillis()
                    if (out.auth.hasLogin) {
                        if (out.auth.uid != auth.uid && auth.uid.isNotEmpty()) {
                            db.mergeAccount(Apps.DOUYIN, auth.uid, out.auth.uid)
                            db.deleteCredential(Apps.DOUYIN, auth.uid)
                            db.deleteAccount(Apps.DOUYIN, auth.uid)
                        }
                        db.upsertCredential(
                            Apps.DOUYIN,
                            out.auth.uid,
                            DouyinCredential.snapshot(out.auth.cookies),
                            DouyinCredential.KIND_DOUYIN_COOKIE,
                            now,
                        )
                        db.upsertAccount(Apps.DOUYIN, out.auth.uid, out.auth.label, "", now)
                        lastSyncedUid[0] = out.auth.uid
                    }
                    if (out.parcels.isNotEmpty()) {
                        count = runCatching { db.upsertParcels(out.parcels) }.getOrDefault(0)
                    }
                    IngestHandler.notifyDataChanged(app)
                    AutoFetch.onCredentialCaptured(app)
                }
                out to count
            }
            busy = false
            if (outcome == null) {
                resultText = "同步异常，请稍后点击「立即同步」重试。"
                resultTone = Tone.DANGER
            } else {
                currentUid = outcome.auth.uid
                authLabel = outcome.auth.label
                loggedIn = outcome.auth.hasLogin
                if (outcome.auth.hasLogin) {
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
                    Toast.makeText(context, "已自动同步 $written 条抖音商城包裹", Toast.LENGTH_SHORT).show()
                }
            }
            reloadAccounts()
        }
    }

    fun refreshSessionStatus(autoSyncIfNew: Boolean) {
        val cookies = DouyinCookies.collect()
        val auth = DouyinAuth.from(cookies, currentUid, authLabel)
        loggedIn = auth.hasLogin
        if (auth.hasLogin) {
            if (authLabel.isEmpty()) authLabel = auth.label
            if (currentUid.isEmpty()) currentUid = auth.uid
        } else {
            authLabel = ""
            currentUid = ""
        }
        cookieSummary = DouyinCookies.summary(cookies)
        if (autoSyncIfNew && auth.hasLogin && lastSyncedUid[0] != auth.uid) {
            lastSyncedUid[0] = auth.uid
            showLoginWeb = false
            syncAccountNow(auth, "已检测到抖音登录态")
        }
        reloadAccounts()
    }

    fun openLoginPage() {
        showLoginWeb = true
        web.loadUrl(DY_LOGIN_URL)
    }

    fun clearLogin() {
        DouyinCredential.clear {
            scope.launch {
                lastSyncedUid[0] = null
                loggedIn = false
                authLabel = ""
                currentUid = ""
                openLoginPage()
                resultText = "已清除当前 WebView 登录态（已保存的账号快照不受影响）。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(autoSyncIfNew = false)
            }
        }
    }

    fun switchToNewLogin() {
        DouyinCredential.clear {
            scope.launch {
                lastSyncedUid[0] = null
                loggedIn = false
                authLabel = ""
                currentUid = ""
                openLoginPage()
                resultText = "已清空当前登录态，请在上方登录另一个抖音账号；登录成功后自动保存并同步。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(autoSyncIfNew = false)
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
        lastSyncedUid[0] = row.uid
        currentUid = row.uid
        authLabel = row.label.ifEmpty { row.uid }
        showLoginWeb = false
        DouyinCredential.replaceAll(cookies) {
            scope.launch {
                refreshSessionStatus(autoSyncIfNew = false)
                syncAccountNow(DouyinAuth.from(cookies, row.uid, row.label), "已切换到 ${row.label.ifEmpty { row.uid }}")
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
            if (lastSyncedUid[0] == row.uid) lastSyncedUid[0] = null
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

    fun refreshAllAccounts() {
        if (refreshingAll) return
        val rows = accounts
        if (rows.isEmpty()) {
            resultText = "没有已保存的抖音账号。"
            resultTone = Tone.DANGER
            return
        }
        refreshingAll = true
        resultText = "正在后台刷新 ${rows.size} 个抖音账号的快递物流…"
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
                append("后台刷新完成（${rows.size} 个账号）：\n")
                lines.forEach { append("· ").append(it).append("\n") }
                append("共写入 $totalWritten 条。")
            }
            resultTone = if (totalWritten > 0) Tone.SUCCESS else Tone.INFO
            reloadAccounts()
        }
    }

    // Background 1s cookie watcher while not yet logged in so AJAX login on login_page
    // saves credentials & kicks off automatic order/logistics sync immediately.
    LaunchedEffect(loggedIn) {
        if (!loggedIn) {
            while (!loggedIn) {
                delay(1000L)
                val cookies = DouyinCookies.collect()
                val auth = DouyinAuth.from(cookies)
                if (auth.hasLogin) {
                    refreshSessionStatus(autoSyncIfNew = true)
                    break
                }
            }
        }
    }

    DisposableEffect(web) {
        val cm = CookieManager.getInstance()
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
            userAgentString = DY_MOBILE_UA
        }
        H5ResponseBridge.attach(
            web = web,
            onJsonResponse = { _, body ->
                if (body.contains("user_id") || body.contains("session") || body.contains("order_id") || body.contains("tracking")) {
                    cm.flush()
                    web.post { refreshSessionStatus(autoSyncIfNew = true) }
                }
            },
        )
        web.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                val msg = cm?.message().orEmpty()
                if (msg.startsWith("__PD_DY_RECT__")) {
                    Log.d(DY_LOG_TAG, msg)
                }
                return super.onConsoleMessage(cm)
            }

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
                if (url != null && url.contains("douyin.com/login_page")) {
                    view?.evaluateJavascript(DY_LAYOUT_POLISH_JS, null)
                    view?.postDelayed({ view.evaluateJavascript(DY_LAYOUT_POLISH_JS, null) }, 500L)
                    view?.postDelayed({ view.evaluateJavascript(DY_LAYOUT_POLISH_JS, null) }, 1400L)
                }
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

    LaunchedEffect(web) {
        val savedRows = withContext(Dispatchers.IO) {
            runCatching { PickupDb.get(app).credentials(Apps.DOUYIN) }.getOrDefault(emptyList())
        }
        accounts = savedRows
        if (savedRows.isNotEmpty()) {
            val first = savedRows.first()
            currentUid = first.uid
            authLabel = first.label.ifEmpty { first.uid }
            lastSyncedUid[0] = first.uid
            showLoginWeb = false
            val firstCookies = DouyinCredential.parse(first.token)
            if (firstCookies.isNotEmpty()) {
                DouyinCredential.apply(firstCookies)
            }
            refreshSessionStatus(autoSyncIfNew = false)
            val auth = DouyinAuth.from(firstCookies, first.uid, first.label)
            if (auth.hasLogin) syncAccountNow(auth, "已连接抖音账号")
        } else {
            openLoginPage()
            refreshSessionStatus(autoSyncIfNew = false)
        }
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
                    text = if (loggedIn) "已检测到抖音登录态：$authLabel（后台自动同步已开启）" else "尚未检测到抖音登录态（请在下方完成登录）",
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
                    title = "抖音账号登录",
                    trailing = {
                        RowAction(
                            label = "刷新页面",
                            color = c.inkSoft,
                            onClick = { web.loadUrl(DY_LOGIN_URL) },
                        )
                    },
                ) {
                    val webShape = RoundedCornerShape(Radius.plate)
                    AndroidView(
                        factory = { web },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(480.dp)
                            .clip(webShape)
                            .border(1.dp, c.hairline, webShape),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "支持手机验证码与密码登录（框内可自由滑动与缩放）；登录成功后自动保存凭证并在后台自动拉取抖音商城快递与取件码。",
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
                            label = "重新登录",
                            color = c.inkSoft,
                            onClick = { openLoginPage() },
                        )
                    },
                ) {
                    Text(
                        text = "已使用「$authLabel」的登录态开启后台自动同步，系统会在后台及下拉刷新时自动获取最新抖音商城快递物流与取件码，无需打开网页手动抓取。",
                        style = Type.meta,
                        color = c.inkSoft,
                    )
                }
            }
        }

        item(key = "accounts-head") {
            SectionLabel("已保存抖音账号", trailing = "${accounts.size} 个")
        }
        item(key = "accounts-card") {
            StandaloneCard {
                if (accounts.isEmpty()) {
                    Text(
                        text = "暂无已保存账号。完成上方登录后自动保存并启用后台同步。",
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
                    label = if (busy) "正在后台同步…" else "立即同步抖音商城快递",
                    onClick = {
                        val auth = DouyinAuth.from(DouyinCookies.collect(), currentUid, authLabel)
                        if (auth.hasLogin) {
                            syncAccountNow(auth, "手动触发")
                        } else {
                            resultText = "尚未检测到登录态，请先在上方完成抖音登录。"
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
