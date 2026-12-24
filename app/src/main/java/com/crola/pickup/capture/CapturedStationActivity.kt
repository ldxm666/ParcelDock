package com.crola.pickup.capture

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.OutboundChannel
import com.crola.pickup.ui.OutboundCodeInfo
import com.crola.pickup.ui.barcode.FullscreenBarcodeDialog
import com.crola.pickup.ui.theme.PickupTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The user tapped the capture result. Never substitute a cached, manual or refreshed code. */
class CapturedStationActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val expected = intent.getLongExtra(EXTRA_DEADLINE, 0L)
        setContent {
            var preview by remember { mutableStateOf<OutboundCodeInfo?>(null) }
            LaunchedEffect(expected) {
                lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    try {
                        while (true) {
                            val config = withContext(Dispatchers.IO) { PickupDb.get(applicationContext).config() }
                            val now = System.currentTimeMillis()
                            val display = CainiaoStationCode.screen(config, now)
                            if (display == null || display.until != expected) {
                                Toast.makeText(applicationContext, "本次展示已结束，请在菜鸟刷新后重新识别", Toast.LENGTH_SHORT).show()
                                finish()
                                break
                            }
                            val remaining = display.until - now
                            preview = OutboundCodeInfo(
                                OutboundChannel.CAINIAO, display.code, "菜鸟原码",
                                "剩余展示 ${(remaining + 999) / 1000} 秒，以菜鸟实际有效期为准",
                            )
                            delay(minOf(1_000L, remaining))
                        }
                    } finally {
                        preview = null
                    }
                }
            }
            PickupTheme {
                preview?.let { FullscreenBarcodeDialog(it, showShortcuts = false, onDismiss = { finish() }) }
            }
        }
    }

    companion object {
        private const val EXTRA_DEADLINE = "capture_deadline"
        fun intent(context: Context, until: Long) = Intent(context, CapturedStationActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_DEADLINE, until)
    }
}
