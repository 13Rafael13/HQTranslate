package com.hqtranslate.app.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Rect
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.hqtranslate.app.HQTranslateApp
import com.hqtranslate.app.MainActivity
import com.hqtranslate.app.R
import com.hqtranslate.app.core.ImageAnalysis
import com.hqtranslate.app.core.ReadingModePreference
import com.hqtranslate.app.core.ScreenTranslationResult
import com.hqtranslate.app.translation.BubbleHistoryItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ultra-lightweight Foreground Service powering HQTranslate ("em pedaços" for 4GB RAM):
 * - Registers MediaProjection.Callback properly for Android 14/15
 * - Captures at 50% scale (4x less RAM) and recycles the bitmap right after OCR
 * - Uses 64-bit dHash screen cache to immediately restore previous translation on the same screen
 * - Runs Stage 1 fast offline translation + Stage 2 lightweight context/glossary revisor
 * - Auto-dismisses the mask when user scrolls up/down
 */
class ScreenTranslatorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private lateinit var app: HQTranslateApp

    private var capturer: ScreenCapturer? = null
    private var sideButton: SideFloatingButton? = null
    private var sideButtonParams: WindowManager.LayoutParams? = null
    private var overlayView: OverlayMaskView? = null
    private var overlayVisible: Boolean = false

    private var activeTranslateJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        app = application as HQTranslateApp
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Erro ao iniciar serviço: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Ative a permissão de sobreposição primeiro.", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = intent?.let {
            IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java)
        }

        if (resultCode == Activity.RESULT_OK && resultData != null) {
            try {
                val projectionManager =
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = projectionManager.getMediaProjection(resultCode, resultData)
                if (projection != null) {
                    capturer?.release()
                    capturer = ScreenCapturer(
                        context = this,
                        mediaProjection = projection,
                        onProjectionStopped = { stopSelf() }
                    )
                    attachSideButton()
                    _isRunning.value = true
                    Toast.makeText(this, "Botão lateral HQTranslate ativado!", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Captura de tela não autorizada.", Toast.LENGTH_SHORT).show()
                    stopSelf()
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this,
                    "Falha na captura: ${e.javaClass.simpleName}: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
                stopSelf()
            }
        } else if (capturer == null) {
            stopSelf()
        }

        return START_NOT_STICKY
    }

    private fun attachSideButton() {
        if (sideButton != null) return

        val density = resources.displayMetrics.density
        val sizePx = (52 * density).toInt()
        val screenHeight = resources.displayMetrics.heightPixels

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - sizePx
            y = (screenHeight * 0.42f).toInt()
        }

        val btn = SideFloatingButton(
            context = this,
            onTapTranslate = { handleSideButtonTap() },
            onLongPressMenu = { cycleReadingModeQuickly() },
            onDragged = { dx, dy ->
                params.x += dx
                params.y = (params.y + dy).coerceIn(60, screenHeight - sizePx - 60)
                runCatching { windowManager.updateViewLayout(sideButton, params) }
            },
            onDragFinished = {
                val screenW = resources.displayMetrics.widthPixels
                params.x = if (params.x + sizePx / 2 < screenW / 2) 0 else screenW - sizePx
                runCatching { windowManager.updateViewLayout(sideButton, params) }
            }
        )

        sideButton = btn
        sideButtonParams = params
        windowManager.addView(btn, params)
    }

    private fun cycleReadingModeQuickly() {
        val current = app.preferences.settings.value.readingMode
        val next = when (current) {
            ReadingModePreference.AUTO -> ReadingModePreference.MANGA_RTL
            ReadingModePreference.MANGA_RTL -> ReadingModePreference.WESTERN_LTR
            ReadingModePreference.WESTERN_LTR -> ReadingModePreference.AUTO
        }
        app.preferences.update { it.copy(readingMode = next) }
        val label = when (next) {
            ReadingModePreference.AUTO -> "Modo: Auto (Cor/P&B)"
            ReadingModePreference.MANGA_RTL -> "Modo: Mangá (Direita → Esquerda)"
            ReadingModePreference.WESTERN_LTR -> "Modo: HQ (Esquerda → Direita)"
        }
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
    }

    private fun handleSideButtonTap() {
        if (overlayVisible) {
            hideOverlayMask()
            return
        }
        if (activeTranslateJob?.isActive == true) return
        activeTranslateJob = serviceScope.launch {
            runTranslationFlow()
        }
    }

    private suspend fun runTranslationFlow() {
        val screenCapturer = capturer ?: return
        val settings = app.preferences.settings.value
        val glossary = app.glossaryRepository.getEntriesForComic(settings.activeComicTitle)

        sideButton?.isBusy = true
        try {
            // STEP 1 (Captura leve 50%): Hide side button briefly for a clean screenshot
            sideButton?.visibility = View.INVISIBLE
            delay(70L)
            val captured = withContext(Dispatchers.Default) { screenCapturer.captureSingleFrame() }
            sideButton?.visibility = View.VISIBLE

            if (captured == null) {
                Toast.makeText(this, "Não foi possível capturar a tela.", Toast.LENGTH_SHORT).show()
                return
            }

            val bitmap = captured.bitmap
            val screenHash = withContext(Dispatchers.Default) {
                ImageAnalysis.computeScreenDHash(bitmap)
            }

            // STEP 2 (Cache): If exact same screen, discard bitmap and restore immediately!
            val cached = app.contextMemory.findCachedScreen(screenHash)
            if (cached != null && cached.bubbles.isNotEmpty()) {
                bitmap.recycle()
                showOverlayMask(
                    bubbles = cached.bubbles,
                    comicMode = cached.comicMode,
                    fromCache = true,
                    stage2Running = false
                )
                app.ramManager.recordActivity(settings.autoUnloadIdleMinutes)
                return
            }

            // STEP 3 (Só OCR + Cor/P&B): Extract text & colors, then FREE bitmap RAM immediately!
            val comicMode = withContext(Dispatchers.Default) {
                ImageAnalysis.detectComicMode(bitmap, settings.readingMode)
            }
            val detectedBubblesHalfRes = withContext(Dispatchers.Default) {
                app.ocrEngine.detectBubbles(
                    screenBitmap = bitmap,
                    comicMode = comicMode,
                    filterSfx = settings.filterSfx
                )
            }
            bitmap.recycle() // Zero image RAM during translation!

            if (detectedBubblesHalfRes.isEmpty()) {
                Toast.makeText(this, "Nenhum texto encontrado na tela.", Toast.LENGTH_SHORT).show()
                return
            }

            // Map 50%-resolution OCR boxes back to full screen coordinates
            val detectedBubbles = detectedBubblesHalfRes.map { b ->
                b.copy(
                    bounds = Rect(
                        (b.bounds.left * captured.scaleX).toInt(),
                        (b.bounds.top * captured.scaleY).toInt(),
                        (b.bounds.right * captured.scaleX).toInt(),
                        (b.bounds.bottom * captured.scaleY).toInt()
                    )
                )
            }

            // STEP 4 (Só Tradutor Estágio 1): Fast offline EN -> PT, renders mask immediately!
            val stage1Bubbles = withContext(Dispatchers.Default) {
                app.fastTranslator.ensureModelDownloaded()
                detectedBubbles.map { bubble ->
                    val draft = app.fastTranslator.translate(bubble.originalText, glossary)
                    bubble.copy(draftTranslation = draft, finalTranslation = draft)
                }
            }

            val stage2Enabled = settings.enableStage2Revisor
            showOverlayMask(
                bubbles = stage1Bubbles,
                comicMode = comicMode,
                fromCache = false,
                stage2Running = stage2Enabled
            )

            app.contextMemory.putCachedScreen(
                ScreenTranslationResult(
                    screenHash = screenHash,
                    comicMode = comicMode,
                    bubbles = stage1Bubbles
                )
            )
            app.ramManager.recordActivity(settings.autoUnloadIdleMinutes)

            // STEP 5 (Só Revisor Estágio 2): Polishes natural comic PT + glossary + context
            var finalBubbles = stage1Bubbles
            if (stage2Enabled) {
                val mutableBubbles = stage1Bubbles.toMutableList()
                val recentContext = app.contextMemory.recentContextForPrompt(limit = 6).toMutableList()

                for (i in mutableBubbles.indices) {
                    val b = mutableBubbles[i]
                    val maxCharsHint = (b.originalText.length * 1.15f).toInt().coerceAtLeast(24)
                    val (revised, changed) = app.miniLlmRevisor.reviseBubble(
                        originalEn = b.originalText,
                        draftPt = b.draftTranslation,
                        recentContext = recentContext,
                        glossary = glossary,
                        maxCharsHint = maxCharsHint
                    )
                    if (changed) {
                        mutableBubbles[i] = b.copy(
                            finalTranslation = revised,
                            isRevisedByLlm = true
                        )
                    }
                    recentContext.add(
                        BubbleHistoryItem(
                            originalEn = b.originalText,
                            draftPt = b.draftTranslation,
                            finalPt = mutableBubbles[i].finalTranslation,
                            revisedByLlm = mutableBubbles[i].isRevisedByLlm,
                            comicMode = comicMode
                        )
                    )
                }

                finalBubbles = mutableBubbles.toList()
                if (overlayVisible) {
                    overlayView?.updateBubbles(
                        newBubbles = finalBubbles,
                        comicMode = comicMode,
                        fromCache = false,
                        stage2Running = false
                    )
                }
                app.contextMemory.putCachedScreen(
                    ScreenTranslationResult(
                        screenHash = screenHash,
                        comicMode = comicMode,
                        bubbles = finalBubbles
                    )
                )
            }

            app.contextMemory.recordBubbles(
                finalBubbles.map { b ->
                    BubbleHistoryItem(
                        originalEn = b.originalText,
                        draftPt = b.draftTranslation,
                        finalPt = b.finalTranslation,
                        revisedByLlm = b.isRevisedByLlm,
                        comicMode = comicMode
                    )
                }
            )
            app.ramManager.recordActivity(settings.autoUnloadIdleMinutes)
        } catch (e: Exception) {
            Toast.makeText(this, "Erro ao traduzir: ${e.message}", Toast.LENGTH_SHORT).show()
        } finally {
            sideButton?.visibility = View.VISIBLE
            sideButton?.isBusy = false
        }
    }

    private fun showOverlayMask(
        bubbles: List<com.hqtranslate.app.core.TextBubble>,
        comicMode: com.hqtranslate.app.core.DetectedComicMode,
        fromCache: Boolean,
        stage2Running: Boolean
    ) {
        if (overlayView == null) {
            overlayView = OverlayMaskView(this) {
                hideOverlayMask()
            }
        }
        overlayView?.updateBubbles(bubbles, comicMode, fromCache, stage2Running)

        if (!overlayVisible) {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)

            val params = WindowManager.LayoutParams(
                metrics.widthPixels,
                metrics.heightPixels,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }

            windowManager.addView(overlayView, params)
            bringSideButtonToFront()
            overlayVisible = true
            sideButton?.isMaskVisible = true
        }
    }

    private fun bringSideButtonToFront() {
        val btn = sideButton ?: return
        val params = sideButtonParams ?: return
        runCatching {
            windowManager.removeViewImmediate(btn)
            windowManager.addView(btn, params)
        }
    }

    private fun hideOverlayMask() {
        if (!overlayVisible) return
        overlayView?.let { view ->
            runCatching { windowManager.removeViewImmediate(view) }
        }
        overlayVisible = false
        sideButton?.isMaskVisible = false
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenTranslatorService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setOngoing(true)
            .setContentIntent(openAppIntent)
            .addAction(0, "Parar", stopIntent)
            .build()
    }

    override fun onDestroy() {
        super.onDestroy()
        _isRunning.value = false
        activeTranslateJob?.cancel()
        hideOverlayMask()
        sideButton?.let { runCatching { windowManager.removeViewImmediate(it) } }
        sideButton = null
        capturer?.release()
        capturer = null
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val ACTION_STOP = "com.hqtranslate.app.ACTION_STOP"
        private const val CHANNEL_ID = "hqtranslate_overlay_channel"
        private const val NOTIFICATION_ID = 1042

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }
}
