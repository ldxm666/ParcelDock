package com.crola.pickup.capture

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.crola.pickup.MainActivity
import com.crola.pickup.R
import com.crola.pickup.live.LiveActivityManager
import com.crola.pickup.live.LiveNotificationSupport
import com.crola.pickup.model.CainiaoStationCode
import com.crola.pickup.service.AutoFetch
import com.crola.pickup.store.IngestHandler
import com.crola.pickup.store.PickupDb
import com.crola.pickup.ui.toUi
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Floating-bubble screen-capture service.
 *
 * Keeps a single reusable MediaProjection + VirtualDisplay + ImageReader alive (required on
 * Android 14+ where a projection token can only create one VirtualDisplay), renders a
 * minimalist snap-to-edge floating button, and on tap hides the button, grabs a crisp frame,
 * runs offline ML Kit Chinese OCR, extracts pickup codes + statuses (and channel-separated
 * outbound barcodes), reconciles them into [PickupDb], refreshes Live Activity + open UI,
 * and shows a concise floating result pill.
 */
class FloatingCaptureService : Service() {

    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var readerThread: HandlerThread? = null
    private var readerHandler: Handler? = null
    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pickup-screen-ocr").apply { isDaemon = true }
    }
    private val recognizer = LocalTextRecognizer()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var capWidth = 0
    private var capHeight = 0

    private val capturing = AtomicBoolean(false)
    private var bubbleView: FrameLayout? = null
    private var bubbleIcon: ImageView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var pulseAnim: ObjectAnimator? = null

    private var dismissView: TextView? = null
    private var dismissShown = false

    private var toastView: LinearLayout? = null
    private val dismissToastRunnable = Runnable { removeToastOverlay() }

    private var screenW = 1080
    private var screenH = 2400

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                releaseProjection()
                updateBubbleAppearance(ready = false, scanning = false)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        updateScreenMetrics()
        readerThread = HandlerThread("pickup-frame-reader").also {
            it.start()
            readerHandler = Handler(it.looper)
        }
        FloatingCaptureController.setRunning(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_CAPTURE_NOW -> {
                if (projection != null) {
                    mainHandler.post { triggerCapture() }
                } else {
                    FloatingCaptureController.start(applicationContext, autoCapture = true)
                }
                return START_NOT_STICKY
            }

            ACTION_START_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val data = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val autoCapture = intent.getBooleanExtra(EXTRA_AUTO_CAPTURE, false)
                if (resultCode != Activity.RESULT_OK || data == null || !Settings.canDrawOverlays(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!enterForegroundForProjection()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!setupProjection(resultCode, data)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                ensureBubbleAttached()
                updateBubbleAppearance(ready = true, scanning = false)
                if (autoCapture) {
                    mainHandler.postDelayed({ triggerCapture() }, 350L)
                } else {
                    showResultPill(
                        title = "悬浮识码已开启",
                        subtitle = if (FloatingCaptureController.stationRequested()) "在菜鸟出库页点悬浮球识别原码" else "点击悬浮球即可截取取件码或快递单号",
                        accent = COLOR_ACCENT,
                        openParcelKey = null,
                        durationMs = 2600L,
                    )
                }
                return START_NOT_STICKY
            }

            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopPulse()
        removeToastOverlay()
        hideDismissTarget()
        removeBubble()
        releaseProjection()
        recognizer.close()
        runCatching { readerThread?.quitSafely() }
        readerThread = null
        readerHandler = null
        ocrExecutor.shutdownNow()
        FloatingCaptureController.setRunning(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun enterForegroundForProjection(): Boolean {
        return try {
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    NOTIF_ID,
                    notif,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
            } else {
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun setupProjection(resultCode: Int, data: Intent): Boolean {
        releaseProjection()
        return try {
            updateScreenMetrics()
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(resultCode, data) ?: return false
            proj.registerCallback(projectionCallback, mainHandler)

            val scale = if (screenW > 1080) 1080f / screenW.toFloat() else 1f
            capWidth = (screenW * scale).roundToInt().coerceAtLeast(360)
            capHeight = (screenH * scale).roundToInt().coerceAtLeast(640)
            val densityDpi = resources.displayMetrics.densityDpi

            val reader = ImageReader.newInstance(capWidth, capHeight, PixelFormat.RGBA_8888, 3)
            reader.setOnImageAvailableListener({ r ->
                // While idle, discard frames immediately (zero copy) so BufferQueue never stalls.
                if (!capturing.get()) {
                    try {
                        r.acquireLatestImage()?.close()
                    } catch (_: Throwable) {
                    }
                }
            }, readerHandler)

            val vd = proj.createVirtualDisplay(
                "pickup-ocr-capture",
                capWidth,
                capHeight,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                readerHandler,
            )

            projection = proj
            imageReader = reader
            virtualDisplay = vd
            true
        } catch (t: Throwable) {
            Log.e(TAG, "setupProjection failed: ${t.javaClass.simpleName}: ${t.message}")
            releaseProjection()
            false
        }
    }

    private fun releaseProjection() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching {
            projection?.unregisterCallback(projectionCallback)
            projection?.stop()
        }
        projection = null
    }

    private fun updateScreenMetrics() {
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            screenW = b.width().coerceAtLeast(360)
            screenH = b.height().coerceAtLeast(640)
        } else {
            val dm = resources.displayMetrics
            screenW = dm.widthPixels.coerceAtLeast(360)
            screenH = dm.heightPixels.coerceAtLeast(640)
        }
    }

    private fun triggerCapture() {
        if (projection == null || imageReader == null) {
            FloatingCaptureController.start(applicationContext, autoCapture = !FloatingCaptureController.stationRequested())
            return
        }
        if (!capturing.compareAndSet(false, true)) return
        FloatingCaptureController.setCapturing(true)
        removeToastOverlay()

        // 1. Drain any stale frame before hiding the bubble.
        try {
            imageReader?.acquireLatestImage()?.close()
        } catch (_: Throwable) {
        }

        // 2. Hide our overlay bubble so it doesn't obscure anything on screen (and forces a fresh frame).
        bubbleView?.visibility = View.INVISIBLE

        // 3. Wait ~140ms for SurfaceFlinger to composite a clean bubble-free frame, then grab it.
        mainHandler.postDelayed({ acquireAndRecognize(attempt = 0) }, 140L)
    }

    private fun acquireAndRecognize(attempt: Int) {
        val reader = imageReader
        if (reader == null) {
            finishCaptureUi()
            showResultPill("截屏会话已失效", "请再次点击重新授权", COLOR_WARN, null, 2400L)
            return
        }
        val bitmap = grabBitmap(reader)
        if (bitmap == null && attempt < 4) {
            // Brief retry if screen surface hasn't pushed a new buffer yet.
            mainHandler.postDelayed({ acquireAndRecognize(attempt + 1) }, 90L)
            return
        }

        // Restore bubble immediately in pulsing "scanning" state while OCR runs off main thread.
        bubbleView?.visibility = View.VISIBLE
        if (bitmap == null) {
            finishCaptureUi()
            showResultPill("未能捕获画面", "请滑动一下屏幕后再点悬浮球", COLOR_WARN, null, 2400L)
            return
        }

        updateBubbleAppearance(ready = true, scanning = true)
        val stationOnly = FloatingCaptureController.stationRequested()
        ocrExecutor.execute {
            try {
                val bmpHeight = bitmap.height
                val (rawLines, stationCode) = try {
                    // An explicit station request reads only the bars, even if the page title
                    // cannot be recognised. No parcel text from that frame is imported.
                    val recognized = if (stationOnly) emptyList() else recognizer.recognize(bitmap)
                    val code = if (stationOnly || recognized.any { it.text.contains("出库码") || it.text.contains("身份码") }) {
                        val width = bitmap.width
                        val pixels = IntArray(width * bmpHeight)
                        bitmap.getPixels(pixels, 0, width, 0, 0, width, bmpHeight)
                        StationBarcodeReader.read(width, bmpHeight, pixels)
                    } else null
                    recognized to code
                } finally {
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
                // Strip the top status bar (clock, 5G, battery, notification timestamps) to prevent OCR noise.
                val statusBarCutoff = (bmpHeight * 0.042f).toInt()
                val lines = rawLines.filter { it.bottom <= 0 || it.bottom >= statusBarCutoff }
                val parsed = ScreenPickupParser.parse(lines)
                val db = PickupDb.get(applicationContext)

                if (stationOnly || stationCode != null) {
                    val now = System.currentTimeMillis()
                    val saved = stationCode != null && db.saveCainiaoCode(
                        stationCode, now + CainiaoStationCode.IMPORT_WINDOW_MS, "screen_barcode",
                    )
                    val display = if (saved) CainiaoStationCode.screen(db.config(), now)
                        ?.takeIf { it.code == stationCode } else null
                    if (display != null) {
                        FloatingCaptureController.finishStationRequest()
                        IngestHandler.notifyDataChanged(applicationContext)
                    }
                    val message = when {
                        display != null -> "已识别菜鸟原码"
                        stationCode != null -> "原码已过期，请在菜鸟刷新"
                        else -> "未读到原码，请完整显示菜鸟条码后重试"
                    }
                    FloatingCaptureController.setLastSummary(message)
                    mainHandler.post {
                        finishCaptureUi()
                        showResultPill(
                            message, if (display != null) "点此在模块内亮码，最多展示 2 分钟" else "请在菜鸟首页点「出库码」",
                            if (display != null) COLOR_ACCENT else COLOR_WARN, null, 6_000L,
                            stationDeadline = display?.until,
                        )
                    }
                    return@execute
                }
                var updatedOutboundLabel = ""
                if (parsed.pddOutboundCode.isNotEmpty()) {
                    db.setConfig("pdd_identity_code", parsed.pddOutboundCode)
                    db.setConfig("pdd_identity_expire_at", (System.currentTimeMillis() + 5L * 60L * 1000L).toString())
                    updatedOutboundLabel = "拼多多出库码"
                }

                val ingest = if (parsed.parcels.isNotEmpty()) {
                    db.upsertScreenParcels(parsed.parcels)
                } else {
                    null
                }

                val dataChanged = updatedOutboundLabel.isNotEmpty() ||
                    (ingest != null && (ingest.inserted > 0 || ingest.updated > 0))
                if (dataChanged) {
                    IngestHandler.notifyDataChanged(applicationContext)
                    val uis = db.parcels(null).map { it.toUi() }
                    LiveActivityManager.syncParcels(applicationContext, uis)
                    // Kick off lightweight background status sync when credentials exist.
                    AutoFetch.maybeRun(applicationContext)
                }

                val (title, subtitle, accent, openKey) = if (parsed.cainiaoOutboundCode.isNotEmpty() &&
                    updatedOutboundLabel.isEmpty() && ingest == null
                ) {
                    Quad("未读到菜鸟条形码", "请完整显示菜鸟出库页的条形码再识别", COLOR_WARN, null)
                } else buildResultMessage(ingest, updatedOutboundLabel)
                FloatingCaptureController.setLastSummary(if (subtitle.isEmpty()) title else "$title · $subtitle")
                mainHandler.post {
                    finishCaptureUi()
                    showResultPill(title, subtitle, accent, openKey, if (parsed.hasAnything) 4200L else 2400L)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "screen OCR failed: ${t.javaClass.simpleName}: ${t.message}")
                mainHandler.post {
                    finishCaptureUi()
                    showResultPill("识别失败", t.message?.take(36) ?: "请重试", COLOR_DANGER, null, 2600L)
                }
            }
        }
    }

    private fun buildResultMessage(
        ingest: com.crola.pickup.store.ScreenIngestResult?,
        outboundLabel: String,
    ): Quad {
        if (ingest != null && ingest.items.isNotEmpty()) {
            val first = ingest.items.first()
            val total = ingest.items.size
            val firstIsTrackOnly = first.pickupCode.isEmpty() && first.trackingNo.isNotEmpty()
            val firstLabel = if (first.pickupCode.isNotEmpty()) first.pickupCode else first.trackingNo
            val codeCount = ingest.items.count { it.pickupCode.isNotEmpty() }
            val trackOnlyCount = total - codeCount

            val title = when {
                ingest.inserted > 0 && ingest.updated > 0 -> "收录 ${ingest.inserted} 条 · 更新 ${ingest.updated} 条"
                ingest.inserted > 0 -> when {
                    total == 1 && firstIsTrackOnly -> "已收录快递单号 $firstLabel"
                    total == 1 -> "已收录取件码 $firstLabel"
                    codeCount == 0 -> "已收录 $total 条快递单号"
                    trackOnlyCount == 0 -> "已收录 $total 个取件码"
                    else -> "已收录 $codeCount 个取件码 · $trackOnlyCount 条单号"
                }
                ingest.updated > 0 -> if (total == 1) "状态已同步 · $firstLabel" else "已更新 ${ingest.updated} 条包裹状态"
                else -> when {
                    total == 1 && firstIsTrackOnly -> "已存在 · 单号 $firstLabel"
                    total == 1 -> "已存在 · $firstLabel"
                    else -> "这 $total 条包裹信息均已收录"
                }
            }
            val sub = buildString {
                if (total == 1) {
                    append("当前状态：").append(first.status)
                    if (first.pickupCode.isNotEmpty() && first.trackingNo.isNotEmpty()) {
                        append(" · 单号 ").append(first.trackingNo.takeLast(8))
                    }
                    if (ingest.inserted == 0 && ingest.updated == 0) append("（无需重复收录）")
                } else {
                    val pickedN = ingest.items.count { it.status.contains("已取") || it.status.contains("已签收") }
                    val readyN = ingest.items.count {
                        !it.status.contains("已取") && !it.status.contains("已签收") && it.pickupCode.isNotEmpty()
                    }
                    val transitN = (total - pickedN - readyN).coerceAtLeast(0)
                    if (readyN > 0) append("待取件 $readyN")
                    if (transitN > 0) {
                        if (isNotEmpty()) append(" · ")
                        append("运输中 $transitN")
                    }
                    if (pickedN > 0) {
                        if (isNotEmpty()) append(" · ")
                        append("已取件 $pickedN")
                    }
                    if (ingest.inserted == 0 && ingest.updated == 0) {
                        append(" · 均已存在")
                    } else if (firstLabel.isNotEmpty()) {
                        append("（").append(firstLabel).append(" 等）")
                    }
                }
                if (outboundLabel.isNotEmpty()) {
                    append(" · 已更新").append(outboundLabel)
                }
            }
            val accent = if (first.status.contains("已取") || first.status.contains("已签收")) COLOR_SUCCESS else COLOR_ACCENT
            return Quad(title, sub, accent, first.key)
        }
        if (outboundLabel.isNotEmpty()) {
            return Quad("已更新$outboundLabel", "首页出库码已同步，点击查看", COLOR_ACCENT, "")
        }
        return Quad("未发现取件码或快递单号", "请确保取件码或单号完整显示在当前屏幕中", COLOR_MUTED, null)
    }

    private data class Quad(val title: String, val subtitle: String, val accent: Int, val openKey: String?)

    private fun finishCaptureUi() {
        capturing.set(false)
        FloatingCaptureController.setCapturing(false)
        bubbleView?.visibility = View.VISIBLE
        updateBubbleAppearance(ready = projection != null, scanning = false)
    }

    private fun grabBitmap(reader: ImageReader): Bitmap? {
        var img: Image? = null
        return try {
            img = reader.acquireLatestImage() ?: return null
            val plane = img.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * img.width
            val paddedW = img.width + rowPadding / pixelStride
            val raw = Bitmap.createBitmap(paddedW, img.height, Bitmap.Config.ARGB_8888)
            raw.copyPixelsFromBuffer(buffer)
            if (paddedW == img.width) {
                raw
            } else {
                val cropped = Bitmap.createBitmap(raw, 0, 0, img.width, img.height)
                raw.recycle()
                cropped
            }
        } catch (t: Throwable) {
            Log.w(TAG, "grabBitmap error: ${t.message}")
            null
        } finally {
            runCatching { img?.close() }
        }
    }

    // ── Minimalist Floating Bubble View ──────────────────────────────────────────

    private fun ensureBubbleAttached() {
        if (bubbleView != null) return
        val sizePx = dp(50)
        val iconPx = dp(22)

        val container = FrameLayout(this).apply {
            elevation = dp(8).toFloat()
            alpha = 0.90f
            contentDescription = "截屏识别取件码"
        }
        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_capture_scan)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        container.addView(
            icon,
            FrameLayout.LayoutParams(iconPx, iconPx, Gravity.CENTER),
        )

        val prefs = getSharedPreferences("pickup_capture", Context.MODE_PRIVATE)
        val savedY = prefs.getInt("bubble_y", (screenH * 0.42f).roundToInt())
            .coerceIn(dp(80), (screenH - dp(160)).coerceAtLeast(dp(120)))
        val savedLeft = prefs.getBoolean("bubble_left", false)
        val margin = dp(12)
        val startX = if (savedLeft) margin else (screenW - sizePx - margin).coerceAtLeast(margin)

        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = savedY
        }

        attachDragAndTapListener(container, lp, sizePx, margin)
        bubbleView = container
        bubbleIcon = icon
        bubbleParams = lp
        updateBubbleAppearance(ready = projection != null, scanning = false)
        try {
            wm.addView(container, lp)
        } catch (t: Throwable) {
            Log.e(TAG, "addView bubble failed: ${t.message}")
            bubbleView = null
        }
    }

    private fun attachDragAndTapListener(
        view: View,
        lp: WindowManager.LayoutParams,
        sizePx: Int,
        margin: Int,
    ) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0
        var startY = 0
        var dragging = false

        view.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = lp.x
                    startY = lp.y
                    dragging = false
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start()
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        showDismissTarget()
                    }
                    if (dragging) {
                        lp.x = (startX + dx).roundToInt().coerceIn(0, (screenW - sizePx).coerceAtLeast(0))
                        lp.y = (startY + dy).roundToInt().coerceIn(dp(40), (screenH - sizePx - dp(24)).coerceAtLeast(dp(80)))
                        runCatching { wm.updateViewLayout(v, lp) }
                        updateDismissHighlight(isInDismissZone(lp.x + sizePx / 2, lp.y + sizePx / 2))
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
                    if (dragging) {
                        val dropToClose = isInDismissZone(lp.x + sizePx / 2, lp.y + sizePx / 2)
                        hideDismissTarget()
                        if (dropToClose) {
                            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            stopSelf()
                        } else {
                            snapToEdge(v, lp, sizePx, margin)
                        }
                    } else if (ev.actionMasked == MotionEvent.ACTION_UP) {
                        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        triggerCapture()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun snapToEdge(v: View, lp: WindowManager.LayoutParams, sizePx: Int, margin: Int) {
        val snapLeft = (lp.x + sizePx / 2) < screenW / 2
        val targetX = if (snapLeft) margin else (screenW - sizePx - margin).coerceAtLeast(margin)
        getSharedPreferences("pickup_capture", Context.MODE_PRIVATE).edit()
            .putInt("bubble_y", lp.y)
            .putBoolean("bubble_left", snapLeft)
            .apply()
        ValueAnimator.ofInt(lp.x, targetX).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                lp.x = anim.animatedValue as Int
                runCatching { wm.updateViewLayout(v, lp) }
            }
            start()
        }
    }

    private fun updateBubbleAppearance(ready: Boolean, scanning: Boolean) {
        val v = bubbleView ?: return
        val bgColor = when {
            scanning -> COLOR_ACCENT
            ready -> COLOR_INK
            else -> COLOR_MUTED
        }
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(bgColor)
            setStroke(dp(1), Color.argb(64, 255, 255, 255))
        }
        if (scanning) {
            startPulse(v)
        } else {
            stopPulse()
            v.alpha = 0.90f
        }
    }

    private fun startPulse(v: View) {
        stopPulse()
        pulseAnim = ObjectAnimator.ofFloat(v, View.ALPHA, 1f, 0.45f, 1f).apply {
            duration = 750L
            repeatCount = ValueAnimator.INFINITE
            start()
        }
    }

    private fun stopPulse() {
        pulseAnim?.cancel()
        pulseAnim = null
    }

    private fun removeBubble() {
        bubbleView?.let { runCatching { wm.removeViewImmediate(it) } }
        bubbleView = null
        bubbleIcon = null
        bubbleParams = null
    }

    // ── Bottom Dismiss Target while Dragging ─────────────────────────────────────

    private fun showDismissTarget() {
        if (dismissShown) return
        dismissShown = true
        val tv = TextView(this).apply {
            text = "× 拖到此处关闭"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(99).toFloat()
                setColor(Color.argb(215, 24, 28, 27))
                setStroke(dp(1), Color.argb(55, 255, 255, 255))
            }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
        }
        dismissView = tv
        runCatching { wm.addView(tv, lp) }
    }

    private fun updateDismissHighlight(active: Boolean) {
        val tv = dismissView ?: return
        tv.text = if (active) "松手关闭悬浮窗" else "× 拖到此处关闭"
        tv.background = GradientDrawable().apply {
            cornerRadius = dp(99).toFloat()
            setColor(if (active) COLOR_DANGER else Color.argb(215, 24, 28, 27))
            setStroke(dp(1), Color.argb(65, 255, 255, 255))
        }
    }

    private fun isInDismissZone(cx: Int, cy: Int): Boolean {
        return cy > screenH - dp(140) && abs(cx - screenW / 2) < dp(120)
    }

    private fun hideDismissTarget() {
        dismissShown = false
        dismissView?.let { runCatching { wm.removeViewImmediate(it) } }
        dismissView = null
    }

    // ── Sleek Result Pill Overlay ────────────────────────────────────────────────

    private fun showResultPill(
        title: String,
        subtitle: String,
        accent: Int,
        openParcelKey: String?,
        durationMs: Long,
        stationDeadline: Long? = null,
    ) {
        removeToastOverlay()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(14), dp(11))
            elevation = dp(10).toFloat()
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.argb(242, 18, 22, 21))
                setStroke(dp(1), Color.argb(46, 255, 255, 255))
            }
        }
        val dot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(accent)
            }
        }
        root.addView(dot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(10) })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(
            TextView(this).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                maxLines = 1
            }
        )
        if (subtitle.isNotEmpty()) {
            col.addView(
                TextView(this).apply {
                    text = subtitle
                    setTextColor(Color.argb(190, 237, 241, 238))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 2
                }
            )
        }
        root.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        if (openParcelKey != null || stationDeadline != null) {
            val btn = TextView(this).apply {
                text = if (stationDeadline != null) "模块亮码" else "查看"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = GradientDrawable().apply {
                    cornerRadius = dp(99).toFloat()
                    setColor(accent)
                }
            }
            root.addView(btn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(10) })
        }

        root.setOnClickListener {
            removeToastOverlay()
            if (stationDeadline != null) {
                runCatching { startActivity(CapturedStationActivity.intent(this, stationDeadline)) }
            } else if (openParcelKey != null) {
                val launch = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    if (openParcelKey.isNotEmpty()) {
                        putExtra(LiveNotificationSupport.EXTRA_OPEN_PARCEL_KEY, openParcelKey)
                    }
                }
                runCatching { startActivity(launch) }
            }
        }

        val maxWidth = (screenW - dp(32)).coerceAtMost(dp(380))
        val lp = WindowManager.LayoutParams(
            maxWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(52)
        }
        toastView = root
        runCatching { wm.addView(root, lp) }
        mainHandler.removeCallbacks(dismissToastRunnable)
        mainHandler.postDelayed(dismissToastRunnable, durationMs)
    }

    private fun removeToastOverlay() {
        mainHandler.removeCallbacks(dismissToastRunnable)
        toastView?.let { runCatching { wm.removeViewImmediate(it) } }
        toastView = null
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL, "悬浮截屏识码", NotificationManager.IMPORTANCE_LOW).apply {
                description = "悬浮窗截屏识别取件码服务通知"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        val stopIntent = Intent(this, FloatingCaptureService::class.java).setAction(ACTION_STOP)
        val stopPi = PendingIntent.getService(
            this,
            2,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val openPi = PendingIntent.getActivity(
            this,
            3,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("悬浮识码运行中")
            .setContentText("点击悬浮球截取取件码并同步状态")
            .setSmallIcon(R.drawable.ic_pickup_notif)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(null, "关闭悬浮窗", stopPi).build())
            .build()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val TAG = "PickupFloatCapture"
        private const val CHANNEL = "pickup_capture"
        private const val NOTIF_ID = 1002

        const val ACTION_START_PROJECTION = "io.github.ldxm666.parceldock.capture.START_PROJECTION"
        const val ACTION_CAPTURE_NOW = "io.github.ldxm666.parceldock.capture.CAPTURE_NOW"
        const val ACTION_STOP = "io.github.ldxm666.parceldock.capture.STOP"

        private const val EXTRA_RESULT_CODE = "result_code"
        private const val EXTRA_RESULT_DATA = "result_data"
        private const val EXTRA_AUTO_CAPTURE = "auto_capture"

        private const val COLOR_INK = 0xFF121615.toInt()
        private const val COLOR_ACCENT = 0xFF1D5D51.toInt()
        private const val COLOR_SUCCESS = 0xFF1F6B45.toInt()
        private const val COLOR_WARN = 0xFF94661D.toInt()
        private const val COLOR_DANGER = 0xFFB0472F.toInt()
        private const val COLOR_MUTED = 0xFF555F5A.toInt()

        fun startWithProjection(
            ctx: Context,
            resultCode: Int,
            data: Intent,
            autoCapture: Boolean = false,
        ) {
            val intent = Intent(ctx, FloatingCaptureService::class.java).apply {
                action = ACTION_START_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_AUTO_CAPTURE, autoCapture)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        }
    }
}
