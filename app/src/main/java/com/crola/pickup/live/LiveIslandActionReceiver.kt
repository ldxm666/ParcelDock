package com.crola.pickup.live

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.toUi
import java.util.concurrent.Executors

/**
 * Handles silent 1-tap actions triggered directly from the expanded Live Activity / Super Island:
 *  - [ACTION_COPY_CODE]: copies a pickup code to clipboard without switching apps.
 *  - [ACTION_MARK_PICKED]: marks a parcel picked up and immediately refreshes/dismisses the Island.
 */
class LiveIslandActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        when (intent.action) {
            ACTION_COPY_CODE -> {
                val code = intent.getStringExtra(EXTRA_CODE).orEmpty().trim()
                if (code.isNotEmpty()) {
                    val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("pickup_code", code))
                    Toast.makeText(appCtx, "已复制取件码 $code", Toast.LENGTH_SHORT).show()
                }
            }

            ACTION_MARK_PICKED -> {
                val key = intent.getStringExtra(EXTRA_KEY).orEmpty()
                if (key.isEmpty()) return
                val pending = goAsync()
                worker.execute {
                    try {
                        val db = PickupDb.get(appCtx)
                        db.updateParcelStatus(key, "已取件")
                        IngestHandler.notifyDataChanged(appCtx)
                        val uis = db.parcels(null).map { it.toUi() }
                        LiveActivityManager.syncParcels(appCtx, uis, force = true)
                        Handler(Looper.getMainLooper()).post {
                            Toast.makeText(appCtx, "已标记为已取件", Toast.LENGTH_SHORT).show()
                        }
                    } catch (_: Throwable) {
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_COPY_CODE = "io.github.ldxm666.parceldock.action.ISLAND_COPY_CODE"
        const val ACTION_MARK_PICKED = "io.github.ldxm666.parceldock.action.ISLAND_MARK_PICKED"
        const val EXTRA_CODE = "code"
        const val EXTRA_KEY = "key"

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "pickup-island-act").apply { isDaemon = true }
        }
    }
}
