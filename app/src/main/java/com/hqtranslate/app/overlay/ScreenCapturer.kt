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

/**
 * Captures a single clean screenshot on-demand using MediaProjection.
 * Keeps a single VirtualDisplay + ImageReader alive while the service runs (very low overhead)
 * and only grabs a Bitmap when the user taps the side floating button.
 */
class ScreenCapturer(
    context: Context,
    private val mediaProjection: MediaProjection
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var imageReader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var width: Int = 0
    private var height: Int = 0
    private var densityDpi: Int = 0

    init {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        width = metrics.widthPixels.coerceAtLeast(360)
        height = metrics.heightPixels.coerceAtLeast(640)
        densityDpi = metrics.densityDpi

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection.createVirtualDisplay(
            "HQTranslateCapture",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            mainHandler
        )
    }

    suspend fun captureSingleFrame(): Bitmap? = withTimeoutOrNull(2500L) {
        val reader = imageReader ?: return@withTimeoutOrNull null

        // Drain any stale frame first
        reader.acquireLatestImage()?.close()

        suspendCancellableCoroutine { cont ->
            var resumed = false
            val listener = ImageReader.OnImageAvailableListener { r ->
                if (resumed) return@OnImageAvailableListener
                val image = r.acquireLatestImage() ?: return@OnImageAvailableListener
                resumed = true
                r.setOnImageAvailableListener(null, null)
                val bitmap = runCatching {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * width

                    val padded = Bitmap.createBitmap(
                        width + rowPadding / pixelStride,
                        height,
                        Bitmap.Config.ARGB_8888
                    )
                    padded.copyPixelsFromBuffer(buffer)
                    if (padded.width == width) {
                        padded
                    } else {
                        val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
                        padded.recycle()
                        cropped
                    }
                }.getOrNull()
                image.close()
                if (cont.isActive) {
                    cont.resume(bitmap)
                }
            }
            reader.setOnImageAvailableListener(listener, mainHandler)
            cont.invokeOnCancellation {
                reader.setOnImageAvailableListener(null, null)
            }
        }
    }

    fun release() {
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { virtualDisplay?.release() }
        runCatching { imageReader?.close() }
        runCatching { mediaProjection.stop() }
        virtualDisplay = null
        imageReader = null
    }
}
