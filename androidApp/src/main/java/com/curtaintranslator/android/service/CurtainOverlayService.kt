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
import com.curtaintranslator.android.overlay.CurtainLanguagePopup
import com.curtaintranslator.android.overlay.CurtainTranslationView
import com.curtaintranslator.shared.diff.FrameDiffDetector
import com.curtaintranslator.shared.geometry.CurtainGeometry
import com.curtaintranslator.shared.model.CurtainConfig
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
    private var handleView: CurtainHandleView? = null
    private var handleParams: WindowManager.LayoutParams? = null
    private var languagePopup: CurtainLanguagePopup? = null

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
    private var lastScannedLangPair: Pair<String, String>? = null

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
                val cfg = CurtainServiceState.state.value.config
                val langChanged = lastScannedLangPair != (cfg.sourceLang to cfg.targetLang)
                syncOverlayWithConfig(rescan = langChanged)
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

        val canvasView = CurtainTranslationView(this)
        translationView = canvasView
        windowManager.addView(canvasView, buildWindowAParams(config, currentCurtainY))
        pushStateToTranslationView(config)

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
            onOpenLanguagePicker = { toggleLanguagePopup() },
            onCycleDirection = { cycleDirection() },
            onForceScan = { triggerScan(forceCleanCapture = true) },
            onToggleAuto = { toggleAutoScan() },
            onToggleMinimalMode = { toggleMinimalMode() },
            onClose = { stopAllAndFinish() },
        ).apply {
            updateState(config, isScanning = false)
        }

        val pillParams = buildWindowBParams(config, currentCurtainY)
        handleView = handle
        handleParams = pillParams
        windowManager.addView(handle, pillParams)
    }

    private fun buildWindowAParams(
        config: CurtainConfig,
        curtainY: Float,
    ): WindowManager.LayoutParams {
        val clip = CurtainGeometry.computeTranslatedClip(
            curtainY = curtainY,
            screenHeightPx = screenHeight.toFloat(),
            direction = config.direction,
            bandHeightPx = screenHeight * config.bandHeightFraction,
        )

        val params = if (config.solidOpaqueMode) {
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

    private fun buildWindowBParams(
        config: CurtainConfig,
        curtainY: Float,
    ): WindowManager.LayoutParams {
        val d = resources.displayMetrics.density
        val stripHeightPx = if (config.minimalLineOnly) {
            (32f * d).toInt()
        } else {
            handleView?.height?.takeIf { it > 0 } ?: (48f * d).toInt()
        }
        return WindowManager.LayoutParams(
            if (config.minimalLineOnly) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT,
            if (config.minimalLineOnly) stripHeightPx else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (curtainY - stripHeightPx / 2).toInt()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun pushStateToTranslationView(config: CurtainConfig) {
        translationView?.updateCurtain(
            newCurtainY = currentCurtainY,
            newScreenWidthPx = screenWidth.toFloat(),
            newScreenHeightPx = screenHeight.toFloat(),
            newDirection = config.direction,
            newBandHeightPx = screenHeight * config.bandHeightFraction,
            isSolidWindowMode = config.solidOpaqueMode,
            isMinimalLineOnly = config.minimalLineOnly,
            lineColorArgb = config.lineColorArgb,
            lineThickness = config.lineThickness,
        )
    }

    private fun updateWindowLayouts() {
        val cfg = CurtainServiceState.state.value.config
        translationView?.let { tv ->
            runCatching { windowManager.updateViewLayout(tv, buildWindowAParams(cfg, currentCurtainY)) }
            pushStateToTranslationView(cfg)
        }
        handleView?.let { hv ->
            val params = buildWindowBParams(cfg, currentCurtainY)
            handleParams = params
            runCatching { windowManager.updateViewLayout(hv, params) }
        }
    }

    private fun toggleLanguagePopup() {
        if (languagePopup != null) {
            dismissLanguagePopup()
            return
        }
        suppressAutoScanUntilMs = SystemClock.elapsedRealtime() + 800L
        val cfg = CurtainServiceState.state.value.config
        val popup = CurtainLanguagePopup(
            context = this,
            initialSource = cfg.sourceLang,
            initialTarget = cfg.targetLang,
            accentColorArgb = cfg.lineColorArgb,
            onApply = { newSrc, newDst ->
                dismissLanguagePopup()
                CurtainServiceState.updateConfig {
                    it.copy(sourceLang = newSrc, targetLang = newDst)
                }
                serviceScope.launch {
                    delay(160L)
                    syncOverlayWithConfig(rescan = true)
                }
            },
            onDismiss = { dismissLanguagePopup() },
        )
        val marginPx = (20 * resources.displayMetrics.density).toInt()
        val params = WindowManager.LayoutParams(
            (screenWidth - marginPx * 2).coerceAtLeast(320),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.CENTER
        }
        languagePopup = popup
        runCatching { windowManager.addView(popup, params) }
    }

    private fun dismissLanguagePopup() {
        languagePopup?.let { runCatching { windowManager.removeView(it) } }
        languagePopup = null
        suppressAutoScanUntilMs = SystemClock.elapsedRealtime() + 450L
        serviceScope.launch { snapshotPostPaintBaseline() }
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
        val cfg = CurtainServiceState.state.value.config

        translationView?.let { tv ->
            if (cfg.solidOpaqueMode) {
                runCatching { windowManager.updateViewLayout(tv, buildWindowAParams(cfg, clamped)) }
            }
            pushStateToTranslationView(cfg)
        }

        handleView?.let { hv ->
            val params = handleParams ?: buildWindowBParams(cfg, clamped)
            val halfH = (hv.height.takeIf { it > 0 } ?: (40f * resources.displayMetrics.density).toInt()) / 2
            params.y = (clamped - halfH).toInt()
            handleParams = params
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

    private fun toggleMinimalMode() {
        suppressAutoScanUntilMs = SystemClock.elapsedRealtime() + 450L
        CurtainServiceState.updateConfig { it.copy(minimalLineOnly = !it.minimalLineOnly) }
        syncOverlayWithConfig(rescan = false)
        serviceScope.launch { snapshotPostPaintBaseline() }
    }

    private fun toggleAutoScan() {
        CurtainServiceState.updateConfig { it.copy(autoScanEnabled = !it.autoScanEnabled) }
        syncOverlayWithConfig(rescan = false)
    }

    private fun syncOverlayWithConfig(rescan: Boolean) {
        val status = CurtainServiceState.state.value
        val cfg = status.config
        suppressAutoScanUntilMs = SystemClock.elapsedRealtime() + 450L
        handleView?.updateState(cfg, status.isScanning)
        updateWindowLayouts()
        if (rescan) {
            lastRenderedBlocks = emptyList()
            translationView?.clearBlocks()
            lastPostPaintSignature = null
            triggerScan(forceCleanCapture = true)
        } else {
            serviceScope.launch { snapshotPostPaintBaseline() }
        }
    }

    private suspend fun snapshotPostPaintBaseline() {
        delay(150L)
        val engine = captureEngine ?: return
        lastProcessedFrameCount = engine.frameCounter.get()
        val bmp = withContext(Dispatchers.Default) { engine.copyLatestBitmap() } ?: return
        try {
            lastPostPaintSignature = BitmapColorSampler.computeContentSignature(
                bitmap = bmp,
                statusBarPx = realStatusBarPx.toInt(),
                bottomInsetPx = handleMinBottomPx.toInt(),
            )
        } finally {
            bmp.recycle()
        }
    }

    private fun startAutoScanLoop() {
        autoScanJob?.cancel()
        autoScanJob = serviceScope.launch {
            while (isActive) {
                delay(240L)
                val cfg = CurtainServiceState.state.value.config
                val engine = captureEngine ?: continue
                if (!cfg.autoScanEnabled || isUserDragging || languagePopup != null || scanMutex.isLocked) continue
                if (SystemClock.elapsedRealtime() < suppressAutoScanUntilMs) continue

                val currentCount = engine.frameCounter.get()
                if (currentCount <= lastProcessedFrameCount) continue

                val probe = withContext(Dispatchers.Default) { engine.copyLatestBitmap() } ?: continue
                val contentChanged = try {
                    val sig = BitmapColorSampler.computeContentSignature(
                        bitmap = probe,
                        statusBarPx = realStatusBarPx.toInt(),
                        bottomInsetPx = handleMinBottomPx.toInt(),
                    )
                    BitmapColorSampler.hasRegionChanged(lastPostPaintSignature, sig, threshold = 6.0)
                } finally {
                    probe.recycle()
                }

                if (!contentChanged) {
                    lastProcessedFrameCount = currentCount
                    continue
                }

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
                handleView?.updateState(cfg, isScanning = true)

                val cleanBitmap = grabCleanBitmap(engine, hideOverlay = forceCleanCapture)
                if (cleanBitmap == null) {
                    CurtainServiceState.setScanResult(
                        lastRenderedBlocks.size,
                        "Esperando nuevo fotograma de pantalla...",
                    )
                    return@launch
                }
                val restoreDoneMs = SystemClock.elapsedRealtime()

                try {
                    val allCandidates = withContext(Dispatchers.Default) {
                        ocr.recognize(cleanBitmap, excludeTopPx = realStatusBarPx.toInt())
                    }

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

                    // Only discard if the user is actively scrolling RIGHT NOW (well after overlay restore frames settled)
                    val nowMs = SystemClock.elapsedRealtime()
                    val latestFrameMs = engine.lastFrameTimestampMs
                    if (latestFrameMs > restoreDoneMs + 280L && (nowMs - latestFrameMs) < 200L) {
                        scrolledDuringScan = true
                        translationView?.clearBlocks()
                        return@launch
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

                    lastScannedLangPair = cfg.sourceLang to cfg.targetLang
                    lastRenderedBlocks = rendered
                    translationView?.setTranslatedBlocks(rendered, screenWidth.toFloat())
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
                    handleView?.updateState(cfg, isScanning = false)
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

    /**
     * Deterministically hides all overlay windows and waits until SurfaceFlinger delivers a fresh
     * post-hide frame to [ScreenCaptureEngine] so 100% of the full page is captured cleanly.
     */
    private suspend fun grabCleanBitmap(
        engine: ScreenCaptureEngine,
        hideOverlay: Boolean,
    ): Bitmap? {
        if (!hideOverlay) {
            return withContext(Dispatchers.Default) { engine.copyLatestBitmap() }
        }
        return try {
            val seqBeforeHide = engine.frameCounter.get()
            engine.requestImmediateCapture(true)
            translationView?.visibility = View.INVISIBLE
            handleView?.visibility = View.INVISIBLE
            languagePopup?.visibility = View.INVISIBLE
            engine.awaitCleanBitmapAfter(afterSeq = seqBeforeHide, settleDelayMs = 60L, timeoutMs = 420L)
        } finally {
            engine.requestImmediateCapture(false)
            translationView?.visibility = View.VISIBLE
            handleView?.visibility = View.VISIBLE
            languagePopup?.visibility = View.VISIBLE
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
        dismissLanguagePopup()
        translationView?.let { runCatching { windowManager.removeView(it) } }
        translationView = null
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
        lastScannedLangPair = null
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
