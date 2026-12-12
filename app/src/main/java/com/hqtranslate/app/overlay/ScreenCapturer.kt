package com.hqtranslate.app.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

data class CapturedScreen(
    val bitmap: Bitmap,
    val scaleX: Float,
    val scaleY: Float
)

/**
 * Ideia 2: On-demand screen capturer with zero idle GPU/buffer usage:
 * 1) Registers MediaProjection.Callback BEFORE createVirtualDisplay() (required on Android 14/15).
 * 2) Keeps VirtualDisplay created with surface = null while idle (no active mirroring, no ImageReader RAM).
 * 3) Creates a temporary ImageReader ONLY during the ~80ms capture window, attaches its surface,
 *    grabs 1 frame at 50% scale (4x less RAM), then immediately detaches surface (null) and closes ImageReader.
 * 4) Supports pauseIdleResources() when screen turns off.
 */
class ScreenCapturer(
    context: Context,
    private val mediaProjection: MediaProjection,
    private val onProjectionStopped: () -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var virtualDisplay: VirtualDisplay? = null
    @Volatile
    private var activeReader: ImageReader? = null

    private val fullWidth: Int
    private val fullHeight: Int
    private val captureWidth: Int
    private val captureHeight: Int
    private val densityDpi: Int

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            mainHandler.post {
                releaseInternal(stopProjection = false)
                onProjectionStopped()
            }
        }
    }

    init {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        fullWidth = metrics.widthPixels.coerceAtLeast(360)
        fullHeight = metrics.heightPixels.coerceAtLeast(640)
        densityDpi = metrics.densityDpi

        captureWidth = (fullWidth / 2).coerceAtLeast(360)
        captureHeight = (fullHeight / 2).coerceAtLeast(640)

        // CRITICAL for Android 14+ (API 34/35): register callback before createVirtualDisplay
        mediaProjection.registerCallback(projectionCallback, mainHandler)

        // Start paused (surface = null) so GPU doesn't mirror frames while idle!
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "HQTranslateCapture",
            captureWidth,
            captureHeight,
            (densityDpi / 2).coerceAtLeast(120),
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            null,
            null,
            mainHandler
        )
    }

    suspend fun captureSingleFrame(): CapturedScreen? = withTimeoutOrNull(2500L) {
        val vd = virtualDisplay ?: return@withTimeoutOrNull null

        // Close any leftover reader before starting fresh
        pauseIdleResources()

        val reader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
        activeReader = reader

        val bitmap = try {
            suspendCancellableCoroutine<Bitmap?> { cont ->
                var resumed = false
                val listener = ImageReader.OnImageAvailableListener { r ->
                    if (resumed) return@OnImageAvailableListener
                    val image = runCatching { r.acquireLatestImage() }.getOrNull()
                        ?: return@OnImageAvailableListener
                    resumed = true
                    r.setOnImageAvailableListener(null, null)

                    val bmp = runCatching {
                        val plane = image.planes[0]
                        val buffer = plane.buffer
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * captureWidth

                        val padded = Bitmap.createBitmap(
                            captureWidth + rowPadding / pixelStride,
                            captureHeight,
                            Bitmap.Config.ARGB_8888
                        )
                        padded.copyPixelsFromBuffer(buffer)
                        if (padded.width == captureWidth) {
                            padded
                        } else {
                            val cropped = Bitmap.createBitmap(padded, 0, 0, captureWidth, captureHeight)
                            padded.recycle()
                            cropped
                        }
                    }.getOrNull()
                    image.close()

                    if (cont.isActive) {
                        cont.resume(bmp)
                    }
                }

                reader.setOnImageAvailableListener(listener, mainHandler)
                // Attach surface ONLY for this single frame capture
                vd.surface = reader.surface

                cont.invokeOnCancellation {
                    runCatching { reader.setOnImageAvailableListener(null, null) }
                    pauseIdleResources()
                }
            }
        } finally {
            // Immediately detach surface and free ImageReader buffers -> 0 idle GPU/RAM!
            pauseIdleResources()
        } ?: return@withTimeoutOrNull null

        CapturedScreen(
            bitmap = bitmap,
            scaleX = fullWidth.toFloat() / captureWidth.toFloat(),
            scaleY = fullHeight.toFloat() / captureHeight.toFloat()
        )
    }

    /**
     * Detaches the VirtualDisplay surface and closes any active ImageReader immediately.
     * Called after every single capture and when the screen turns off.
     */
    fun pauseIdleResources() {
        runCatching { virtualDisplay?.surface = null }
        val r = activeReader
        activeReader = null
        runCatching { r?.setOnImageAvailableListener(null, null) }
        runCatching { r?.close() }
    }

    fun release() {
        releaseInternal(stopProjection = true)
    }

    private fun releaseInternal(stopProjection: Boolean) {
        pauseIdleResources()
        runCatching { virtualDisplay?.release() }
        runCatching { mediaProjection.unregisterCallback(projectionCallback) }
        if (stopProjection) {
            runCatching { mediaProjection.stop() }
        }
        virtualDisplay = null
    }
}
