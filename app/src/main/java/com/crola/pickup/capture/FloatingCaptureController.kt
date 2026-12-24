package com.crola.pickup.capture

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import com.crola.pickup.ui.barcode.openCainiaoStation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Shared state and entry points for the floating-window screen-capture OCR service.
 * Kept strictly in the UI/service process — never referenced by hook/core classes.
 */
object FloatingCaptureController {

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _capturing = MutableStateFlow(false)
    val capturing: StateFlow<Boolean> = _capturing.asStateFlow()

    private val _lastSummary = MutableStateFlow("")
    val lastSummary: StateFlow<String> = _lastSummary.asStateFlow()

    fun hasOverlayPermission(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    @Volatile private var stationUntil = 0L

    /** Only a tap on the floating bubble reads a frame. Launching the app never does. */
    fun requestStation(ctx: Context) {
        if (running.value && hasOverlayPermission(ctx)) {
            openStationForCapture(ctx)
        } else {
            val intent = Intent(ctx, CapturePermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(CapturePermissionActivity.EXTRA_STATION, true)
            ctx.startActivity(intent)
        }
    }

    internal fun openStationForCapture(ctx: Context) {
        stationUntil = if (openCainiaoStation(ctx, forCapture = true)) SystemClock.elapsedRealtime() + 120_000L else 0L
    }

    internal fun stationRequested() = SystemClock.elapsedRealtime() < stationUntil
    internal fun finishStationRequest() { stationUntil = 0L }

    fun openOverlaySettings(ctx: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${ctx.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { ctx.startActivity(intent) }
    }

    /** Starts the floating bubble after checking overlay permission & MediaProjection consent. */
    fun start(ctx: Context, autoCapture: Boolean = false) {
        val intent = Intent(ctx, CapturePermissionActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(CapturePermissionActivity.EXTRA_AUTO_CAPTURE, autoCapture)
        runCatching { ctx.startActivity(intent) }
    }

    fun stop(ctx: Context) {
        runCatching {
            val intent = Intent(ctx, FloatingCaptureService::class.java)
                .setAction(FloatingCaptureService.ACTION_STOP)
            ctx.startService(intent)
        }
        runCatching {
            ctx.stopService(Intent(ctx, FloatingCaptureService::class.java))
        }
    }

    fun toggle(ctx: Context) {
        if (_running.value) stop(ctx) else start(ctx)
    }

    internal fun setRunning(value: Boolean) {
        _running.value = value
        if (!value) {
            _capturing.value = false
            finishStationRequest()
        }
    }

    internal fun setCapturing(value: Boolean) {
        _capturing.value = value
    }

    internal fun setLastSummary(summary: String) {
        _lastSummary.value = summary
    }
}
