package com.crola.pickup.service

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ResultReceiver
import android.os.SystemClock
import android.widget.Toast
import com.crola.pickup.core.ImportPolicy
import com.crola.pickup.core.ImportProtocol as Wire
import com.crola.pickup.core.ParcelFields
import com.crola.pickup.model.Apps
import com.crola.pickup.model.Parcel
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.ParcelTime
import com.crola.pickup.store.PickupDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/** Only a foreground module screen may start a single, user-visible Cainiao search. */
internal object ParcelImport {
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var active = false
    private var nextAutomatic = 0L
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("parcel_import", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("enabled", on).apply()

    private class Exchange(private val ctx: Context, duration: Long) {
        private val id = UUID.randomUUID().toString()
        private val until = SystemClock.elapsedRealtime() + duration
        val responses = Channel<Int>(Channel.BUFFERED)
        var code = ""
            private set
        private val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                if (resultCode == Wire.CODE) code = resultData?.getString("code").orEmpty()
                responses.trySend(resultCode)
            }
        }

        fun send(stage: Int, tracking: String = "") {
            val msg = Intent(Wire.ACTION).setPackage(Apps.PKG_CAINIAO)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                .putExtra("id", id).putExtra("until", until)
                .putExtra("stage", stage).putExtra("reply", receiver)
            if (stage == Wire.BEGIN) msg.putExtra("tracking", tracking)
            ctx.sendBroadcast(msg)
        }

