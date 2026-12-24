package com.crola.pickup.standalone.douyin

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.view.MotionEvent
import android.webkit.CookieManager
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.crola.pickup.model.Apps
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
    val profileManager = remember(web) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(web, "parceldock_douyin")
            WebViewCompat.getProfile(web).cookieManager
        } else null
    }
    val isolated = profileManager != null
    val loginManager = profileManager ?: CookieManager.getInstance()

    var accounts by remember { mutableStateOf<List<CredentialRow>>(emptyList()) }
    var active by remember { mutableStateOf<DouyinAuth?>(null) }
    var showLoginWeb by remember { mutableStateOf(false) }
    var loginExpired by remember { mutableStateOf(false) }
    var resultText by remember { mutableStateOf("正在检查本机已保存的抖音商城账号…") }
    var resultTone by remember { mutableStateOf(Tone.NEUTRAL) }
    var busy by remember { mutableStateOf(true) }
    var refreshingAll by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<CredentialRow?>(null) }
    val currentUid = active?.uid.orEmpty()
    val authLabel = active?.label.orEmpty()
    val loggedIn = active != null && !loginExpired

    fun reloadAccounts() {
        scope.launch {
            accounts = withContext(Dispatchers.IO) {
                runCatching { PickupDb.get(app).credentials(Apps.DOUYIN) }.getOrDefault(emptyList())
            }
        }
    }

    fun syncAccountNow(auth: DouyinAuth, fromLogin: Boolean = false) {
        if (!auth.hasLogin || busy || refreshingAll) return
        busy = true
        active = auth
        loginExpired = false
        if (showLoginWeb) {
            showLoginWeb = false
            web.stopLoading()
        }
        resultText = "正在同步抖音商城订单与快递物流…"
        resultTone = Tone.NEUTRAL
        scope.launch {
            try {
                val (outcome, written) = withContext(Dispatchers.IO) {
                    val out = DouyinFetcher.fetch(auth)
                    if (out.needsRelogin) return@withContext out to 0
                    val db = PickupDb.get(app)
                    if (!fromLogin && (out.auth.uid != auth.uid ||
                            db.credentials(Apps.DOUYIN).none { it.uid == auth.uid })) {
                        return@withContext out.copy(
                            ok = false, auth = auth, parcels = emptyList(), needsRelogin = true,
                            message = "账号已变更，请重新选择账号或登录。",
                        ) to 0
                    }
                    if (out.auth.hasLogin && (fromLogin || out.ok)) {
                        val now = System.currentTimeMillis()
                        db.upsertCredential(
                            Apps.DOUYIN, out.auth.uid, DouyinCredential.snapshot(out.auth.cookies),
                            DouyinCredential.KIND_DOUYIN_COOKIE, now,
                        )
                        db.upsertAccount(Apps.DOUYIN, out.auth.uid, out.auth.label, "", now)
                    }
                    val count = if (out.ok && out.parcels.isNotEmpty()) db.upsertParcels(out.parcels) else 0
                    if (out.ok || fromLogin) IngestHandler.notifyDataChanged(app)
                    out to count
                }
                active = outcome.auth
                loginExpired = outcome.needsRelogin
                resultText = outcome.message
                resultTone = if (outcome.ok) Tone.SUCCESS else Tone.DANGER
                if (written > 0) {
                    Toast.makeText(context, "已同步 $written 条抖音商城包裹", Toast.LENGTH_SHORT).show()
                }
                reloadAccounts()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                resultText = "同步未完成，请稍后重试。"
                resultTone = Tone.DANGER
            } finally {
                busy = false
            }
        }
    }

    fun checkLogin() {
        if (!showLoginWeb || busy || refreshingAll) return
        val auth = DouyinAuth.from(DouyinCookies.collect(loginManager))
        if (auth.hasLogin) syncAccountNow(auth, fromLogin = true)
    }

    fun openLoginPage(reset: Boolean = false) {
        if (busy || refreshingAll) return
        active = null
        loginExpired = false
        showLoginWeb = false
        web.stopLoading()
        fun load() {
            showLoginWeb = true
            resultText = "请在此页登录抖音商城。登录成功后自动同步，已保存账号可直接切换。"
            resultTone = Tone.NEUTRAL
            web.loadUrl(DY_LOGIN_URL)
        }
        if (reset && isolated) {
            // Clear only this profile. Never clear the shared WebView jar on older devices.
            busy = true
            loginManager.removeAllCookies {
                scope.launch {
                    loginManager.flush()
                    busy = false
                    load()
                }
            }
        } else load()
    }

    fun switchToAccount(row: CredentialRow) {
        if (busy || refreshingAll) return
        val auth = DouyinCredential.savedAccount(row)
        if (auth != null) {
            syncAccountNow(auth)
        } else {
            resultText = "账号信息不完整，请重新登录或选择其他已保存账号。"
            resultTone = Tone.DANGER
        }
    }

    fun deleteAccount(row: CredentialRow) {
        if (busy || refreshingAll) return
        busy = true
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
            busy = false
            if (err == null && currentUid == row.uid) {
                active = null
                loginExpired = false
                if (isolated) loginManager.removeAllCookies(null)
            }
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

    data class AccountResult(val row: CredentialRow, val error: String? = null, val relogin: Boolean = false)

    fun refreshAllAccounts() {
        if (busy || refreshingAll || accounts.isEmpty()) return
        val rows = accounts
        refreshingAll = true
        resultText = "正在刷新 ${rows.size} 个抖音商城账号…"
        resultTone = Tone.NEUTRAL
        scope.launch {
            try {
                val results = withContext(Dispatchers.IO) {
                    val db = PickupDb.get(app)
                    rows.map { row ->
                        val auth = DouyinCredential.savedAccount(row)
                        val out = auth?.let { runCatching { DouyinFetcher.fetch(it) }.getOrNull() }
                        when {
                            auth == null -> AccountResult(row, "登录信息不完整，请重新登录", true)
                            out == null -> AccountResult(row, "请求未完成，请稍后重试")
                            out.auth.uid != row.uid || out.needsRelogin -> AccountResult(row, "请重新登录", true)
                            !out.ok -> AccountResult(row, out.message)
                            db.credentials(Apps.DOUYIN).none { it.uid == row.uid } -> AccountResult(row, "账号已移除", true)
                            else -> {
                                if (out.parcels.isNotEmpty()) db.upsertParcels(out.parcels)
                                AccountResult(row)
                            }
                        }
                    }.also { IngestHandler.notifyDataChanged(app) }
                }
                val failures = results.filter { it.error != null }
                results.firstOrNull { it.row.uid == currentUid }?.let {
                    if (it.error == null || it.relogin) loginExpired = it.relogin
                }
                resultText = buildString {
                    append("已同步 ${rows.size - failures.size} / ${rows.size} 个抖音商城账号")
                    for ((row, error) in failures) append("\n${row.label.ifBlank { "抖音账号" }} · $error")
                }
                resultTone = if (failures.isEmpty()) Tone.SUCCESS else Tone.DANGER
                reloadAccounts()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                resultText = "刷新未完成，请稍后重试。"
                resultTone = Tone.DANGER
            } finally {
                refreshingAll = false
            }
        }
    }

    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, showLoginWeb, busy, refreshingAll) {
        if (!showLoginWeb || busy || refreshingAll) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (showLoginWeb) {
                delay(1_000L)
                checkLogin()
            }
        }
    }

    DisposableEffect(web) {
        val cm = loginManager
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
            allowContentAccess = false
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = DY_MOBILE_UA
        }
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean =
                !request?.url?.scheme.equals("https", ignoreCase = true)

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                cm.flush()
                if (!showLoginWeb || url == "about:blank") return
                if (url != null && url.contains("douyin.com/login_page")) {
                    view?.evaluateJavascript(DY_LAYOUT_POLISH_JS, null)
                    view?.postDelayed({ view.evaluateJavascript(DY_LAYOUT_POLISH_JS, null) }, 500L)
                    view?.postDelayed({ view.evaluateJavascript(DY_LAYOUT_POLISH_JS, null) }, 1400L)
                }
                checkLogin()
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
        val rows = withContext(Dispatchers.IO) {
            runCatching { PickupDb.get(app).credentials(Apps.DOUYIN) }.getOrDefault(emptyList())
        }
        withContext(Dispatchers.Main.immediate) {
            accounts = rows
            busy = false
            val saved = DouyinCredential.firstAvailable(rows)
            if (saved != null) syncAccountNow(saved) else openLoginPage(reset = true)
        }
    }

    StandalonePage(
        title = "内置直取 · 抖音商城",
        subtitle = when {
            loginExpired -> "需要重新登录"
            loggedIn -> "当前账号 · $authLabel"
            else -> "抖音商城网页登录"
        },
        onBack = onBack,
        trailing = {
            if (isolated && !busy && !refreshingAll) {
                RowAction(label = "清除网页登录", color = c.inkSoft, onClick = { openLoginPage(reset = true) })
            }
        },
    ) {
        item(key = "session") {
            StandaloneCard(modifier = Modifier.padding(top = 4.dp), title = "同步状态") {
                Notice(text = resultText, tone = resultTone)
                if (!showLoginWeb && !busy && !refreshingAll && !loggedIn) {
                    Spacer(Modifier.height(10.dp))
                    ActionButton(
                        label = if (loginExpired) "重新登录抖音商城" else "登录抖音商城",
                        onClick = { openLoginPage(reset = true) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        item(key = "web") {
            if (showLoginWeb) {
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
                        text = if (isolated) "此登录页与淘宝、拼多多分开。登录成功后自动同步，之后可复用已保存账号。"
                            else "当前系统 WebView 不支持独立登录。换号时请在网页内切换账号，或更新系统 WebView。",
                        style = Type.caption,
                        color = c.inkFaint,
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
                            enabled = !busy && !refreshingAll,
                            onSwitch = { switchToAccount(row) },
                            onDelete = { if (!busy && !refreshingAll) pendingDelete = row },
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
                        label = "登录其他账号",
                        onClick = { openLoginPage(reset = true) },
                        enabled = !busy && !refreshingAll,
                        primary = false,
                        modifier = Modifier.weight(1f),
                    )
                    ActionButton(
                        label = if (refreshingAll) "刷新中…" else "刷新全部账号",
                        onClick = { refreshAllAccounts() },
                        primary = false,
                        enabled = !busy && !refreshingAll && accounts.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                    )
                }
                ActionButton(
                    label = if (busy) "正在处理…" else "立即同步抖音商城快递",
                    onClick = { active?.let { syncAccountNow(it) } },
                    enabled = loggedIn && !busy && !refreshingAll,
                    modifier = Modifier.fillMaxWidth(),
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
    enabled: Boolean,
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
                text = "更新于 ${fmt.format(Date(row.updatedAt))}",
                style = Type.caption,
                color = c.inkFaint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        RowAction(label = "切换", color = c.accent, onClick = onSwitch, enabled = enabled)
        Spacer(Modifier.width(6.dp))
        RowAction(label = "删除", color = c.danger, onClick = onDelete, enabled = enabled)
    }
}
