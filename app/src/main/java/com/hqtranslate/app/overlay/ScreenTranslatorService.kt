package com.hqtranslate.app.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.hqtranslate.app.HQTranslateApp
import com.hqtranslate.app.MainActivity
import com.hqtranslate.app.R
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ImageAnalysis
import com.hqtranslate.app.core.ScanZone
import com.hqtranslate.app.core.ScreenTranslationResult
import com.hqtranslate.app.core.SourceLanguageMode
import com.hqtranslate.app.core.TextBubble
import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.data.PhraseCacheRepository
import com.hqtranslate.app.data.UserSettings
import com.hqtranslate.app.translation.BubbleHistoryItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot

/**
 * Ultra-lightweight Foreground Service powering HQTranslate ("em pedaços" for 4GB RAM):
 * - Ideia 1: Idle semi-transparent & tuck side button
 * - Ideia 2: Drag-to-target "Lupa/Alvo" single-bubble translation + on-demand VirtualDisplay capture
 * - Ideia 3: Persistent disk phrase cache (0 ms hits) + active scan zone crop
 * - Ideia 4: High-contrast NV21 grayscale OCR
 * - Ideia 5: Adaptive contrast dark pills over artwork
 * - Ideia 6: Double-tap quick-edit overlay card with instant Glossary & PhraseCache save
 * - Ideia 7: Long-press peek original with native Android TTS ("Ouvir") & Copy toolbar
 * - Ideia 8: Multi-language auto-detection (EN/ES/JA/KO -> PT) with parallel Stage 1 translation
 * - Ideia 9: Automatic per-reader-app profiles via UsageStatsManager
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
    private var quickEditView: View? = null

    private var ttsHelper: BubbleTtsHelper? = null
    private var activeTranslateJob: Job? = null

    // Active overlay state (used by Ideia 6 quick-edit to update bubbles & cache immediately)
    private var currentOverlayBubbles: List<TextBubble> = emptyList()
    private var currentOverlayComicMode: DetectedComicMode = DetectedComicMode.WESTERN_LTR
    private var currentOverlayScanZone: ScanZone = ScanZone.FULL
    private var currentOverlayFromCache: Boolean = false
    private var currentOverlayBadgeSuffix: String = ""
    private var currentOverlayScreenHash: Long? = null

    // Ideia 9: Tracks last foreground reader package whose profile was auto-applied
    private var lastAppliedReaderPackage: String? = null

    /**
     * When the user turns off the screen, immediately release capture resources,
     * hide any overlay/edit card, shut down TTS, and unload heavy OCR/Translator modules.
     */
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                activeTranslateJob?.cancel()
                dismissQuickEditOverlay()
                hideOverlayMask()
                ttsHelper?.shutdown()
                ttsHelper = null
                capturer?.pauseIdleResources()
                app.ramManager.forceUnloadNow()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as HQTranslateApp
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))

        // Keep SideFloatingButton synced live when user toggles Ideia 1 / Ideia 2 in Settings
        serviceScope.launch {
            app.preferences.settings.collect { settings ->
                sideButton?.idleFadeEnabled = settings.idleFadeSideButton
                sideButton?.targetLupaEnabled = settings.enableTargetLupa
            }
        }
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

        val currentSettings = app.preferences.settings.value
        val btn = SideFloatingButton(
            context = this,
            onTapTranslate = { handleSideButtonTap() },
            onLongPressMenu = { cycleScanZoneQuickly() },
            onDragged = { dx, dy ->
                params.x += dx
                params.y = (params.y + dy).coerceIn(60, screenHeight - sizePx - 60)
                runCatching { windowManager.updateViewLayout(sideButton, params) }
            },
            onDragFinished = {
                val screenW = resources.displayMetrics.widthPixels
                params.x = if (params.x + sizePx / 2 < screenW / 2) 0 else screenW - sizePx
                runCatching { windowManager.updateViewLayout(sideButton, params) }
            },
            onDropTargetLupa = { rawX, rawY ->
                handleTargetLupaDrop(rawX, rawY)
            }
        ).apply {
            idleFadeEnabled = currentSettings.idleFadeSideButton
            targetLupaEnabled = currentSettings.enableTargetLupa
        }

        sideButton = btn
        sideButtonParams = params
        windowManager.addView(btn, params)
    }

    /**
     * Holding the side button cycles active scan zone (Full -> Top Half -> Bottom Half -> Center)
     * so reading giant Webtoons in parts is 1 gesture away.
     */
    private fun cycleScanZoneQuickly() {
        val zones = ScanZone.entries
        val current = app.preferences.settings.value.scanZone
        val next = zones[(current.ordinal + 1) % zones.size]
        app.preferences.update { it.copy(scanZone = next) }

        // Keep current reader app profile in sync if auto-profile is active
        val activePkg = lastAppliedReaderPackage
        if (activePkg != null && app.preferences.settings.value.enableAutoReaderProfile) {
            val profile = app.readerProfiles.getOrCreateDefaultProfile(activePkg)
            app.readerProfiles.saveProfile(profile.copy(scanZone = next))
        }

        Toast.makeText(this, "Área de tradução: ${next.labelPt}", Toast.LENGTH_SHORT).show()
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

    /**
     * Ideia 2 (Lupa/Alvo): Translates ONLY the targeted bubble under where the user dropped the button.
     */
    private fun handleTargetLupaDrop(rawX: Float, rawY: Float) {
        dismissQuickEditOverlay()
        if (overlayVisible) {
            hideOverlayMask()
        }
        activeTranslateJob?.cancel()
        activeTranslateJob = serviceScope.launch {
            runTargetLupaFlow(rawX, rawY)
        }
    }

    /**
     * Ideia 9: Detects active foreground reader app (when enabled & permitted) and automatically
     * applies its readingMode, scanZone, and activeComicTitle profile.
     */
    private suspend fun applyAutoReaderProfileIfEnabled(): UserSettings {
        val initial = app.preferences.settings.value
        if (!initial.enableAutoReaderProfile || !app.readerProfiles.hasUsageStatsPermission()) {
            return initial
        }

        val foregroundPkg = withContext(Dispatchers.Default) {
            app.readerProfiles.detectForegroundReaderPackage()
        } ?: return initial

        if (foregroundPkg == lastAppliedReaderPackage) {
            return app.preferences.settings.value
        }

        val profile = app.readerProfiles.getOrCreateDefaultProfile(foregroundPkg)
        lastAppliedReaderPackage = foregroundPkg
        app.preferences.update {
            it.copy(
                readingMode = profile.readingMode,
                scanZone = profile.scanZone,
                activeComicTitle = profile.activeComicTitle
            )
        }
        Toast.makeText(
            this,
            "Perfil ${profile.displayName}: ${profile.scanZone.labelPt}",
            Toast.LENGTH_SHORT
        ).show()
        return app.preferences.settings.value
    }

    private suspend fun runTranslationFlow() {
        val screenCapturer = capturer ?: return
        val settings = applyAutoReaderProfileIfEnabled()
        val glossary = app.glossaryRepository.getEntriesForComic(settings.activeComicTitle)
        val scanZone = settings.scanZone
        val activePhraseCache = if (settings.enablePhraseCache) app.phraseCache else null

        sideButton?.isBusy = true
        try {
            // STEP 1 (On-demand 50% capture): Surface attached ONLY during this single frame
            sideButton?.visibility = View.INVISIBLE
            delay(70L)
            val captured = withContext(Dispatchers.Default) { screenCapturer.captureSingleFrame() }
            sideButton?.visibility = View.VISIBLE

            if (captured == null) {
                Toast.makeText(this, "Não foi possível capturar a tela.", Toast.LENGTH_SHORT).show()
                return
            }

            // STEP 2 (Crop to active ScanZone & trim fixed borders, free full frame immediately)
            val fullHalfBitmap = captured.bitmap
            val cropBounds = ImageAnalysis.computeScanCropBounds(
                width = fullHalfBitmap.width,
                height = fullHalfBitmap.height,
                scanZone = scanZone,
                trimMarginPercent = settings.trimMarginPercent
            )
            val cropLeft = cropBounds[0]
            val cropTop = cropBounds[1]
            val cropWidth = (cropBounds[2] - cropLeft).coerceAtLeast(16)
            val cropHeight = (cropBounds[3] - cropTop).coerceAtLeast(16)

            val croppedBitmap = withContext(Dispatchers.Default) {
                val cropped = Bitmap.createBitmap(
                    fullHalfBitmap,
                    cropLeft,
                    cropTop,
                    cropWidth,
                    cropHeight
                )
                fullHalfBitmap.recycle()
                cropped
            }

            // STEP 3 (dHash cache check on cropped active area)
            val screenHash = withContext(Dispatchers.Default) {
                ImageAnalysis.computeScreenDHash(croppedBitmap)
            }

            val cached = app.contextMemory.findCachedScreen(screenHash, scanZone)
            if (cached != null && cached.bubbles.isNotEmpty()) {
                croppedBitmap.recycle()
                showOverlayMask(
                    bubbles = cached.bubbles,
                    comicMode = cached.comicMode,
                    scanZone = scanZone,
                    fromCache = true,
                    stage2Running = false,
                    screenHash = screenHash
                )
                app.ramManager.recordActivity(settings.autoUnloadIdleMinutes)
                return
            }

            // STEP 4 (OCR + Cor/P&B on cropped zone only, Ideia 4 Grayscale OCR, Ideia 8 multi-script)
            val comicMode = withContext(Dispatchers.Default) {
                ImageAnalysis.detectComicMode(croppedBitmap, settings.readingMode)
            }
            val detectedBubblesCropped = withContext(Dispatchers.Default) {
                app.ocrEngine.detectBubbles(
                    screenBitmap = croppedBitmap,
                    comicMode = comicMode,
                    filterSfx = settings.filterSfx,
                    sourceLanguageMode = settings.sourceLanguageMode,
                    useGrayscaleOcr = settings.grayscaleOcr
                )
            }
            croppedBitmap.recycle() // Zero image RAM during translation!

            if (detectedBubblesCropped.isEmpty()) {
                Toast.makeText(
                    this,
                    "Nenhum texto encontrado (${scanZone.labelPt}).",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }

            // Map cropped 50%-scale OCR boxes back to full-screen real coordinates
            val detectedBubbles = detectedBubblesCropped.map { b ->
                b.copy(
                    bounds = Rect(
                        ((b.bounds.left + cropLeft) * captured.scaleX).toInt(),
                        ((b.bounds.top + cropTop) * captured.scaleY).toInt(),
                        ((b.bounds.right + cropLeft) * captured.scaleX).toInt(),
                        ((b.bounds.bottom + cropTop) * captured.scaleY).toInt()
                    )
                )
            }

            // STEP 5 (Stage 1: Parallel fast offline multi-lang -> PT + Ideia 3 PhraseCache)
            val stage1Bubbles = translateBubblesStage1(
                detectedBubbles = detectedBubbles,
                glossary = glossary,
                sourceLanguageMode = settings.sourceLanguageMode,
                phraseCache = activePhraseCache
            )

            val stage2Enabled = settings.enableStage2Revisor
            showOverlayMask(
                bubbles = stage1Bubbles,
                comicMode = comicMode,
                scanZone = scanZone,
                fromCache = false,
                stage2Running = stage2Enabled,
                screenHash = screenHash
            )

            app.contextMemory.putCachedScreen(
                ScreenTranslationResult(
                    screenHash = screenHash,
                    comicMode = comicMode,
                    bubbles = stage1Bubbles,
                    scanZone = scanZone
                )
            )
            app.ramManager.recordActivity(settings.autoUnloadIdleMinutes)

            // STEP 6 (Stage 2: Lightweight context/glossary comic revisor)
            val finalBubbles = if (stage2Enabled) {
                val revised = runStage2Revision(stage1Bubbles, comicMode, glossary)
                if (overlayVisible && currentOverlayScreenHash == screenHash) {
                    currentOverlayBubbles = revised
                    overlayView?.updateBubbles(
                        newBubbles = revised,
                        comicMode = comicMode,
                        scanZone = scanZone,
                        fromCache = false,
                        stage2Running = false
                    )
                }
                app.contextMemory.putCachedScreen(
                    ScreenTranslationResult(
                        screenHash = screenHash,
                        comicMode = comicMode,
                        bubbles = revised,
                        scanZone = scanZone
                    )
                )
                revised
            } else {
                stage1Bubbles
            }

            recordBubblesHistory(finalBubbles, comicMode)
            app.ramManager.recordActivity(settings.autoUnloadIdleMinutes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Toast.makeText(this, "Erro ao traduzir: ${e.message}", Toast.LENGTH_SHORT).show()
        } finally {
            sideButton?.visibility = View.VISIBLE
            sideButton?.isBusy = false
        }
    }

    /**
     * Ideia 2 (Lupa/Alvo): Captures 50% screen, crops tiny region around (rawX, rawY) using
     * [ImageAnalysis.computeTargetLupaCropBounds], runs OCR & translation ONLY on that tiny area,
     * and displays only the targeted bubble(s).
     */
    private suspend fun runTargetLupaFlow(rawX: Float, rawY: Float) {
        val screenCapturer = capturer ?: return
        val settings = applyAutoReaderProfileIfEnabled()
        val glossary = app.glossaryRepository.getEntriesForComic(settings.activeComicTitle)
        val activePhraseCache = if (settings.enablePhraseCache) app.phraseCache else null

        sideButton?.isBusy = true
        try {
            sideButton?.visibility = View.INVISIBLE
            delay(70L)
            val captured = withContext(Dispatchers.Default) { screenCapturer.captureSingleFrame() }
            sideButton?.visibility = View.VISIBLE

            if (captured == null) {
                Toast.makeText(this, "Não foi possível capturar a tela.", Toast.LENGTH_SHORT).show()
                return
            }

            val fullHalfBitmap = captured.bitmap
            val centerX = (rawX / captured.scaleX).toInt().coerceIn(0, fullHalfBitmap.width - 1)
            val centerY = (rawY / captured.scaleY).toInt().coerceIn(0, fullHalfBitmap.height - 1)
            val lupaBounds = ImageAnalysis.computeTargetLupaCropBounds(
                width = fullHalfBitmap.width,
                height = fullHalfBitmap.height,
                centerX = centerX,
                centerY = centerY
            )
            val cropLeft = lupaBounds[0]
            val cropTop = lupaBounds[1]
            val cropWidth = (lupaBounds[2] - cropLeft).coerceAtLeast(16)
            val cropHeight = (lupaBounds[3] - cropTop).coerceAtLeast(16)

            val croppedBitmap = withContext(Dispatchers.Default) {
                val cropped = Bitmap.createBitmap(
                    fullHalfBitmap,
                    cropLeft,
                    cropTop,
                    cropWidth,
                    cropHeight
                )
                fullHalfBitmap.recycle()
                cropped
            }

            val comicMode = withContext(Dispatchers.Default) {
                ImageAnalysis.detectComicMode(croppedBitmap, settings.readingMode)
            }
            val detectedCropped = withContext(Dispatchers.Default) {
                app.ocrEngine.detectBubbles(
                    screenBitmap = croppedBitmap,
                    comicMode = comicMode,
                    filterSfx = settings.filterSfx,
                    sourceLanguageMode = settings.sourceLanguageMode,
                    useGrayscaleOcr = settings.grayscaleOcr
                )
            }
            croppedBitmap.recycle()

            if (detectedCropped.isEmpty()) {
                Toast.makeText(this, "Nenhum balão encontrado sob a lupa.", Toast.LENGTH_SHORT).show()
                return
            }

            // Map cropped OCR boxes back to full-screen coordinates
            val mappedBubbles = detectedCropped.map { b ->
                b.copy(
                    bounds = Rect(
                        ((b.bounds.left + cropLeft) * captured.scaleX).toInt(),
                        ((b.bounds.top + cropTop) * captured.scaleY).toInt(),
                        ((b.bounds.right + cropLeft) * captured.scaleX).toInt(),
                        ((b.bounds.bottom + cropTop) * captured.scaleY).toInt()
                    )
                )
            }

            val targetedBubbles = selectTargetedBubbles(mappedBubbles, rawX, rawY)

            val stage1Bubbles = translateBubblesStage1(
                detectedBubbles = targetedBubbles,
                glossary = glossary,
                sourceLanguageMode = settings.sourceLanguageMode,
                phraseCache = activePhraseCache
            )

            val stage2Enabled = settings.enableStage2Revisor
            showOverlayMask(
                bubbles = stage1Bubbles,
                comicMode = comicMode,
                scanZone = ScanZone.FULL,
                fromCache = false,
                stage2Running = stage2Enabled,
                customBadgeSuffix = "Lupa",
                screenHash = null
            )

            val finalBubbles = if (stage2Enabled) {
                val revised = runStage2Revision(stage1Bubbles, comicMode, glossary)
                if (overlayVisible && currentOverlayBadgeSuffix == "Lupa") {
                    currentOverlayBubbles = revised
                    overlayView?.updateBubbles(
                        newBubbles = revised,
                        comicMode = comicMode,
                        scanZone = ScanZone.FULL,
                        fromCache = false,
                        stage2Running = false,
                        customBadgeSuffix = "Lupa"
                    )
                }
                revised
            } else {
                stage1Bubbles
            }

            recordBubblesHistory(finalBubbles, comicMode)
            app.ramManager.recordActivity(settings.autoUnloadIdleMinutes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Toast.makeText(this, "Erro na Lupa: ${e.message}", Toast.LENGTH_SHORT).show()
        } finally {
            sideButton?.visibility = View.VISIBLE
            sideButton?.isBusy = false
        }
    }

    /**
     * Picks the bubble directly underneath the Lupa drop point (with generous padding),
     * or falls back to the closest bubble inside the cropped target region.
     */
    private fun selectTargetedBubbles(
        bubbles: List<TextBubble>,
        rawX: Float,
        rawY: Float
    ): List<TextBubble> {
        if (bubbles.size <= 1) return bubbles
        val pad = (28 * resources.displayMetrics.density).toInt()
        val directHits = bubbles.filter { b ->
            rawX >= b.bounds.left - pad && rawX <= b.bounds.right + pad &&
                rawY >= b.bounds.top - pad && rawY <= b.bounds.bottom + pad
        }
        if (directHits.isNotEmpty()) return directHits

        val nearest = bubbles.minByOrNull { b ->
            val clampedX = rawX.coerceIn(b.bounds.left.toFloat(), b.bounds.right.toFloat())
            val clampedY = rawY.coerceIn(b.bounds.top.toFloat(), b.bounds.bottom.toFloat())
            hypot((rawX - clampedX).toDouble(), (rawY - clampedY).toDouble())
        }
        return if (nearest != null) listOf(nearest) else bubbles
    }

    /**
     * Ideia 3 + Ideia 8 + parallel Stage 1 translation:
     * Auto-detects language per page/bubble, ensures offline models are downloaded,
     * and translates all bubbles concurrently on [Dispatchers.Default].
     */
    private suspend fun translateBubblesStage1(
        detectedBubbles: List<TextBubble>,
        glossary: List<GlossaryEntry>,
        sourceLanguageMode: SourceLanguageMode,
        phraseCache: PhraseCacheRepository?
    ): List<TextBubble> = withContext(Dispatchers.Default) {
        val pageFallbackLang = if (sourceLanguageMode == SourceLanguageMode.AUTO) {
            val combinedSample = detectedBubbles.joinToString(" ") { it.originalText }.take(400)
            app.fastTranslator.detectLanguageCode(combinedSample, SourceLanguageMode.AUTO)
        } else {
            sourceLanguageMode.code ?: "en"
        }

        val withDetectedLang = coroutineScope {
            detectedBubbles.map { bubble ->
                async {
                    val langCode = when {
                        sourceLanguageMode != SourceLanguageMode.AUTO -> pageFallbackLang
                        bubble.originalText.length >= 10 || bubble.originalText.any { it.code > 127 } -> {
                            app.fastTranslator.detectLanguageCode(bubble.originalText, SourceLanguageMode.AUTO)
                        }
                        bubble.detectedLanguageCode != "en" -> bubble.detectedLanguageCode
                        else -> pageFallbackLang
                    }
                    bubble.copy(detectedLanguageCode = langCode)
                }
            }.awaitAll()
        }

        val distinctLangs = withDetectedLang.map { it.detectedLanguageCode }.distinct()
        for (lang in distinctLangs) {
            app.fastTranslator.ensureModelDownloaded(lang)
        }

        coroutineScope {
            withDetectedLang.map { bubble ->
                async {
                    val draft = app.fastTranslator.translate(
                        text = bubble.originalText,
                        glossary = glossary,
                        sourceLangCode = bubble.detectedLanguageCode,
                        phraseCache = phraseCache
                    )
                    bubble.copy(draftTranslation = draft, finalTranslation = draft)
                }
            }.awaitAll()
        }
    }

    private suspend fun runStage2Revision(
        stage1Bubbles: List<TextBubble>,
        comicMode: DetectedComicMode,
        glossary: List<GlossaryEntry>
    ): List<TextBubble> {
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
        return mutableBubbles.toList()
    }

    private fun recordBubblesHistory(bubbles: List<TextBubble>, comicMode: DetectedComicMode) {
        app.contextMemory.recordBubbles(
            bubbles.map { b ->
                BubbleHistoryItem(
                    originalEn = b.originalText,
                    draftPt = b.draftTranslation,
                    finalPt = b.finalTranslation,
                    revisedByLlm = b.isRevisedByLlm,
                    comicMode = comicMode
                )
            }
        )
    }

    private fun showOverlayMask(
        bubbles: List<TextBubble>,
        comicMode: DetectedComicMode,
        scanZone: ScanZone,
        fromCache: Boolean,
        stage2Running: Boolean,
        customBadgeSuffix: String = "",
        screenHash: Long? = null
    ) {
        currentOverlayBubbles = bubbles
        currentOverlayComicMode = comicMode
        currentOverlayScanZone = scanZone
        currentOverlayFromCache = fromCache
        currentOverlayBadgeSuffix = customBadgeSuffix
        currentOverlayScreenHash = screenHash

        if (overlayView == null) {
            overlayView = OverlayMaskView(
                context = this,
                onDismissRequested = { hideOverlayMask() },
                onDoubleTapBubble = { bubble -> showQuickEditOverlay(bubble) },
                onSpeakOriginal = { bubble -> speakBubbleOriginal(bubble) },
                onCopyOriginal = { bubble -> copyBubbleOriginal(bubble) }
            )
        }
        overlayView?.updateBubbles(
            newBubbles = bubbles,
            comicMode = comicMode,
            scanZone = scanZone,
            fromCache = fromCache,
            stage2Running = stage2Running,
            customBadgeSuffix = customBadgeSuffix
        )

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

    /**
     * Ideia 7: Lazily speaks the original bubble text using Android's built-in TTS engine.
     */
    private fun speakBubbleOriginal(bubble: TextBubble) {
        val helper = ttsHelper ?: BubbleTtsHelper(this).also { ttsHelper = it }
        helper.speak(bubble.originalText, bubble.detectedLanguageCode)
    }

    /**
     * Ideia 7: Copies the original bubble text to system clipboard.
     */
    private fun copyBubbleOriginal(bubble: TextBubble) {
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("HQTranslate Original", bubble.originalText))
            Toast.makeText(this, "Original copiado!", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Ideia 6: Opens a lightweight focusable TYPE_APPLICATION_OVERLAY edit card right over the comic
     * so the user can fix a translation on the spot and optionally save it to the comic's Glossary.
     */
    private fun showQuickEditOverlay(bubble: TextBubble) {
        dismissQuickEditOverlay()
        overlayView?.clearPeek()

        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val activeComic = app.preferences.settings.value.activeComicTitle

        // Full-screen translucent backdrop that intercepts BACK and outside taps
        val backdrop = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismissQuickEditOverlay()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.argb(145, 8, 10, 18))
            isFocusableInTouchMode = true
            setOnClickListener { dismissQuickEditOverlay() }
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.rgb(22, 24, 38))
                cornerRadius = 16f * density
                setStroke(dp(1), Color.argb(200, 108, 99, 255))
            }
            isClickable = true
        }

        val titleView = TextView(this).apply {
            text = "Editar tradução"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        card.addView(titleView)

        val originalPreview = TextView(this).apply {
            text = "Original (${bubble.detectedLanguageCode.uppercase()}): ${bubble.originalText}"
            setTextColor(Color.rgb(168, 178, 204))
            textSize = 12.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(10))
        }
        card.addView(originalPreview)

        val editText = EditText(this).apply {
            setText(bubble.displayText)
            setSelection(text.length)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.rgb(130, 138, 160))
            hint = "Digite a tradução..."
            textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            maxLines = 4
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(34, 38, 58))
                cornerRadius = 10f * density
                setStroke(dp(1), Color.argb(110, 255, 255, 255))
            }
        }
        card.addView(
            editText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val saveGlossaryCheck = CheckBox(this).apply {
            text = "Salvar no Glossário da HQ ($activeComic)"
            setTextColor(Color.rgb(228, 232, 245))
            textSize = 13.5f
            buttonTintList = ColorStateList.valueOf(Color.rgb(108, 99, 255))
            setPadding(dp(4), dp(10), 0, dp(10))
        }
        card.addView(saveGlossaryCheck)

        val actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }

        val cancelBtn = Button(this).apply {
            text = "Cancelar"
            isAllCaps = false
            setTextColor(Color.rgb(196, 204, 224))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(40, 44, 66))
                cornerRadius = 10f * density
            }
            setOnClickListener { dismissQuickEditOverlay() }
        }

        val saveBtn = Button(this).apply {
            text = "Salvar"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.rgb(108, 99, 255))
                cornerRadius = 10f * density
            }
            setOnClickListener {
                val edited = editText.text?.toString()?.trim().orEmpty()
                if (edited.isNotEmpty()) {
                    applyQuickEditResult(
                        bubble = bubble,
                        editedTranslation = edited,
                        saveToGlossary = saveGlossaryCheck.isChecked,
                        comicTitle = activeComic
                    )
                }
                dismissQuickEditOverlay()
            }
        }

        actionsRow.addView(
            cancelBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(10)
            }
        )
        actionsRow.addView(
            saveBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        card.addView(actionsRow)

        val cardWidth = (resources.displayMetrics.widthPixels * 0.90f).toInt()
        backdrop.addView(
            card,
            FrameLayout.LayoutParams(
                cardWidth,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        quickEditView = backdrop
        runCatching { windowManager.addView(backdrop, params) }

        editText.post {
            editText.requestFocus()
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun applyQuickEditResult(
        bubble: TextBubble,
        editedTranslation: String,
        saveToGlossary: Boolean,
        comicTitle: String
    ) {
        val updatedBubbles = currentOverlayBubbles.map { item ->
            if (item.id == bubble.id) {
                item.copy(
                    finalTranslation = editedTranslation,
                    isRevisedByLlm = true
                )
            } else {
                item
            }
        }
        currentOverlayBubbles = updatedBubbles

        if (overlayVisible) {
            overlayView?.updateBubbles(
                newBubbles = updatedBubbles,
                comicMode = currentOverlayComicMode,
                scanZone = currentOverlayScanZone,
                fromCache = currentOverlayFromCache,
                stage2Running = false,
                customBadgeSuffix = currentOverlayBadgeSuffix
            )
        }

        // Update screen dHash cache if this overlay came from a normal page scan
        currentOverlayScreenHash?.let { hash ->
            app.contextMemory.putCachedScreen(
                ScreenTranslationResult(
                    screenHash = hash,
                    comicMode = currentOverlayComicMode,
                    bubbles = updatedBubbles,
                    scanZone = currentOverlayScanZone
                )
            )
        }

        // Update persistent phrase cache immediately
        app.phraseCache.put(bubble.detectedLanguageCode, bubble.originalText, editedTranslation)

        if (saveToGlossary) {
            app.glossaryRepository.addOrUpdateEntry(
                comicTitle = comicTitle,
                entry = GlossaryEntry(
                    id = "quick_${System.currentTimeMillis()}",
                    originalTerm = bubble.originalText.trim(),
                    translatedTerm = editedTranslation,
                    genderHint = GenderHint.NEUTRO,
                    keepOriginal = false
                )
            )
            Toast.makeText(this, "Salvo no Glossário ($comicTitle)!", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Tradução atualizada!", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dismissQuickEditOverlay() {
        val view = quickEditView ?: return
        quickEditView = null
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        }
        runCatching { windowManager.removeViewImmediate(view) }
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
        dismissQuickEditOverlay()
        ttsHelper?.stop()
        if (!overlayVisible) return
        overlayView?.let { view ->
            view.clearPeek()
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
        runCatching { unregisterReceiver(screenOffReceiver) }
        activeTranslateJob?.cancel()
        dismissQuickEditOverlay()
        hideOverlayMask()
        ttsHelper?.shutdown()
        ttsHelper = null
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
