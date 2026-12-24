package com.crola.pickup.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Transparent trampoline activity that checks overlay permission and requests the
 * system MediaProjection screen-capture consent before starting [FloatingCaptureService].
 */
class CapturePermissionActivity : ComponentActivity() {

    private var autoCapture = false
    private val stationMode get() = intent?.getBooleanExtra(EXTRA_STATION, false) == true

    private val overlayLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        if (Settings.canDrawOverlays(this)) requestProjection() else finish()
    }

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { res ->
        val data = res.data
        if (res.resultCode == Activity.RESULT_OK && data != null) {
            FloatingCaptureService.startWithProjection(
                ctx = applicationContext,
                resultCode = res.resultCode,
                data = data,
                autoCapture = autoCapture && !stationMode,
            )
            if (stationMode) FloatingCaptureController.openStationForCapture(this)
        } else {
            Toast.makeText(applicationContext, "已取消开启悬浮截屏识码", Toast.LENGTH_SHORT).show()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        autoCapture = intent?.getBooleanExtra(EXTRA_AUTO_CAPTURE, false) ?: false
        if (savedInstanceState != null) return

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                applicationContext,
                "请先开启「显示在其他应用上层」权限后再启用悬浮识码",
                Toast.LENGTH_LONG,
            ).show()
            runCatching {
                overlayLauncher.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }.onFailure { finish() }
            return
        }
        requestProjection()
    }

    private fun requestProjection() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mpm == null) {
            Toast.makeText(applicationContext, "当前设备不支持截屏权限", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        try {
            projectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (t: Throwable) {
            Toast.makeText(applicationContext, "无法申请截屏权限：${t.message}", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    companion object {
        const val EXTRA_AUTO_CAPTURE = "auto_capture"
        internal const val EXTRA_STATION = "station_mode"
    }
}
