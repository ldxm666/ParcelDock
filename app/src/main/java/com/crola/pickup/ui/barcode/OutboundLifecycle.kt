package com.crola.pickup.ui.barcode

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.crola.pickup.ui.OutboundChannel
import com.crola.pickup.ui.OutboundCodeInfo
import com.crola.pickup.ui.PickupController
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** A stalled network request must not keep an expired barcode on screen. */
@Composable
internal fun currentOutboundInfo(
    controller: PickupController,
    channel: OutboundChannel,
    visible: Boolean = true,
): OutboundCodeInfo {
    val owner = LocalLifecycleOwner.current
    val app = LocalContext.current.applicationContext
    var clock by remember { mutableLongStateOf(0L) }
    val cfg = controller.config
    val enabled = visible && !controller.loading
    LaunchedEffect(owner, controller, channel, enabled, controller.selectedUid, controller.credentials,
        cfg.cainiaoCustomOutbound, cfg.pddOutboundCode) {
        if (!enabled) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                controller.ensureOutboundFresh(app, channel)
                delay(15_000L)
            }
        }
    }
    LaunchedEffect(owner, enabled, channel, cfg.cainiaoCustomExpireAt,
        cfg.cainiaoIdentityExpireAt, cfg.cainiaoScreenExpireAt, cfg.pddIdentityExpireAt) {
        if (!enabled) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val deadlines = when (channel) {
                OutboundChannel.CAINIAO -> listOf(cfg.cainiaoCustomExpireAt, cfg.cainiaoScreenExpireAt, cfg.cainiaoIdentityExpireAt)
                OutboundChannel.PDD -> listOf(cfg.pddIdentityExpireAt)
            }
            while (isActive) {
                clock = System.currentTimeMillis()
                val nearest = deadlines.filter { it > clock }.minOrNull() ?: break
                delay((nearest - clock).coerceIn(1L, 15_000L))
            }
        }
    }
    // Read time on every render as well as on deadline/resume, including the fullscreen dialog.
    return controller.outboundInfo(channel, maxOf(clock, System.currentTimeMillis()))
}
