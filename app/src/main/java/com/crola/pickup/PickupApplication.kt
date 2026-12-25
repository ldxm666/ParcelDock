package com.crola.pickup

import android.app.Application
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.service.AutoFetch
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.toUi
import java.util.concurrent.Executors

/**
 * Module-app Application entry point (never loaded inside hooked target apps).
 * Wires IngestHandler callbacks at process creation so cold background wakes via
 * StoreProvider / IngestReceiver immediately trigger automatic parcel sync and Live Island updates.
 */
class PickupApplication : Application() {

    override fun onCreate() {
        super.onCreate()
        IngestHandler.onCredentialCaptured = { appCtx, _ ->
            AutoFetch.onCredentialCaptured(appCtx)
        }
        IngestHandler.onSyncRequested = { appCtx, _ ->
            AutoFetch.onSyncRequested(appCtx)
        }
        IngestHandler.onParcelsChanged = { appCtx ->
            liveWorker.execute {
                try {
                    val uis = PickupDb.get(appCtx).parcels(null).map { it.toUi() }
                    LiveActivityManager.syncParcels(appCtx, uis)
                } catch (_: Throwable) {
                }
            }
        }
    }

    companion object {
        private val liveWorker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "pickup-app-live").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
    }
}
