package com.crola.pickup.core

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import com.crola.pickup.model.Apps
import java.lang.ref.WeakReference

/**
 * Optional foreground assistant, registered through the module's existing application callback.
 * Operates only on visible native search/add controls. Never submits a login, challenge or form
 * belonging to another screen. Does nothing until a signed, time-limited request arrives.
 */
internal object CainiaoImportUi : Application.ActivityLifecycleCallbacks {
    private val main = Handler(Looper.getMainLooper())
    private var foreground = WeakReference<Activity>(null)
    private var installed = false
    private var session: Session? = null
    private var lastId = ""
    private class Session(val id: String, val tn: String, val reply: ResultReceiver, val until: Long) {
        var searched = false
        var entered = false
        var opened = false
        var checking = false
        var observeUntil = 0L
        var approveUntil = 0L
        var expectedButton: WeakReference<View>? = null
    }

    fun attach(ctx: Context) {
        val app = ctx as? Application ?: return
        if (installed || app.packageName != Apps.PKG_CAINIAO || Application.getProcessName() != app.packageName) return
        StoreClient.registerModuleReceiver(app, object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != ImportProtocol.ACTION || intent.`package` != Apps.PKG_CAINIAO) return
                runCatching { command(intent) }
            }
        }, IntentFilter(ImportProtocol.ACTION))
        app.registerActivityLifecycleCallbacks(this)
        installed = true
    }

    @Suppress("DEPRECATION")
    private fun command(intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        val now = SystemClock.elapsedRealtime()
        val until = intent.getLongExtra("until", 0L)
        if (until - now !in 1..30_000L) return
        val reply = intent.getParcelableExtra<ResultReceiver>("reply") ?: return
        when (intent.getIntExtra("stage", 0)) {
            ImportProtocol.PROBE -> reply.send(ImportProtocol.CONNECTED, null)
            ImportProtocol.BEGIN -> {
                if (session != null || id == lastId) return
                val tn = intent.getStringExtra("tracking") ?: return
                if (tn.isEmpty() || tn != ParcelFields.tracking(tn)) return
                lastId = id
                session = Session(id, tn, reply, until)
                reply.send(ImportProtocol.ACTIVE, null)
                main.post(tick)
            }
            ImportProtocol.CANCEL -> if (session?.id == id) finish(ImportProtocol.STOPPED)
            ImportProtocol.APPROVE -> session?.takeIf { it.id == id && it.checking }?.let {
                it.approveUntil = now + 900L
            }
        }
    }

    private fun finish(status: Int, code: String = "") {
        val current = session ?: return
        session = null
        main.removeCallbacks(tick)
        val data = if (status == ImportProtocol.CODE) Bundle().apply { putString("code", code) } else null
        current.reply.send(status, data)
    }

    private val tick = object : Runnable {
        override fun run() {
            val job = session ?: return
            runCatching {
                val now = SystemClock.elapsedRealtime()
                if (job.observeUntil > 0 && now >= job.observeUntil) return finish(ImportProtocol.SUBMITTED)
                if (now >= job.until) return finish(ImportProtocol.STOPPED)
                val a = foreground.get()
                if (a != null && a.hasWindowFocus() && !a.isFinishing && !a.isDestroyed &&
                    a.packageName == Apps.PKG_CAINIAO) advance(a, job, now)
                if (session === job) main.postDelayed(this, 350L)
            }.onFailure { finish(ImportProtocol.STOPPED) }
        }
    }

    private fun advance(a: Activity, job: Session, now: Long) {
        fun control(name: String): View? {
            val id = a.resources.getIdentifier(name, "id", Apps.PKG_CAINIAO)
            return if (id == 0) null else a.findViewById<View>(id)?.takeIf { it.isShown && it.isEnabled }
        }
        if (!job.entered) {
            val field = control("package_search_et_content") as? EditText
            if (field != null) {
                if (field.text.isNotBlank() || !field.requestFocus()) return finish(ImportProtocol.STOPPED)
                job.entered = true
                field.setText(job.tn)
                if (field.text.toString() != job.tn) return finish(ImportProtocol.STOPPED)
                field.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            } else if (!job.searched) {
                val home = control("home_action_bar_searchbtn") ?: return
                job.searched = true
                if (!home.performClick()) finish(ImportProtocol.STOPPED)
            }
            return
        }
        val edit = control("package_search_et_content") as? EditText
        val noMatch = if (job.observeUntil > 0) ImportProtocol.SUBMITTED else ImportProtocol.STOPPED
        if (edit != null && edit.text.toString() != job.tn) return finish(noMatch)
        if (edit == null && control("home_action_bar_searchbtn") != null) return finish(noMatch)

        val visible = ArrayList<Pair<String, View>>()
        var budget = 700
        fun collect(v: View, depth: Int) {
            if (--budget < 0 || depth > 35 || !v.isShown || v.alpha <= 0f || v is EditText) return
            if (v is ViewGroup) for (i in 0 until v.childCount) collect(v.getChildAt(i), depth + 1)
            if (!v.getGlobalVisibleRect(android.graphics.Rect())) return
            val s = ((v as? TextView)?.text ?: v.contentDescription)?.toString()?.trim() ?: return
            if (s.length !in 1..128) return
            visible.add(s to v)
        }
        collect(a.window.decorView, 0)
        if (budget < 0) return finish(ImportProtocol.STOPPED)
        fun click(view: View): Boolean {
            var target = view
            repeat(3) {
                if (!target.isEnabled || !target.isShown) return false
                if (target.isClickable) return target.performClick()
                target = target.parent as? View ?: return false
            }
            return false
        }
        val labels = visible.mapIndexed { index, (text, view) ->
            val next = visible.getOrNull(index + 1)
            if (text in setOf("取件码", "取件码：", "取件码:") && next != null &&
                next.second.parent === view.parent && next.second is TextView &&
                ParcelFields.pickup(next.first).isNotEmpty()) text + " " + next.first else text
        }
        val step = ImportPolicy.decide(job.tn, labels, job.opened)
        // Once submitted, only look for a labelled result on this waybill. Never tap again.
        if (job.observeUntil > 0 && step !in setOf(ImportPolicy.Step.HAS_CODE, ImportPolicy.Step.STOP)) return
        when (step) {
            ImportPolicy.Step.HAS_CODE -> finish(ImportProtocol.CODE, ImportPolicy.labelledCode(job.tn, labels))
            ImportPolicy.Step.WAIT -> Unit
            ImportPolicy.Step.STOP -> finish(noMatch)
            ImportPolicy.Step.ALREADY_PRESENT -> finish(ImportProtocol.PRESENT)
            ImportPolicy.Step.OPEN_RESULT -> {
                if (job.checking) return finish(ImportProtocol.STOPPED)
                job.opened = true
                val row = visible.single { it.first.equals(job.tn, true) }.second
                click(row)
            }
            ImportPolicy.Step.REQUEST_ADD -> {
                if (!job.checking) {
                    job.expectedButton = WeakReference(visible.single { it.first in ImportPolicy.addLabels }.second)
                    job.checking = true
                    job.reply.send(ImportProtocol.CHECK, null)
                } else if (job.approveUntil > 0L) {
                    if (now > job.approveUntil) return finish(ImportProtocol.STOPPED)
                    val button = visible.single { it.first in ImportPolicy.addLabels }.second
                    if (button !== job.expectedButton?.get()) return finish(ImportProtocol.STOPPED)
                    // Only one click per request. Success is confirmed separately by a matching sync.
                    if (now > job.until - 1_800L || !click(button)) return finish(ImportProtocol.STOPPED)
                    job.observeUntil = minOf(now + 4_500L, job.until - 1_500L)
                }
            }
        }
    }

    override fun onActivityResumed(activity: Activity) { foreground = WeakReference(activity) }
    override fun onActivityPaused(activity: Activity) {
        if (foreground.get() === activity) foreground.clear()
    }
    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
