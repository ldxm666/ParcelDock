package com.crola.pickup.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.crola.pickup.R
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.toUi
import java.util.concurrent.Executors

/**
 * Lightweight keep-alive foreground service.
 *
 * Why: on MIUI, a broadcast or ContentProvider call from the hooked apps (拼多多/菜鸟)
 * cannot wake our process ("WakePathChecker: process is not permitted to wake path").
 * While this service keeps the module process alive, the ContentProvider path works and
 * captures land in the DB immediately. The service does no polling of its own.
 */
class KeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buildNotification())
        IngestHandler.onParcelsChanged = { appCtx ->
            liveSyncWorker.execute {
                try {
                    val uis = PickupDb.get(appCtx).parcels(null).map { it.toUi() }
                    LiveActivityManager.syncParcels(appCtx, uis)
                } catch (_: Throwable) {
                }
            }
        }
        IngestHandler.onCredentialCaptured = { appCtx, _ ->
            AutoFetch.onCredentialCaptured(appCtx)
        }
    }

    /** Android 15+ enforces a 6h quota on dataSync FGS; stop cleanly instead of throwing. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.i("PickupKeepAlive", "dataSync FGS timeout reached, stopping cleanly")
        stopSelf(startId)
    }

    private val handler = Handler(Looper.getMainLooper())
    private val autoTask = object : Runnable {
        override fun run() {
            try {
                AutoFetch.maybeRun(applicationContext)
            } catch (_: Throwable) {
            }
            handler.postDelayed(this, AutoFetch.PERIOD_MS)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        handler.removeCallbacks(autoTask)
        handler.postDelayed(autoTask, 15_000L)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(autoTask)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "取件码同步", NotificationManager.IMPORTANCE_LOW).apply {
                description = "保持取件码助手后台存活，接收拼多多 / 菜鸟的取件码数据"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("取件码助手")
            .setContentText("后台同步中 · 拼多多 / 菜鸟取件码自动采集")
            .setSmallIcon(R.drawable.ic_pickup_notif)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "pickup_keepalive"
        private const val NOTIF_ID = 1001
        private val liveSyncWorker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "pickup-live-sync").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }

        fun start(ctx: Context) {
            try {
                val i = Intent(ctx, KeepAliveService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
            } catch (t: Throwable) {
                Log.w("PickupKeepAlive", "start failed: $t")
            }
        }
    }
}
