package com.curtaintranslator.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.curtaintranslator.android.MainActivity
import com.curtaintranslator.android.R
import com.curtaintranslator.android.capture.BitmapColorSampler
import com.curtaintranslator.android.capture.ScreenCaptureEngine
import com.curtaintranslator.android.ml.MlKitLanguageDetector
import com.curtaintranslator.android.ml.MlKitOcrEngine
import com.curtaintranslator.android.ml.MlKitTranslationProvider
import com.curtaintranslator.android.overlay.CurtainHandleView
import com.curtaintranslator.android.overlay.CurtainTranslationView
import com.curtaintranslator.shared.diff.FrameDiffDetector
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.TranslatedBlock
import com.curtaintranslator.shared.translation.CachedTranslationPipeline
import com.curtaintranslator.shared.translation.TranslationCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

class CurtainOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val scanMutex = Mutex()

    private lateinit var windowManager: WindowManager
    private var screenWidth = 1080
    private var screenHeight = 2400
    private var densityDpi = 420
    private var realStatusBarPx = 96f
    private var handleMinTopPx = 280f
    private var handleMinBottomPx = 240f
    private var rightScrollGutterPx = 56

    private var translationView: CurtainTranslationView? = null
    private var translationParams: WindowManager.LayoutParams? = null
    private var handleView: CurtainHandleView? = null
    private var handleParams: WindowManager.LayoutParams? = null

    private var captureEngine: ScreenCaptureEngine? = null
    private var ocrEngine: MlKitOcrEngine? = null
    private var languageDetector: MlKitLanguageDetector? = null
    private var translationProvider: MlKitTranslationProvider? = null
    private var translationPipeline: CachedTranslationPipeline? = null

    private var autoScanJob: Job? = null
    private var currentCurtainY = 1150f
    private var isUserDragging = false
    private var suppressAutoScanUntilMs = 0L
    private var lastProcessedFrameCount = 0L
    private var lastPostPaintSignature: IntArray? = null
    private var lastRenderedBlocks: List<TranslatedBlock> = emptyList()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        resolveScreenMetrics()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopAllAndFinish()
                return START_NOT_STICKY
            }
            ACTION_FORCE_SCAN -> {
                triggerScan(forceCleanCapture = true)
                return START_STICKY
            }
            ACTION_CENTER_CURTAIN -> {
                centerCurtainHandle()
                return START_STICKY
            }
            ACTION_UPDATE_CONFIG -> {
                syncOverlayWithConfig(rescan = true)
                return START_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Int.MIN_VALUE)
                val resultData = IntentCompat.getParcelableExtra(
                    intent,
                    EXTRA_RESULT_DATA,
                    Intent::class.java,
                )
                if (resultCode == Int.MIN_VALUE || resultData == null) {
                    CurtainServiceState.setError("No se recibió autorización de captura de pantalla.")
                    stopSelf()
                    return START_NOT_STICKY
                }
                startProjectionSession(resultCode, resultData)
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    private fun startProjectionSession(resultCode: Int, resultData: Intent) {
        teardownSession()

        // Always start cleanly centered so the handle can never respawn stuck at an edge
        CurtainServiceState.updateConfig { it.copy(curtainFraction = DEFAULT_START_FRACTION) }

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = projectionManager.getMediaProjection(resultCode, resultData)
        if (projection == null) {
            CurtainServiceState.setError("MediaProjection no disponible.")
            stopAllAndFinish()
            return
        }

        ocrEngine = MlKitOcrEngine()
        languageDetector = MlKitLanguageDetector()
        val provider = MlKitTranslationProvider()
        translationProvider = provider
        translationPipeline = CachedTranslationPipeline(provider, TranslationCache(maxEntries = 600))

        val engine = ScreenCaptureEngine(
            mediaProjection = projection,
            width = screenWidth,
            height = screenHeight,
            densityDpi = densityDpi,
            onProjectionStopped = {
                serviceScope.launch {
                    CurtainServiceState.setRunning(false, "Captura detenida por el sistema")
                    stopAllAndFinish()
                }
            },
        )
        captureEngine = engine
        engine.start()

        attachOverlayWindows()
        CurtainServiceState.setRunning(true, "Cortina activa — escaneando pantalla...")

        serviceScope.launch {
            delay(450L)
            triggerScan(forceCleanCapture = true)
            startAutoScanLoop()
        }
    }

    private fun attachOverlayWindows() {
        val config = CurtainServiceState.state.value.config
        currentCurtainY = CurtainGeometry.clampCurtainY(
            rawY = CurtainGeometry.fractionToY(config.curtainFraction, screenHeight.toFloat()),
            screenHeightPx = screenHeight.toFloat(),
            minTopInsetPx = handleMinTopPx,
            minBottomInsetPx = handleMinBottomPx,
        )

        // Window A: Seamless in-place translation canvas
        val canvasView = CurtainTranslationView(this).apply {
            updateCurtain(
                newCurtainY = currentCurtainY,
                newScreenHeightPx = screenHeight.toFloat(),
                newDirection = config.direction,
                newBandHeightPx = screenHeight * config.bandHeightFraction,
                isSolidWindowMode = config.solidOpaqueMode,
            )
        }
        val canvasParams = buildWindowAParams(config.solidOpaqueMode, currentCurtainY, config.direction, config.bandHeightFraction)
        translationView = canvasView
        translationParams = canvasParams
        windowManager.addView(canvasView, canvasParams)

        // Window B: Always added AFTER Window A so the 48dp handle pill sits strictly on top
        val handle = CurtainHandleView(
            context = this,
            onDragY = { rawY ->
                suppressAutoScanUntilMs = SystemClock.elapsedRealtime() + 450L
                onHandleDragged(rawY)
            },
            onDragStateChanged = { dragging ->
                isUserDragging = dragging
                suppressAutoScanUntilMs = SystemClock.elapsedRealtime() + 450L
                if (!dragging) {
                    serviceScope.launch { snapshotPostPaintBaseline() }
                }
            },
            onCycleDirection = { cycleDirection() },
            onForceScan = { triggerScan(forceCleanCapture = true) },
            onToggleAuto = { toggleAutoScan() },
            onClose = { stopAllAndFinish() },
        ).apply {
            updateState(
                direction = config.direction,
                targetLang = config.targetLang,
                autoEnabled = config.autoScanEnabled,
                isScanning = false,
            )
        }

        val estimatedHalfHeight = (24f * resources.displayMetrics.density).toInt()
        val pillParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (currentCurtainY - estimatedHalfHeight).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        handleView = handle
        handleParams = pillParams
        windowManager.addView(handle, pillParams)
    }

    private fun buildWindowAParams(
        solidOpaqueMode: Boolean,
        curtainY: Float,
        direction: com.curtaintranslator.shared.model.CurtainDirection,
        bandHeightFraction: Float,
    ): WindowManager.LayoutParams {
        val clip = CurtainGeometry.computeTranslatedClip(
            curtainY = curtainY,
            screenHeightPx = screenHeight.toFloat(),
            direction = direction,
            bandHeightPx = screenHeight * bandHeightFraction,
        )

        val params = if (solidOpaqueMode) {
            // Solid 100% opaque mode (alpha = 1.0): NO FLAG_NOT_TOUCHABLE so Android does NOT cap
            // opacity to 0.8. Window A covers ONLY the translated clip area (minus a slim right scroll
            // gutter), leaving the entire untranslated side + right edge 100% native touch & scroll!
            WindowManager.LayoutParams(
                (screenWidth - rightScrollGutterPx).coerceAtLeast(200),
                clip.heightPx.toInt().coerceAtLeast(2),
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = clip.topPx.toInt()
                alpha = 1.0f
            }
        } else {
            // Full-screen touch-passthrough mode (Android 12+ caps opacity to 0.8 for security)
            WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = 0
                y = 0
                alpha = 0.8f
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return params
    }

    private fun updateWindowAGeometry() {
        val tv = translationView ?: return
        val cfg = CurtainServiceState.state.value.config
        val updatedParams = buildWindowAParams(
            solidOpaqueMode = cfg.solidOpaqueMode,
            curtainY = currentCurtainY,
            direction = cfg.direction,
            bandHeightFraction = cfg.bandHeightFraction,
        )
        translationParams = updatedParams
        runCatching { windowManager.updateViewLayout(tv, updatedParams) }
        tv.updateCurtain(
            newCurtainY = currentCurtainY,
            newScreenHeightPx = screenHeight.toFloat(),
            newDirection = cfg.direction,
            newBandHeightPx = screenHeight * cfg.bandHeightFraction,
            isSolidWindowMode = cfg.solidOpaqueMode,
        )
    }

    private fun centerCurtainHandle() {
        suppressAutoScanUntilMs = SystemClock.elapsedRealtime() + 450L
        val midY = CurtainGeometry.fractionToY(DEFAULT_START_FRACTION, screenHeight.toFloat())
        onHandleDragged(midY)
        serviceScope.launch { snapshotPostPaintBaseline() }
    }

    private fun onHandleDragged(rawY: Float) {
        val clamped = CurtainGeometry.clampCurtainY(
            rawY = rawY,
            screenHeightPx = screenHeight.toFloat(),
            minTopInsetPx = handleMinTopPx,
            minBottomInsetPx = handleMinBottomPx,
        )
        currentCurtainY = clamped

        updateWindowAGeometry()

        val hv = handleView
        val params = handleParams
        if (hv != null && params != null) {
            val halfH = (hv.height.takeIf { it > 0 } ?: (46f * resources.displayMetrics.density).toInt()) / 2
            params.y = (clamped - halfH).toInt()
            runCatching { windowManager.updateViewLayout(hv, params) }
        }

        CurtainServiceState.updateConfig {
            it.copy(curtainFraction = CurtainGeometry.yToFraction(clamped, screenHeight.toFloat()))
        }
    }

    private fun cycleDirection() {
        suppressAutoScanUntilMs = SystemClock.elapsedRealtime() + 450L
        val next = CurtainServiceState.state.value.config.direction.next()
        CurtainServiceState.setDirection(next)
        syncOverlayWithConfig(rescan = false)
        serviceScope.launch { snapshotPostPaintBaseline() }
    }

    private suspend fun snapshotPostPaintBaseline() {
        delay(150L)
        val engine = captureEngine ?: return
        lastProcessedFrameCount = engine.frameCounter.get()
        val bmp = withContext(Dispatchers.Default) { engine.copyLatestBitmap() } ?: return
        try {
            lastPostPaintSignature = BitmapColorSampler.computeRegionSignature(
                bitmap = bmp,
                topPx = realStatusBarPx.toInt() + 14,
                bottomPx = (bmp.height - handleMinBottomPx.toInt() / 2).coerceAtLeast(realStatusBarPx.toInt() + 80),
            )
        } finally {
            bmp.recycle()
        }
    }

    private fun toggleAutoScan() {
        CurtainServiceState.updateConfig { it.copy(autoScanEnabled = !it.autoScanEnabled) }
        syncOverlayWithConfig(rescan = false)
    }

    private fun syncOverlayWithConfig(rescan: Boolean) {
        val status = CurtainServiceState.state.value
        val cfg = status.config
        updateWindowAGeometry()
        handleView?.updateState(
            direction = cfg.direction,
            targetLang = cfg.targetLang,
            autoEnabled = cfg.autoScanEnabled,
            isScanning = status.isScanning,
        )
        if (rescan) {
            lastRenderedBlocks = emptyList()
            translationView?.clearBlocks()
            lastPostPaintSignature = null
            triggerScan(forceCleanCapture = true)
        }
    }

    private fun startAutoScanLoop() {
        autoScanJob?.cancel()
        autoScanJob = serviceScope.launch {
            while (isActive) {
                delay(220L)
                val cfg = CurtainServiceState.state.value.config
                val engine = captureEngine ?: continue
                if (!cfg.autoScanEnabled || isUserDragging || scanMutex.isLocked) continue
                if (SystemClock.elapsedRealtime() < suppressAutoScanUntilMs) continue

                val currentCount = engine.frameCounter.get()
                if (currentCount <= lastProcessedFrameCount) continue

                val probe = withContext(Dispatchers.Default) { engine.copyLatestBitmap() } ?: continue
                val contentChanged = try {
                    val sig = BitmapColorSampler.computeRegionSignature(
                        bitmap = probe,
                        topPx = realStatusBarPx.toInt() + 14,
                        bottomPx = (probe.height - handleMinBottomPx.toInt() / 2).coerceAtLeast(realStatusBarPx.toInt() + 80),
                    )
                    BitmapColorSampler.hasRegionChanged(lastPostPaintSignature, sig, threshold = 6.0)
                } finally {
                    probe.recycle()
                }

                if (!contentChanged) {
                    lastProcessedFrameCount = currentCount
                    continue
                }

                // Clear stale blocks immediately while the user is actively scrolling
                val elapsedSinceLastFrame = SystemClock.elapsedRealtime() - engine.lastFrameTimestampMs
                if (elapsedSinceLastFrame < 240L) {
                    translationView?.clearBlocks()
                    continue
                }

                triggerScan(forceCleanCapture = true)
            }
        }
    }

    private fun triggerScan(forceCleanCapture: Boolean) {
        serviceScope.launch {
            if (!scanMutex.tryLock()) return@launch
            var scrolledDuringScan = false
            try {
                val engine = captureEngine ?: return@launch
                val ocr = ocrEngine ?: return@launch
                val detector = languageDetector ?: return@launch
                val pipeline = translationPipeline ?: return@launch
                val cfg = CurtainServiceState.state.value.config

                CurtainServiceState.setScanning(true)
                handleView?.updateState(cfg.direction, cfg.targetLang, cfg.autoScanEnabled, true)

                val cleanBitmap = grabCleanBitmap(engine, hideOverlay = forceCleanCapture)
                if (cleanBitmap == null) {
                    CurtainServiceState.setScanResult(
                        lastRenderedBlocks.size,
                        "Esperando nuevo fotograma de pantalla...",
                    )
                    return@launch
                }

                val sigTop = realStatusBarPx.toInt() + 14
                val sigBottom = (cleanBitmap.height - handleMinBottomPx.toInt() / 2).coerceAtLeast(sigTop + 80)
                val cleanSig = BitmapColorSampler.computeRegionSignature(cleanBitmap, sigTop, sigBottom)

                try {
                    val allCandidates = withContext(Dispatchers.Default) {
                        ocr.recognize(cleanBitmap, excludeTopPx = realStatusBarPx.toInt())
                    }

                    // Filter out blocks already written in targetLang (e.g. Spanish UI during EN -> ES)
                    val translatableCandidates = withContext(Dispatchers.Default) {
                        allCandidates.filter { cand ->
                            detector.shouldTranslate(cand.text, cfg.sourceLang, cfg.targetLang)
                        }
                    }

                    val candidatePairs = translatableCandidates.map { it.bounds to it.text }
                    if (!forceCleanCapture && !FrameDiffDetector.hasSignificantChange(lastRenderedBlocks, candidatePairs)) {
                        CurtainServiceState.setScanResult(
                            lastRenderedBlocks.size,
                            "Sin cambios (${lastRenderedBlocks.size} bloques)",
                        )
                        return@launch
                    }

                    val translations = withContext(Dispatchers.Default) {
                        pipeline.translateAll(
                            texts = translatableCandidates.map { it.text },
                            sourceLang = cfg.sourceLang,
                            targetLang = cfg.targetLang,
                        )
                    }

                    // Check if the user scrolled AGAIN while OCR/translation was in flight!
                    val latestNow = withContext(Dispatchers.Default) { engine.copyLatestBitmap() }
                    if (latestNow != null) {
                        try {
                            val nowSig = BitmapColorSampler.computeRegionSignature(latestNow, sigTop, sigBottom)
                            if (BitmapColorSampler.hasRegionChanged(cleanSig, nowSig, threshold = 8.0)) {
                                scrolledDuringScan = true
                                translationView?.clearBlocks()
                                return@launch
                            }
                        } finally {
                            latestNow.recycle()
                        }
                    }

                    val screenDensity = resources.displayMetrics.density
                    val rendered = withContext(Dispatchers.Default) {
                        translatableCandidates.mapIndexed { idx, cand ->
                            val style = BitmapColorSampler.sampleStyle(
                                bitmap = cleanBitmap,
                                box = cand.bounds,
                                averageLineHeightPx = cand.averageLineHeightPx,
                                density = screenDensity,
                            )
                            TranslatedBlock(
                                id = "$idx-${cand.text.hashCode()}",
                                bounds = cand.bounds,
                                originalText = cand.text,
                                translatedText = translations[cand.text] ?: cand.text,
                                backgroundColorArgb = style.backgroundColorArgb,
                                textColorArgb = style.textColorArgb,
                                estimatedLineCount = cand.lineCount,
                                averageLineHeightPx = cand.averageLineHeightPx,
                                isBold = style.isBold,
                            )
                        }
                    }

                    lastRenderedBlocks = rendered
                    translationView?.setTranslatedBlocks(rendered)
                    CurtainServiceState.setScanResult(
                        rendered.size,
                        "Traducidos ${rendered.size} bloques (${cfg.sourceLang.uppercase()} → ${cfg.targetLang.uppercase()})",
                    )
                } finally {
                    cleanBitmap.recycle()
                }
            } catch (t: Throwable) {
                CurtainServiceState.setError("Error al traducir: ${t.message ?: t.javaClass.simpleName}")
            } finally {
                try {
                    val cfg = CurtainServiceState.state.value.config
                    handleView?.updateState(cfg.direction, cfg.targetLang, cfg.autoScanEnabled, false)
                    runCatching { snapshotPostPaintBaseline() }
                } finally {
                    scanMutex.unlock()
                }
            }

            if (scrolledDuringScan) {
                delay(240L)
                if (!isUserDragging) {
                    triggerScan(forceCleanCapture = true)
                }
            }
        }
    }

    private suspend fun grabCleanBitmap(
        engine: ScreenCaptureEngine,
        hideOverlay: Boolean,
    ): Bitmap? {
        if (!hideOverlay) {
            return withContext(Dispatchers.Default) { engine.copyLatestBitmap() }
        }
        return try {
            translationView?.visibility = View.INVISIBLE
            handleView?.visibility = View.INVISIBLE
            delay(110L)
            withContext(Dispatchers.Default) { engine.copyLatestBitmap() }
        } finally {
            translationView?.visibility = View.VISIBLE
            handleView?.visibility = View.VISIBLE
        }
    }

    private fun resolveScreenMetrics() {
        densityDpi = resources.displayMetrics.densityDpi
        val d = resources.displayMetrics.density
        rightScrollGutterPx = (20f * d).toInt().coerceAtLeast(32)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            val bounds = metrics.bounds
            screenWidth = bounds.width()
            screenHeight = bounds.height()
            val sysInsets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or
                    WindowInsets.Type.navigationBars() or
                    WindowInsets.Type.displayCutout(),
            )
            realStatusBarPx = sysInsets.top.toFloat().coerceAtLeast(36f * d)
            // Keep the draggable handle safely BELOW the status bar & notification pull-down zone
            handleMinTopPx = realStatusBarPx + 58f * d
            handleMinBottomPx = sysInsets.bottom.toFloat().coerceAtLeast(32f * d) + 52f * d
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            screenWidth = dm.widthPixels
            screenHeight = dm.heightPixels
            realStatusBarPx = 36f * d
            handleMinTopPx = 96f * d
            handleMinBottomPx = 92f * d
        }
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val stopIntent = Intent(this, CurtainOverlayService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_curtain_notif)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(getString(R.string.notif_text))
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.notif_action_stop), stopPending)
            .build()
    }

    private fun teardownSession() {
        autoScanJob?.cancel()
        autoScanJob = null
        translationView?.let { runCatching { windowManager.removeView(it) } }
        translationView = null
        translationParams = null
        handleView?.let { runCatching { windowManager.removeView(it) } }
        handleView = null
        handleParams = null
        captureEngine?.stop()
        captureEngine = null
        ocrEngine?.close()
        ocrEngine = null
        languageDetector?.close()
        languageDetector = null
        translationProvider?.close()
        translationProvider = null
        translationPipeline = null
        lastRenderedBlocks = emptyList()
        lastProcessedFrameCount = 0L
        lastPostPaintSignature = null
    }

    private fun stopAllAndFinish() {
        teardownSession()
        CurtainServiceState.setRunning(false, "Cortina detenida")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        teardownSession()
        serviceScope.cancel()
        CurtainServiceState.setRunning(false, "Cortina detenida")
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "com.curtaintranslator.action.START"
        const val ACTION_STOP = "com.curtaintranslator.action.STOP"
        const val ACTION_UPDATE_CONFIG = "com.curtaintranslator.action.UPDATE_CONFIG"
        const val ACTION_FORCE_SCAN = "com.curtaintranslator.action.FORCE_SCAN"
        const val ACTION_CENTER_CURTAIN = "com.curtaintranslator.action.CENTER_CURTAIN"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val DEFAULT_START_FRACTION = 0.48f
        private const val CHANNEL_ID = "curtain_translator_overlay_channel"
        private const val NOTIFICATION_ID = 4201
    }
}
