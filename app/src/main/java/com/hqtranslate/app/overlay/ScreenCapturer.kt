package com.hqtranslate.app.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.min
import kotlin.math.roundToInt

data class CapturedScreen(
    val bitmap: Bitmap,
    val scaleX: Float,
    val scaleY: Float
)

/**
 * On-demand screen capturer with zero idle GPU/buffer usage:
 * 1) Registers MediaProjection.Callback BEFORE createVirtualDisplay() (required on Android 14/15).
 * 2) Keeps VirtualDisplay created with surface = null while idle (no active mirroring, no ImageReader RAM).
 * 3) Runs ImageReader callbacks and pixel extraction on a dedicated HandlerThread ("HQCaptureThread")
 *    so bitmap copies never block the UI thread.
 * 4) Eliminates full padded-bitmap allocation when rowPadding > 0 by copying row chunks directly
 *    into the target captureWidth x captureHeight bitmap.
 * 5) Supports Android 14/15 onCapturedContentResize and runtime display rotation via refreshDisplayMetrics().
 * 6) Attaches VirtualDisplay surface BEFORE caller hides floating UI (via onSurfaceAttached) so static
 *    screens on OneUI/HyperOS immediately emit a compositor frame without timing out.
 */
class ScreenCapturer(
    context: Context,
    private val mediaProjection: MediaProjection,
    private val onProjectionStopped: () -> Unit
) {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("HQCaptureThread").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    private val captureLock = Any()

    private var virtualDisplay: VirtualDisplay? = null
    private var activeReader: ImageReader? = null
    private var isReaderClosed: Boolean = true
    private var isReleased: Boolean = false

    private var fullWidth: Int = 1080
    private var fullHeight: Int = 1920
    private var captureWidth: Int = 1080
    private var captureHeight: Int = 1920
    private var densityDpi: Int = 320
    private var captureDensityDpi: Int = 320

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                releaseInternal(stopProjection = false)
                onProjectionStopped()
            }
        }

        override fun onCapturedContentResize(width: Int, height: Int) {
            if (width <= 0 || height <= 0) return
            val currentDpi = appContext.resources.displayMetrics.densityDpi.coerceAtLeast(120)
            updateDimensions(width, height, currentDpi)
        }
    }

    init {
        val (w, h, dpi) = readDisplayMetrics()
        applyScaledDimensionsLocked(w, h, dpi)

        // CRITICAL for Android 14+ (API 34/35): register callback before createVirtualDisplay
        mediaProjection.registerCallback(projectionCallback, mainHandler)

        // Start paused (surface = null) so GPU doesn't mirror frames while idle
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "HQTranslateCapture",
            captureWidth,
            captureHeight,
            captureDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null,
            null,
            mainHandler
        )
    }

    private fun readDisplayMetrics(): Triple<Int, Int, Int> {
        val dpi = appContext.resources.displayMetrics.densityDpi.coerceAtLeast(120)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Triple(
                bounds.width().coerceAtLeast(360),
                bounds.height().coerceAtLeast(360),
                dpi
            )
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            Triple(
                metrics.widthPixels.coerceAtLeast(360),
                metrics.heightPixels.coerceAtLeast(360),
                metrics.densityDpi.coerceAtLeast(120)
            )
        }
    }

    private fun applyScaledDimensionsLocked(newFullW: Int, newFullH: Int, newDpi: Int) {
        fullWidth = newFullW.coerceAtLeast(360)
        fullHeight = newFullH.coerceAtLeast(360)
        densityDpi = newDpi.coerceAtLeast(120)

        if (fullWidth > MAX_CAPTURE_WIDTH) {
            val scale = MAX_CAPTURE_WIDTH.toFloat() / fullWidth.toFloat()
            captureWidth = MAX_CAPTURE_WIDTH
            captureHeight = (fullHeight * scale).roundToInt().coerceAtLeast(1)
            captureDensityDpi = (densityDpi * scale).roundToInt().coerceAtLeast(120)
        } else {
            captureWidth = fullWidth
            captureHeight = fullHeight
            captureDensityDpi = densityDpi
        }
    }

    private fun updateDimensions(newFullW: Int, newFullH: Int, newDpi: Int) {
        val oldReader: ImageReader?
        synchronized(captureLock) {
            if (isReleased) return
            val prevCapW = captureWidth
            val prevCapH = captureHeight
            val prevCapDpi = captureDensityDpi
            val prevFullW = fullWidth
            val prevFullH = fullHeight

            applyScaledDimensionsLocked(newFullW, newFullH, newDpi)
            if (prevCapW == captureWidth &&
                prevCapH == captureHeight &&
                prevCapDpi == captureDensityDpi &&
                prevFullW == fullWidth &&
                prevFullH == fullHeight
            ) {
                return
            }

            isReaderClosed = true
            oldReader = activeReader
            activeReader = null
            runCatching { virtualDisplay?.surface = null }
            runCatching { virtualDisplay?.resize(captureWidth, captureHeight, captureDensityDpi) }
        }
        if (oldReader != null) {
            runCatching { oldReader.setOnImageAvailableListener(null, null) }
            runCatching { oldReader.close() }
        }
    }

    /**
     * Refreshes display dimensions after orientation or configuration changes.
     */
    fun refreshDisplayMetrics() {
        val (w, h, dpi) = readDisplayMetrics()
        updateDimensions(w, h, dpi)
    }

    /**
     * Captures a single native-resolution frame on HQCaptureThread.
     * If onSurfaceAttached is provided, the VirtualDisplay surface is attached BEFORE invoking it
     * (so hiding the floating button inside onSurfaceAttached triggers a fresh compositor frame
     * even on static screens in OneUI/HyperOS).
     */
    suspend fun captureSingleFrame(
        onSurfaceAttached: (suspend () -> Unit)? = null
    ): CapturedScreen? = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) {
        val vd = synchronized(captureLock) {
            if (isReleased) null else virtualDisplay
        } ?: return@withTimeoutOrNull null

        // Close any leftover reader before starting fresh
        pauseIdleResources()

        val reader: ImageReader
        val fullW: Int
        val fullH: Int
        synchronized(captureLock) {
            if (isReleased || virtualDisplay == null) return@withTimeoutOrNull null
            fullW = fullWidth
            fullH = fullHeight
            reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            activeReader = reader
            isReaderClosed = false
            // Attach surface BEFORE hiding floating UI so hiding forces a compositor frame
            vd.surface = reader.surface
        }

        val frameDeferred = CompletableDeferred<Bitmap?>()
        var delivered = false

        try {
            if (onSurfaceAttached != null) {
                onSurfaceAttached()
            }

            var resumed = false
            fun tryAcquireFromReader(r: ImageReader) {
                val bmp: Bitmap? = synchronized(captureLock) {
                    if (resumed || isReaderClosed || activeReader !== r || !frameDeferred.isActive) {
                        return
                    }
                    val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return
                    resumed = true
                    runCatching { r.setOnImageAvailableListener(null, null) }
                    try {
                        imageToBitmap(image)
                    } finally {
                        runCatching { image.close() }
                    }
                }

                if (!frameDeferred.complete(bmp)) {
                    if (bmp != null && !bmp.isRecycled) {
                        bmp.recycle()
                    }
                }
            }

            val listener = ImageReader.OnImageAvailableListener { r ->
                tryAcquireFromReader(r)
            }

            synchronized(captureLock) {
                if (isReaderClosed || activeReader !== reader) return@withTimeoutOrNull null
                reader.setOnImageAvailableListener(listener, captureHandler)
            }
            // Grab immediately if a frame already landed during onSurfaceAttached
            captureHandler.post { tryAcquireFromReader(reader) }

            val bitmap = frameDeferred.await() ?: return@withTimeoutOrNull null
            delivered = true

            val currentFullW: Int
            val currentFullH: Int
            synchronized(captureLock) {
                currentFullW = fullWidth.coerceAtLeast(fullW)
                currentFullH = fullHeight.coerceAtLeast(fullH)
            }
            // Use the dimensions active for this capture (preferring live dimensions if unchanged)
            val refFullW = if (fullW > 0) fullW else currentFullW
            val refFullH = if (fullH > 0) fullH else currentFullH

            CapturedScreen(
                bitmap = bitmap,
                scaleX = refFullW.toFloat() / bitmap.width.coerceAtLeast(1).toFloat(),
                scaleY = refFullH.toFloat() / bitmap.height.coerceAtLeast(1).toFloat()
            )
        } finally {
            frameDeferred.cancel()
            // Immediately detach surface and free ImageReader buffers -> 0 idle GPU/RAM
            pauseIdleResources()
            if (!delivered && frameDeferred.isCompleted && !frameDeferred.isCancelled) {
                runCatching { frameDeferred.getCompleted() }.getOrNull()?.let { leftover ->
                    if (!leftover.isRecycled) leftover.recycle()
                }
            }
        }
    }

    /**
     * Converts an RGBA_8888 Image to an ARGB_8888 Bitmap without allocating a full padded bitmap
     * when rowPadding > 0. Runs on HQCaptureThread.
     */
    private fun imageToBitmap(image: Image): Bitmap? {
        return runCatching {
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return null

            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * width

            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                if (rowPadding == 0 && pixelStride == 4) {
                    buffer.rewind()
                    bitmap.copyPixelsFromBuffer(buffer)
                } else {
                    val rowBytes = width * pixelStride
                    val chunkRows = min(ROW_COPY_CHUNK_HEIGHT, height)
                    val byteRow = ByteArray(rowBytes)
                    val intChunk = IntArray(width * chunkRows)
                    val bufferLimit = buffer.limit()

                    var startY = 0
                    while (startY < height) {
                        val rowsThisChunk = min(chunkRows, height - startY)
                        for (r in 0 until rowsThisChunk) {
                            val y = startY + r
                            val rowOffset = y * rowStride
                            if (rowOffset + rowBytes > bufferLimit) break
                            buffer.position(rowOffset)
                            buffer.get(byteRow, 0, rowBytes)

                            val chunkBase = r * width
                            if (pixelStride == 4) {
                                var bi = 0
                                for (x in 0 until width) {
                                    val red = byteRow[bi].toInt() and 0xFF
                                    val green = byteRow[bi + 1].toInt() and 0xFF
                                    val blue = byteRow[bi + 2].toInt() and 0xFF
                                    val alpha = byteRow[bi + 3].toInt() and 0xFF
                                    intChunk[chunkBase + x] =
                                        (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                                    bi += 4
                                }
                            } else {
                                for (x in 0 until width) {
                                    val bi = x * pixelStride
                                    val red = byteRow[bi].toInt() and 0xFF
                                    val green = if (bi + 1 < rowBytes) byteRow[bi + 1].toInt() and 0xFF else 0
                                    val blue = if (bi + 2 < rowBytes) byteRow[bi + 2].toInt() and 0xFF else 0
                                    val alpha = if (pixelStride >= 4 && bi + 3 < rowBytes) {
                                        byteRow[bi + 3].toInt() and 0xFF
                                    } else {
                                        0xFF
                                    }
                                    intChunk[chunkBase + x] =
                                        (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                                }
                            }
                        }
                        bitmap.setPixels(intChunk, 0, width, 0, startY, width, rowsThisChunk)
                        startY += rowsThisChunk
                    }
                }
                bitmap
            } catch (t: Throwable) {
                if (!bitmap.isRecycled) bitmap.recycle()
                throw t
            }
        }.getOrNull()
    }

    /**
     * Detaches the VirtualDisplay surface and closes any active ImageReader immediately.
     * Called after every single capture and when the screen turns off.
     */
    fun pauseIdleResources() {
        synchronized(captureLock) {
            isReaderClosed = true
            runCatching { virtualDisplay?.surface = null }
            val r = activeReader
            activeReader = null
            if (r != null) {
                runCatching { r.setOnImageAvailableListener(null, null) }
                runCatching { r.close() }
            }
        }
    }

    fun release() {
        releaseInternal(stopProjection = true)
    }

    private fun releaseInternal(stopProjection: Boolean) {
        val vdToRelease: VirtualDisplay?
        synchronized(captureLock) {
            if (isReleased) return
            isReleased = true
            isReaderClosed = true
            runCatching { virtualDisplay?.surface = null }
            val r = activeReader
            activeReader = null
            if (r != null) {
                runCatching { r.setOnImageAvailableListener(null, null) }
                runCatching { r.close() }
            }
            vdToRelease = virtualDisplay
            virtualDisplay = null
        }
        runCatching { vdToRelease?.release() }
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        if (stopProjection) {
            runCatching { mediaProjection.stop() }
        }
        runCatching { captureThread.quitSafely() }
    }

    companion object {
        private const val MAX_CAPTURE_WIDTH = 1440
        private const val CAPTURE_TIMEOUT_MS = 2500L
        private const val ROW_COPY_CHUNK_HEIGHT = 64
    }
}
