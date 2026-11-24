package com.curtaintranslator.android.capture

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong

/**
 * Android 14/15 compliant MediaProjection screen capture engine.
 * Tracks SurfaceFlinger frame updates via OnImageAvailableListener on a background HandlerThread.
 */
class ScreenCaptureEngine(
    private val mediaProjection: MediaProjection,
    private val width: Int,
    private val height: Int,
    private val densityDpi: Int,
    private val onProjectionStopped: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null

    private val frameLock = Any()
    private var latestBitmap: Bitmap? = null
    @Volatile
    private var released = false

    val frameCounter = AtomicLong(0L)
    @Volatile
    var lastFrameTimestampMs: Long = 0L
        private set

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            releaseInternal()
            onProjectionStopped()
        }
    }

    fun start() {
        released = false
        val thread = HandlerThread("CurtainCaptureThread").apply { start() }
        captureThread = thread
        val handler = Handler(thread.looper)

        mediaProjection.registerCallback(projectionCallback, mainHandler)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r ->
            if (released) return@setOnImageAvailableListener
            val img = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                val plane = img.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * width
                val paddedWidth = width + rowPadding / pixelStride

                val rawBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                rawBitmap.copyPixelsFromBuffer(buffer)
                val clean = if (paddedWidth == width) {
                    rawBitmap
                } else {
                    val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
                    rawBitmap.recycle()
                    cropped
                }

                synchronized(frameLock) {
                    if (released) {
                        clean.recycle()
                    } else {
                        latestBitmap?.recycle()
                        latestBitmap = clean
                    }
                }
                if (!released) {
                    lastFrameTimestampMs = SystemClock.elapsedRealtime()
                    frameCounter.incrementAndGet()
                }
            } catch (_: Throwable) {
                // Ignore transient buffer errors during surface teardown
            } finally {
                img.close()
            }
        }, handler)

        imageReader = reader
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "CurtainTranslatorCapture",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            handler,
        )
    }

    fun copyLatestBitmap(): Bitmap? = synchronized(frameLock) {
        val bmp = latestBitmap ?: return null
        if (bmp.isRecycled) null else bmp.copy(Bitmap.Config.ARGB_8888, false)
    }

    fun stop() {
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        releaseInternal()
        runCatching { mediaProjection.stop() }
    }

    private fun releaseInternal() {
        released = true
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { imageReader?.close() }
        imageReader = null
        synchronized(frameLock) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
        runCatching { captureThread?.quitSafely() }
        captureThread = null
    }
}
