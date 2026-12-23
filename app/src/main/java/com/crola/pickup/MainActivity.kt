package com.crola.pickup

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.live.LiveNotificationSupport
import com.crola.pickup.service.AutoFetch
import com.crola.pickup.service.KeepAliveService
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.PickupApp
import com.crola.pickup.ui.PickupController
import com.crola.pickup.ui.theme.PickupTheme

/**
 * 取件码助手 — single-activity Compose host.
 *
 * This class is only launched by the user. The hook entry point (PickupModule) never
 * touches anything under `ui/` or `live/`, so none of the Compose runtime is loaded into
 * 拼多多 / 菜鸟 processes.
 */
class MainActivity : ComponentActivity() {

    private val pendingOpenKey = mutableStateOf<String?>(null)

    override fun onResume() {
        super.onResume()
        AutoFetch.maybeRun(applicationContext)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(LiveNotificationSupport.EXTRA_OPEN_PARCEL_KEY)
            ?.takeIf { it.isNotEmpty() }
            ?.let { pendingOpenKey.value = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        intent?.getStringExtra(LiveNotificationSupport.EXTRA_OPEN_PARCEL_KEY)
            ?.takeIf { it.isNotEmpty() }
            ?.let { pendingOpenKey.value = it }
        // Start the keep-alive service only after the first frame has been posted, so cold
        // start is not competing with service creation + notification work.
        window.decorView.postDelayed({ KeepAliveService.start(applicationContext) }, 400L)
        val app = applicationContext
        IngestHandler.onCredentialCaptured = { appCtx, _ ->
            AutoFetch.onCredentialCaptured(appCtx)
        }
        setContent {
            PickupTheme {
                // The DB is opened lazily on Dispatchers.IO inside PickupController.refresh().
                val controller = remember {
                    PickupController { PickupDb.get(app) }.apply {
                        onParcelsUpdated = { items ->
                            LiveActivityManager.syncParcels(app, items)
                        }
                    }
                }
                PickupApp(
                    controller = controller,
                    pendingParcelKey = pendingOpenKey.value,
                    onConsumedParcelKey = { pendingOpenKey.value = null },
                )
            }
        }
    }
}