        suspend fun connect(tries: Int): Boolean {
            repeat(tries) {
                send(Wire.PROBE)
                if (withTimeoutOrNull(900L) { responses.receive() } == Wire.CONNECTED) return true
            }
            return false
        }
    }

    /** Capability check only. Does not send a shipment, navigate or alter the list. */
    suspend fun probe(ctx: Context): Boolean {
        val request = Exchange(ctx.applicationContext, 4_000L)
        return try { runCatching { request.connect(3) }.getOrDefault(false) }
        finally { request.responses.close() }
    }

    private fun Context.activity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.activity()
        else -> null
    }

    private fun Context.inFront(): Boolean {
        val a = activity() ?: return false
        return !a.isFinishing && !a.isDestroyed && a.hasWindowFocus() &&
            !getSystemService(KeyguardManager::class.java).isDeviceLocked
    }

    private fun attemptKey(row: Parcel): String = "last_" +
        UUID.nameUUIDFromBytes((row.accountUid + "/" + ParcelFields.tracking(row.trackingNo)).toByteArray())

    /** The eligibility check runs on the stored source rows, never on the merged display card. */
    internal fun current(db: PickupDb, source: Parcel, automatic: Boolean): Boolean {
        if (automatic && !db.config().autoFetch) return false
        val tn = ParcelFields.tracking(source.trackingNo)
        val row = ImportPolicy.unique(db.parcels(), tn, System.currentTimeMillis()) ?: return false
        return row.key == source.key && row.accountUid == source.accountUid &&
            !db.isDismissed(row.key, row.app, tn)
    }

    private suspend fun valid(app: Context, source: Parcel, automatic: Boolean) =
        withContext(Dispatchers.IO) {
            runCatching {
                (!automatic || enabled(app)) && current(PickupDb.get(app), source, automatic)
            }.getOrDefault(false)
        }

    suspend fun consider(ctx: Context) {
        if (active || !enabled(ctx) || SystemClock.elapsedRealtime() < nextAutomatic || !ctx.inFront()) return
        if (ctx.packageManager.getLaunchIntentForPackage(Apps.PKG_CAINIAO) == null) return
        val app = ctx.applicationContext
        // Let read-only lookups and incoming hooks fill a code first.
        AutoFetch.requestStationSync(app)
        delay(7_000L)
        val source = withContext(Dispatchers.IO) {
            runCatching {
                val db = PickupDb.get(app)
                if (!db.config().autoFetch) return@runCatching null
                val rows = db.parcels()
                val now = System.currentTimeMillis()
                rows.asSequence().filter { ImportPolicy.eligible(it, now) }
                    .filter { prefs(app).getLong(attemptKey(it), 0L) < now - ParcelTime.DAY_MS }
                    .firstOrNull {
                        val tn = ParcelFields.tracking(it.trackingNo)
                        ImportPolicy.unique(rows, tn, now) == it && !db.isDismissed(it.key, it.app, tn)
                    }
            }.getOrNull()
        } ?: return
        start(ctx, source, automatic = true)
    }

    suspend fun start(ctx: Context, source: Parcel, automatic: Boolean = false): String {
        val app = ctx.applicationContext
        if (!valid(app, source, automatic)) return "运单状态已变化或不唯一，已停止加入"
        if (active) return "菜鸟正在处理另一件包裹"
        if (!ctx.inFront()) return "请在助手前台操作"
        val launch = ctx.packageManager.getLaunchIntentForPackage(Apps.PKG_CAINIAO) ?: return "请使用内置查询"
        active = true
        if (runCatching { ctx.startActivity(launch) }.isFailure) {
            active = false
            return "无法打开菜鸟"
        }
        nextAutomatic = SystemClock.elapsedRealtime() + 60_000L
        val now = System.currentTimeMillis()
        val pref = prefs(app)
        val editor = pref.edit()
        pref.all.forEach { (k, v) -> if (v is Long && v < now - ParcelTime.DAY_MS) editor.remove(k) }
        editor.putLong(attemptKey(source), now).apply()
        // This job outlives the screen pause caused by opening Cainiao, but never the time limit.
        scope.launch {
            val request = Exchange(app, 28_000L)
            val status = try {
                withTimeoutOrNull(27_000L) { process(app, source, automatic, request) }
            } catch (_: Exception) {
                null
            } finally {
                runCatching { request.send(Wire.CANCEL) }
                request.responses.close()
                active = false
            }
            val message = when (status) {
                Wire.CODE -> "已从菜鸟补全取件码"
                Wire.SUBMITTED -> "已点击加入，正在等待菜鸟回传"
                Wire.PRESENT -> "已在菜鸟列表中，正在核对取件码"
                else -> "未确认加入，请在菜鸟中核对"
            }
            Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            if (status == Wire.SUBMITTED || status == Wire.PRESENT) {
                delay(2_500L)
                withContext(Dispatchers.IO) {
                    runCatching {
                        if (valid(app, source, automatic)) AutoFetch.lookupStationCode(app, source.key)
                    }
                }
                AutoFetch.runAsync(app)
                AutoFetch.requestStationSync(app, 8_000L)
            }
        }
        return "已打开菜鸟，等待核对结果"
    }

    private suspend fun process(app: Context, source: Parcel, automatic: Boolean, request: Exchange): Int {
        if (!request.connect(11) || !valid(app, source, automatic)) return Wire.STOPPED
        request.send(Wire.BEGIN, ParcelFields.tracking(source.trackingNo))
        var approved = false
        while (true) {
            when (val result = request.responses.receive()) {
                Wire.CHECK -> {
                    if (approved || !valid(app, source, automatic)) return Wire.STOPPED
                    approved = true
                    request.send(Wire.APPROVE)
                }
                Wire.CODE -> {
                    val saved = withContext(Dispatchers.IO) {
                        val db = PickupDb.get(app)
                        if (automatic && (!enabled(app) || !db.config().autoFetch)) return@withContext false
                        if (db.saveVisiblePickup(source, request.code)) {
                            IngestHandler.notifyDataChanged(app)
                            true
                        } else {
                            // The normal sync can have delivered the same code while the page was opening.
                            db.parcels().any { it.key == source.key && it.accountUid == source.accountUid &&
                                it.trackingNo == source.trackingNo && it.pickupCode.isNotBlank() &&
                                !ParcelFields.collected(it.status) }
                        }
                    }
                    return if (saved) Wire.CODE else Wire.STOPPED
                }
                Wire.SUBMITTED -> return if (approved) result else Wire.STOPPED
                Wire.PRESENT, Wire.STOPPED -> return result
            }
        }
    }
}
