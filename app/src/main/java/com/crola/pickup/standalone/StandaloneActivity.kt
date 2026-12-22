package com.crola.pickup.standalone

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.webkit.CookieManager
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
import com.crola.pickup.standalone.cainiao.CainiaoCookies
import com.crola.pickup.standalone.cainiao.CainiaoCredential
import com.crola.pickup.standalone.cainiao.CainiaoFetcher
import com.crola.pickup.standalone.cainiao.CainiaoOutbound
import com.crola.pickup.standalone.cainiao.TaobaoAuth
import com.crola.pickup.store.CredentialRow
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
 * 「内置直取」实验入口（菜鸟，多账号版；Compose，套用主 App 设计体系）。
 *
 *  - WebView 登录淘宝，登录态（unb）出现后把整份 taobao cookie 快照存到 PickupDb.credentials
 *  - 「已保存账号」列表：切换（清 jar → 写入快照 → flush）、删除（凭证 + 账号行，带确认）
 *  - 「切换账号」：清 jar 后重新登录另一个淘宝号
 *  - 「刷新全部账号」：逐快照调 CainiaoFetcher，不覆盖已有非空数据
 *  - 「我已登录，获取」：对当前 WebView 会话做同样的拉取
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
private const val LOG_TAG = "PickupStandalone"

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CainiaoStandaloneScreen(app: Context, onBack: () -> Unit) {
    val c = Tokens.colors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val web = remember { WebView(context) }

    var accounts by remember { mutableStateOf<List<CredentialRow>>(emptyList()) }
    var loggedIn by remember { mutableStateOf(false) }
    var authLabel by remember { mutableStateOf("") }
    var currentUid by remember { mutableStateOf("") }
    var cookieSummary by remember { mutableStateOf("") }
    var cookieNames by remember { mutableStateOf("无") }
    var resultText by remember {
        mutableStateOf("登录成功后会自动保存该账号的 cookie 快照；「刷新全部账号」逐个拉计数/包裹。v1 实验功能。")
    }
    var resultTone by remember { mutableStateOf(Tone.NEUTRAL) }
    var busy by remember { mutableStateOf(false) }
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

    fun saveSessionIfNeeded(auth: TaobaoAuth) {
        if (!auth.hasLogin) return
        if (lastSavedUid[0] == auth.uid && accounts.any { it.uid == auth.uid }) return
        val snapshot = CainiaoCredential.snapshot(auth.cookies)
        val now = System.currentTimeMillis()
        scope.launch {
            withContext(Dispatchers.IO) {
                try {
                    val db = PickupDb.get(app)
                    db.upsertCredential("cainiao", auth.uid, snapshot, CainiaoCredential.KIND_TAOBAO_COOKIE, now)
                    db.upsertAccount("cainiao", auth.uid, auth.label, "", now)
                    lastSavedUid[0] = auth.uid
                    Log.d(LOG_TAG, "credential saved uid=${auth.uid} label=${auth.label} cookies=${auth.cookies.size}")
                    // Automatically fetch Cainiao outbound barcode right after login.
                    runCatching { CainiaoOutbound.fetchIdentityCode(app, preferredUid = auth.uid, allowBrokerFallback = false) }
                } catch (_: Throwable) {
                }
            }
            reloadAccounts()
        }
    }

    fun refreshSessionStatus(persist: Boolean) {
        val cookies = CainiaoCookies.collect()
        val auth = TaobaoAuth.from(cookies)
        loggedIn = auth.hasLogin
        authLabel = if (auth.hasLogin) auth.label else ""
        currentUid = cookies["unb"].orEmpty()
        cookieSummary = CainiaoCookies.summary(cookies)
        cookieNames = cookies.keys.sorted().joinToString(", ").ifEmpty { "无" }
        if (persist) saveSessionIfNeeded(auth)
        reloadAccounts()
    }

    fun clearLogin() {
        CainiaoCredential.clear {
            scope.launch {
                web.loadUrl(LOGIN_URL)
                resultText = "已清除 WebView 登录态（已保存的账号快照不受影响）。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(persist = false)
            }
        }
    }

    fun switchToNewLogin() {
        CainiaoCredential.clear {
            scope.launch {
                lastSavedUid[0] = null
                web.loadUrl(LOGIN_URL)
                resultText = "已清空当前登录态，请登录另一个淘宝账号；登录成功会自动保存为新账号。"
                resultTone = Tone.NEUTRAL
                refreshSessionStatus(persist = false)
            }
        }
    }

    fun switchToAccount(row: CredentialRow) {
        val cookies = CainiaoCredential.parse(row.token)
        if (cookies.isEmpty()) {
            resultText = "该账号快照为空（${row.uid}），无法切换。"
            resultTone = Tone.DANGER
            return
        }
        lastSavedUid[0] = row.uid
        CainiaoCredential.replaceAll(cookies) {
            scope.launch {
                web.loadUrl("https://www.taobao.com/")
                resultText = "已切换到 ${row.label.ifEmpty { row.uid }}（${cookies.size} 个 cookie）。"
                resultTone = Tone.SUCCESS
                refreshSessionStatus(persist = false)
                withContext(Dispatchers.IO) {
                    runCatching {
                        CainiaoOutbound.fetchIdentityCode(
                            ctx = app,
                            preferredUid = row.uid,
                            allowBrokerFallback = false,
                        )
                    }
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
        if (busy) return
        busy = true
        val auth = TaobaoAuth.from(CainiaoCookies.collect())
        refreshSessionStatus(persist = false)
        resultText = buildString {
            append("正在读取 cookie 并发起 MTOP 请求…\n")
            append("账号 uid=").append(auth.uid)
            append("，登录态=").append(if (auth.hasLogin) "有" else "无（仍会验证协议层）")
        }
        resultTone = Tone.NEUTRAL
        scope.launch {
            val (outcome, written, dbError) = withContext(Dispatchers.IO) {
                // 先把当前 WebView 会话落库（同旧版 forceSaveCurrentSession）。
                if (auth.hasLogin) {
                    try {
                        val db = PickupDb.get(app)
                        val now = System.currentTimeMillis()
                        db.upsertCredential(
                            "cainiao", auth.uid, CainiaoCredential.snapshot(auth.cookies),
                            CainiaoCredential.KIND_TAOBAO_COOKIE, now,
                        )
                        db.upsertAccount("cainiao", auth.uid, auth.label, "", now)
                        lastSavedUid[0] = auth.uid
                    } catch (_: Throwable) {
                    }
                }
                val outcome = try {
                    CainiaoFetcher.fetch(auth)
                } catch (_: Throwable) {
                    null
                }
                var written = 0
                var dbError: String? = null
                if (outcome != null) {
                    try {
                        val db = PickupDb.get(app)
                        val now = System.currentTimeMillis()
                        if (outcome.auth.hasLogin) {
                            db.upsertAccount("cainiao", outcome.auth.uid, outcome.auth.label, "", now)
                            runCatching {
                                CainiaoOutbound.fetchIdentityCode(
                                    ctx = app,
                                    preferredUid = outcome.auth.uid,
                                    allowBrokerFallback = false,
                                )
                            }
                        }
                        if (outcome.parcels.isNotEmpty()) {
                            written = db.upsertParcels(outcome.parcels)
                        }
                        if (!outcome.auth.hasLogin && outcome.auth.uid == "web") {
                            db.deleteAccount("cainiao", "web")
                        }
                    } catch (t: Throwable) {
                        dbError = t.message ?: t.javaClass.simpleName
                    }
                }
                Triple(outcome, written, dbError)
            }
            busy = false
            if (outcome == null) {
                resultText = "请求异常，详见 logcat（tag: PickupStandalone）。"
                resultTone = Tone.DANGER
                Toast.makeText(context, "已写入 0 条", Toast.LENGTH_SHORT).show()
                reloadAccounts()
                return@launch
            }
            resultText = buildString {
                append("账号：").append(outcome.auth.uid)
                append("（").append(if (outcome.auth.hasLogin) outcome.auth.label else "未登录").append("）\n")
                append("API：").append(outcome.api).append(" v").append(outcome.version).append("\n")
                append("ret：").append(outcome.ret).append("\n")
                append("协议：").append(outcome.probes.joinToString(" / ")).append("\n")
                if (outcome.sessionCount >= 0) {
                    append("账号包裹计数（user.package.count.query）：")
                        .append(outcome.sessionCount).append(" 件\n")
                }
                if (outcome.listCount >= 0) {
                    append("列表接口返回：").append(outcome.listCount).append(" 件\n")
                }
                if (outcome.error != null) append("异常：").append(outcome.error).append("\n")
                append("解析到包裹：").append(outcome.parcels.size).append(" 条\n")
                append("已写入 DB：").append(written).append(" 条")
                if (dbError != null) append("\n写库异常：").append(dbError)
            }
            resultTone = if (outcome.ok) Tone.SUCCESS else Tone.DANGER
            Toast.makeText(context, "已写入 $written 条", Toast.LENGTH_LONG).show()
            reloadAccounts()
        }
    }

    fun refreshAllAccounts() {
        if (refreshingAll) return
        val rows = accounts
        if (rows.isEmpty()) {
            resultText = "没有已保存账号可刷新。"
            resultTone = Tone.DANGER
            return
        }
        refreshingAll = true
        resultText = "开始刷新 ${rows.size} 个已保存账号（逐个脱机快照调 MTOP）…"
        resultTone = Tone.NEUTRAL
        scope.launch {
            val (lines, totalWritten) = withContext(Dispatchers.IO) {
                val lines = ArrayList<String>()
                var totalWritten = 0
                for (row in rows) {
                    val name = row.label.ifEmpty { row.uid }
                    val cookies = CainiaoCredential.parse(row.token)
                    if (cookies.isEmpty()) {
                        lines.add("$name：快照为空，跳过")
                        continue
                    }
                    val base = TaobaoAuth.from(cookies)
                    val auth = base.copy(
                        uid = row.uid,
                        label = base.label.ifEmpty { row.label },
                        hasLogin = base.hasLogin,
                    )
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
                        if (outcome.auth.hasLogin) {
                            db.upsertAccount("cainiao", outcome.auth.uid, outcome.auth.label, "", now)
                            runCatching {
                                CainiaoOutbound.fetchIdentityCode(
                                    ctx = app,
                                    preferredUid = outcome.auth.uid,
                                    allowBrokerFallback = false,
                                )
                            }
                        }
                        if (outcome.parcels.isNotEmpty()) {
                            written = db.upsertParcels(outcome.parcels)
                            totalWritten += written
                        }
                    } catch (_: Throwable) {
                    }
                    val countText = if (outcome.sessionCount >= 0) "${outcome.sessionCount} 件" else "计数未知"
                    val listText = if (outcome.ok) {
                        "列表 OK，解析 ${outcome.parcels.size} 条"
                    } else {
                        "列表接口不可用（${outcome.ret.take(70)}）"
                    }
                    lines.add("$name：$countText · $listText · 写入 $written 条")
                }
                // Keep Cainiao outbound identity barcode warm directly from saved cookies.
                val idRes = runCatching {
                    CainiaoOutbound.fetchIdentityCode(app, allowBrokerFallback = false)
                }.getOrNull()
                if (idRes != null && idRes.ok) {
                    lines.add("菜鸟出库码：已内置同步")
                }
                lines to totalWritten
            }
            refreshingAll = false
            resultText = buildString {
                append("刷新全部账号完成（${rows.size} 个）：\n")
                lines.forEach { append("· ").append(it).append("\n") }
                append("本次共写入 $totalWritten 条；已有数据未覆盖/未删除。")
            }
            resultTone = Tone.SUCCESS
            Toast.makeText(context, "刷新完成，写入 $totalWritten 条", Toast.LENGTH_LONG).show()
            reloadAccounts()
        }
    }

    // WebView configuration: same settings/client as the pre-Compose version.
    DisposableEffect(web) {
        val cookieManager = CookieManager.getInstance()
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
                refreshSessionStatus(persist = true)
            }
        }
        onDispose {
            runCatching {
                web.loadUrl("about:blank")
                web.destroy()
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
        if (hasSaved) {
            web.loadUrl("about:blank")
            resultText = "已保存账号可直接「刷新全部账号」；需要换号点「切换账号」。"
            resultTone = Tone.NEUTRAL
        } else {
            web.loadUrl(LOGIN_URL)
        }
        refreshSessionStatus(persist = false)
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
                Notice(
                    text = if (loggedIn) "已检测到登录态：$authLabel" else "尚未检测到登录态（unb 缺失）",
                    tone = if (loggedIn) Tone.SUCCESS else Tone.NEUTRAL,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "关键 cookie：${cookieSummary.ifEmpty { "—" }}",
                    style = Type.monoSmall,
                    color = c.inkSoft,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "当前 cookie 名：$cookieNames",
                    style = Type.caption,
                    color = c.inkFaint,
                )
            }
        }

        item(key = "web") {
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
                    text = "登录成功后会自动保存该账号的 cookie 快照；「刷新全部账号」逐个拉计数/包裹。v1 实验功能。",
                    style = Type.caption,
                    color = c.inkFaint,
                )
            }
        }

        item(key = "accounts-head") {
            SectionLabel("已保存账号", trailing = "${accounts.size} 个")
        }
        item(key = "accounts-card") {
            StandaloneCard(title = "已保存账号（${accounts.size}）· 当前：${currentUid.ifEmpty { "未登录" }}") {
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
                    label = if (busy) "正在获取…" else "我已登录，获取快递/取件码",
                    onClick = { startFetch() },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        item(key = "result") {
            StandaloneCard(modifier = Modifier.padding(top = 12.dp), title = "结果") {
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
                text = "（${row.uid}）· ${CainiaoCredential.count(row.token)} 个 cookie · 更新 ${fmt.format(Date(row.updatedAt))}",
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
