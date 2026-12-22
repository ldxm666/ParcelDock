package com.crola.pickup.store

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import java.util.concurrent.Executors

/**
 * Explicit-broadcast ingest endpoint.
 *
 * Dispatches JSON parsing & SQLite writes onto a dedicated background thread via [goAsync]
 * so incoming captures never block the UI main thread.
 */
class IngestReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_INGEST) return
        val uid = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) sentFromUid else -1
        } catch (_: Throwable) {
            -1
        }
        if (!IngestHandler.allowedUid(uid, context)) {
            Log.w("PickupIngest", "receiver: sender uid=$uid rejected")
            return
        }
        val payload = intent.getStringExtra(EXTRA_PAYLOAD)
        Log.i("PickupIngest", "receiver: uid=$uid payloadLen=${payload?.length ?: -1}")
        val pending = goAsync()
        val appCtx = context.applicationContext
        worker.execute {
            try {
                IngestHandler.dispatch(appCtx, payload)
            } catch (t: Throwable) {
                Log.w("PickupIngest", "receiver dispatch failed: $t")
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        const val ACTION_INGEST = "io.github.ldxm666.parceldock.action.INGEST"
        const val EXTRA_PAYLOAD = "payload"

        private val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "pickup-ingest").apply { isDaemon = true }
        }
    }
}
