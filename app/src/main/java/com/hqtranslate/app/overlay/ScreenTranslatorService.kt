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
import android.content.res.Configuration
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
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.app.NotificationCompat
import androidx.core.content.IntentCompat
import com.hqtranslate.app.HQTranslateApp
import com.hqtranslate.app.MainActivity
import com.hqtranslate.app.R
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ImageAnalysis
import com.hqtranslate.app.core.PhraseCacheMode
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot
import kotlin.math.max

/**
 * Ultra-lightweight Foreground Service powering HQTranslate ("em pedaços" for 4GB RAM):
 * - Ideia 1: Idle semi-transparent & tuck side button
 * - Ideia 2: Drag-to-target "Lupa/Alvo" single-bubble translation + on-demand VirtualDisplay capture
 * - Ideia 3: Persistent disk phrase cache (0 ms hits) + active scan zone crop
 * - Ideia 4: Color-aware high-contrast NV21 grayscale OCR
 * - Ideia 5: Adaptive contrast dark pills over artwork
 * - Ideia 6: Double-tap quick-edit overlay card with instant Glossary & PhraseCache save
 * - Ideia 7: Long-press peek original with native Android TTS ("Ouvir") & Copy toolbar
 * - Ideia 8: Multi-language auto-detection (EN/ES/JA/KO -> PT) with sticky script & parallel Stage 1 translation
 * - Ideia 9: Automatic per-reader-app profiles via UsageStatsManager
 * - Pass-through reading mode (1-swipe scrolling with FLAG_NOT_TOUCHABLE)
 */
class ScreenTranslatorService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private lateinit var app: HQTranslateApp

    private var capturer: ScreenCapturer? = null
    private var sideButton: SideFloatingButton? = null
    private var sideButtonParams: WindowManager.LayoutParams? = null
    private var overlayView: OverlayMaskView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var overlayVisible: Boolean = false
    private var quickEditView: View? = null
    private var quickEditBackCallback: Any? = null

    @Volatile
    private var ttsHelper: BubbleTtsHelper? = null
    private var activeTranslateJob: Job? = null
    private var activeScanSessionId: Long = 0L
    private var dismissedScanSessionId: Long = 0L
    private var isStopping: Boolean = false

    // Active overlay state (used by Ideia 6 quick-edit to update bubbles & cache immediately)
    private var currentOverlayBubbles: List<TextBubble> = emptyList()
    private var currentOverlayComicMode: DetectedComicMode = DetectedComicMode.WESTERN_LTR
    private var currentOverlayScanZone: ScanZone = ScanZone.FULL
    private var currentOverlaySourceLanguageMode: SourceLanguageMode = SourceLanguageMode.AUTO
    private var currentOverlayActiveComicTitle: String = "Geral"
    private var currentOverlayFromCache: Boolean = false
    private var currentOverlayBadgeSuffix: String = ""
    private var currentOverlayScreenHash: Long? = null

    // Per-session manual edits so progressive rows 2-3 never overwrite a row-1 Quick-Edit
    private val manualEditsByBubbleId = HashMap<Int, String>()
    private var manualEditsSessionId: Long = -1L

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

        // Allow RamManager idle/trim cleanup to also release TTS memory
        app.onExtraIdleCleanup = {
            ttsHelper?.shutdown()
        }

        // Keep SideFloatingButton and OverlayMaskView synced live when user toggles Settings
        serviceScope.launch {
            app.preferences.settings.collect { settings ->
                sideButton?.idleFadeEnabled = settings.idleFadeSideButton
                sideButton?.targetLupaEnabled = settings.enableTargetLupa
                updateOverlayPassThroughMode(settings.passThroughOverlay)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            isStopping = true
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Ative a permissão de sobreposição primeiro.", Toast.LENGTH_LONG).show()
            isStopping = true
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = intent?.let {
            IntentCompat.getParcelableExtra(it, EXTRA_RESULT_DATA, Intent::class.java)
        }

        val hasProjectionGrant = resultCode == Activity.RESULT_OK && resultData != null
        if (!hasProjectionGrant) {
            // Android 14/15: NEVER call startForeground(..., MEDIA_PROJECTION) without a valid grant
            if (capturer == null) {
                isStopping = true
                stopSelf()
            }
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
            isStopping = true
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val projectionManager =
                getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(resultCode, resultData!!)
            if (projection != null) {
                capturer?.release()
                capturer = ScreenCapturer(
                    context = this,
                    mediaProjection = projection,
                    onProjectionStopped = {
                        if (!isStopping) {
                            Toast.makeText(
                                this,
                                "Captura encerrada pelo sistema. Reative o HQTranslate.",
                                Toast.LENGTH_LONG
                            ).show()
                            isStopping = true
                            stopSelf()
                        }
                    }
                )
                attachSideButton()
                _isRunning.value = true
                Toast.makeText(this, "Botão lateral HQTranslate ativado!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Captura de tela não autorizada.", Toast.LENGTH_SHORT).show()
                isStopping = true
                stopSelf()
            }
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "Falha na captura: ${e.javaClass.simpleName}: ${e.message}",
                Toast.LENGTH_LONG
            ).show()
            isStopping = true
            stopSelf()
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        isStopping = true
        Toast.makeText(
            this,
            "Captura encerrada pelo sistema. Reative o HQTranslate.",
            Toast.LENGTH_LONG
        ).show()
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        activeTranslateJob?.cancel()
        hideOverlayMask()
        capturer?.refreshDisplayMetrics()
        reclampSideButtonToScreen()
    }

    private fun getCurrentScreenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(360) to bounds.height().coerceAtLeast(360)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(360) to metrics.heightPixels.coerceAtLeast(360)
        }
    }

    private fun reclampSideButtonToScreen() {
        val btn = sideButton ?: return
        val params = sideButtonParams ?: return
        val (screenW, screenH) = getCurrentScreenSize()
        val sizePx = params.width.coerceAtLeast((52 * resources.displayMetrics.density).toInt())
        val marginV = (24 * resources.displayMetrics.density).toInt()
        val maxY = (screenH - sizePx - marginV).coerceAtLeast(marginV)

        params.x = if (params.x + sizePx / 2 < screenW / 2) 0 else (screenW - sizePx).coerceAtLeast(0)
        params.y = params.y.coerceIn(marginV, maxY)
        runCatching { windowManager.updateViewLayout(btn, params) }
    }

    private fun attachSideButton() {
        if (sideButton != null) return

        val density = resources.displayMetrics.density
        val sizePx = (52 * density).toInt()
        val (screenWidth, screenHeight) = getCurrentScreenSize()

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenWidth - sizePx).coerceAtLeast(0)
            y = (screenHeight * 0.42f).toInt()
        }

        val currentSettings = app.preferences.settings.value
        val btn = SideFloatingButton(
            context = this,
            onTapTranslate = { handleSideButtonTap() },
            onLongPressMenu = { cycleScanZoneQuickly() },
            onDragged = { dx, dy ->
                val (_, curH) = getCurrentScreenSize()
                val marginV = (24 * resources.displayMetrics.density).toInt()
                val maxY = (curH - sizePx - marginV).coerceAtLeast(marginV)
                params.x += dx
                params.y = (params.y + dy).coerceIn(marginV, maxY)
                runCatching { windowManager.updateViewLayout(sideButton, params) }
            },
            onDragFinished = {
                val (curW, curH) = getCurrentScreenSize()
                val marginV = (24 * resources.displayMetrics.density).toInt()
                val maxY = (curH - sizePx - marginV).coerceAtLeast(marginV)
                params.x = if (params.x + sizePx / 2 < curW / 2) 0 else (curW - sizePx).coerceAtLeast(0)
                params.y = params.y.coerceIn(marginV, maxY)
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
        if (activeTranslateJob?.isActive == true) {
            dismissedScanSessionId = activeScanSessionId
            activeTranslateJob?.cancel()
            hideOverlayMask()
            sideButton?.visibility = View.VISIBLE
            sideButton?.isBusy = false
            Toast.makeText(this, "Tradução cancelada.", Toast.LENGTH_SHORT).show()
            return
        }
        if (overlayVisible) {
            hideOverlayMask()
            return
        }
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

    private fun applyManualEdits(bubbles: List<TextBubble>, sessionId: Long): List<TextBubble> {
        if (manualEditsSessionId != sessionId || manualEditsByBubbleId.isEmpty()) return bubbles
        return bubbles.map { b ->
            val edited = manualEditsByBubbleId[b.id]
            if (edited != null) {
                b.copy(finalTranslation = edited, isRevisedByLlm = true)
            } else {
                b
            }
        }
    }

    private suspend fun runTranslationFlow() {
        val screenCapturer = capturer ?: return
        val sessionId = ++activeScanSessionId
        manualEditsByBubbleId.clear()
        manualEditsSessionId = sessionId

        val settings = applyAutoReaderProfileIfEnabled()
        val glossary = app.glossaryRepository.getEntriesForComic(settings.activeComicTitle)
        val scanZone = settings.scanZone
        val phraseCacheMode = settings.phraseCacheMode
        val activePhraseCache = if (phraseCacheMode != PhraseCacheMode.OFF) app.phraseCache else null

        sideButton?.isBusy = true
        app.ramManager.beginActiveScan()

        var fullBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null
        try {
            // STEP 1 (On-demand 100% native capture): Attach surface BEFORE hiding side button + delay(36L)
            // so static screens (OneUI/HyperOS) emit a fresh compositor frame immediately
            val captured = screenCapturer.captureSingleFrame {
                sideButton?.visibility = View.INVISIBLE
                delay(CAPTURE_HIDE_DELAY_MS)
            }
            sideButton?.visibility = View.VISIBLE

            if (captured == null) {
                Toast.makeText(this, "Não foi possível capturar a tela.", Toast.LENGTH_SHORT).show()
                return
            }

            // Guard captured.bitmap immediately in outer try/finally
            val capturedFull = captured.bitmap
            fullBitmap = capturedFull

            // STEP 2 (Crop to active ScanZone & trim fixed borders, free full frame immediately)
            val cropBounds = ImageAnalysis.computeScanCropBounds(
                width = capturedFull.width,
                height = capturedFull.height,
                scanZone = scanZone,
                trimMarginPercent = settings.trimMarginPercent
            )
            val cropLeft = cropBounds[0]
            val cropTop = cropBounds[1]
            val cropWidth = (cropBounds[2] - cropLeft).coerceAtLeast(16)
            val cropHeight = (cropBounds[3] - cropTop).coerceAtLeast(16)

            val activeBitmap = withContext(Dispatchers.Default) {
                val cropped = Bitmap.createBitmap(
                    capturedFull,
                    cropLeft,
                    cropTop,
                    cropWidth,
                    cropHeight
                )
                if (cropped !== capturedFull && !capturedFull.isRecycled) {
                    capturedFull.recycle()
                }
                cropped
            }
            fullBitmap = null
            croppedBitmap = activeBitmap

            // STEP 3 (dHash cache check on cropped active area — 1-shot instant hit)
            val screenHash = withContext(Dispatchers.Default) {
                ImageAnalysis.computeScreenDHash(activeBitmap)
            }

            val cached = app.contextMemory.findCachedScreen(
                screenHash = screenHash,
                scanZone = scanZone,
                sourceLanguageMode = settings.sourceLanguageMode,
                activeComicTitle = settings.activeComicTitle
            )
            if (cached != null && cached.bubbles.isNotEmpty()) {
                if (!activeBitmap.isRecycled) activeBitmap.recycle()
                croppedBitmap = null
                if (activeScanSessionId == sessionId && dismissedScanSessionId != sessionId) {
                    showOverlayMask(
                        bubbles = cached.bubbles,
                        comicMode = cached.comicMode,
                        scanZone = scanZone,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        activeComicTitle = settings.activeComicTitle,
                        fromCache = true,
                        stage2Running = false,
                        screenHash = screenHash
                    )
                }
                return
            }

            // STEP 4 (Detect Cor vs P&B once and build 1x3 overlapping horizontal strips)
            val comicMode = withContext(Dispatchers.Default) {
                ImageAnalysis.detectComicMode(activeBitmap, settings.readingMode)
            }
            val tiles = ImageAnalysis.buildOverlappingTiles(
                width = activeBitmap.width,
                height = activeBitmap.height,
                cols = TILE_COLS,
                rows = TILE_ROWS,
                overlapFrac = TILE_OVERLAP_FRAC
            )
            val rowTileGroups = tiles.chunked(TILE_COLS)
            val totalRows = rowTileGroups.size

            // STEP 5 (Progressive top-to-bottom strip-by-strip OCR + parallel translation + Stage 2 polish)
            var accumulatedBubbles: List<TextBubble> = emptyList()
            val recentContext = app.contextMemory.recentContextForPrompt(limit = 6).toMutableList()
            val stage2Enabled = settings.enableStage2Revisor
            var stickyAutoScript: String? = null
            val ensuredModelStatus = HashMap<String, Boolean>()
            val warnedFailedLangs = HashSet<String>()
            var anyTranslationFailed = false

            for ((rowIndex, tilesInRow) in rowTileGroups.withIndex()) {
                if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) break

                val rowDetected = withContext(Dispatchers.Default) {
                    var rowMerged: List<TextBubble> = emptyList()
                    for (tileBounds in tilesInRow) {
                        ensureActive()
                        val tileLeft = tileBounds[0]
                        val tileTop = tileBounds[1]
                        val tileRight = tileBounds[2]
                        val tileBottom = tileBounds[3]

                        // Zero-copy activity check BEFORE allocating tileBitmap
                        if (!ImageAnalysis.hasTextActivityInRegion(
                                activeBitmap,
                                tileLeft,
                                tileTop,
                                tileRight,
                                tileBottom
                            )
                        ) {
                            continue
                        }

                        val tileWidth = (tileRight - tileLeft).coerceAtLeast(1)
                        val tileHeight = (tileBottom - tileTop).coerceAtLeast(1)
                        val tileBitmap = Bitmap.createBitmap(
                            activeBitmap,
                            tileLeft,
                            tileTop,
                            tileWidth,
                            tileHeight
                        )
                        try {
                            val tileBubbles = app.ocrEngine.detectBubblesInStripWithZoomRescue(
                                stripBitmap = tileBitmap,
                                offsetX = tileLeft,
                                offsetY = tileTop,
                                comicMode = comicMode,
                                filterSfx = settings.filterSfx,
                                sourceLanguageMode = settings.sourceLanguageMode,
                                useGrayscaleOcr = settings.grayscaleOcr,
                                preferredAutoScript = stickyAutoScript
                            )
                            if (tileBubbles.isNotEmpty()) {
                                if (settings.sourceLanguageMode == SourceLanguageMode.AUTO &&
                                    stickyAutoScript == null
                                ) {
                                    stickyAutoScript = tileBubbles.firstOrNull {
                                        it.detectedLanguageCode == "ja" || it.detectedLanguageCode == "ko"
                                    }?.detectedLanguageCode
                                }
                                rowMerged = app.ocrEngine.mergeAndDeduplicateBubbles(
                                    existing = rowMerged,
                                    incoming = tileBubbles
                                )
                            }
                        } finally {
                            if (tileBitmap !== activeBitmap && !tileBitmap.isRecycled) {
                                tileBitmap.recycle()
                            }
                        }
                    }
                    rowMerged
                }

                if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) break

                // Map tile boxes to real full-screen coordinates so deduplication matches accumulatedBubbles
                val rowMapped = rowDetected.map { b ->
                    b.copy(
                        bounds = Rect(
                            ((b.bounds.left + cropLeft) * captured.scaleX).toInt(),
                            ((b.bounds.top + cropTop) * captured.scaleY).toInt(),
                            ((b.bounds.right + cropLeft) * captured.scaleX).toInt(),
                            ((b.bounds.bottom + cropTop) * captured.scaleY).toInt()
                        )
                    )
                }

                val newOrFullerRowBubbles = filterNewOrFullerRowBubbles(
                    accumulatedBubbles = accumulatedBubbles,
                    rowMapped = rowMapped
                )

                if (newOrFullerRowBubbles.isNotEmpty()) {
                    val orderedRowBubbles = ImageAnalysis.sortByReadingOrder(
                        items = newOrFullerRowBubbles,
                        mode = comicMode
                    ) { it.bounds }

                    val stage1Result = translateBubblesStage1(
                        detectedBubbles = orderedRowBubbles,
                        glossary = glossary,
                        activeComicTitle = settings.activeComicTitle,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        phraseCache = activePhraseCache,
                        phraseCacheMode = phraseCacheMode,
                        ensuredModelStatus = ensuredModelStatus,
                        previousEnContext = recentContext.lastOrNull()?.originalEn
                    )
                    val stage1Row = stage1Result.bubbles
                    val failedLangs = stage1Result.failedLangs
                    val effectiveGlossary = stage1Result.effectiveGlossary

                    if (failedLangs.isNotEmpty()) {
                        anyTranslationFailed = true
                        for (lang in failedLangs) {
                            if (warnedFailedLangs.add(lang)) {
                                Toast.makeText(
                                    this,
                                    "Modelo offline ($lang) não baixado. Conecte à internet para baixar.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }

                    val translatedRow = if (stage2Enabled) {
                        runStage2Revision(
                            stage1Bubbles = stage1Row,
                            comicMode = comicMode,
                            glossary = effectiveGlossary,
                            recentContext = recentContext
                        )
                    } else {
                        for (b in stage1Row) {
                            recentContext.add(
                                BubbleHistoryItem(
                                    originalEn = b.originalText,
                                    draftPt = b.draftTranslation,
                                    finalPt = b.finalTranslation,
                                    revisedByLlm = b.isRevisedByLlm,
                                    comicMode = comicMode
                                )
                            )
                        }
                        stage1Row
                    }

                    accumulatedBubbles = applyManualEdits(
                        app.ocrEngine.mergeAndDeduplicateBubbles(
                            existing = accumulatedBubbles,
                            incoming = translatedRow
                        ),
                        sessionId
                    )
                }

                if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) break

                val progressLabel = if (rowIndex < totalRows - 1) {
                    "Lendo ${rowIndex + 1}/$totalRows..."
                } else {
                    ""
                }
                if (accumulatedBubbles.isNotEmpty()) {
                    showOverlayMask(
                        bubbles = accumulatedBubbles,
                        comicMode = comicMode,
                        scanZone = scanZone,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        activeComicTitle = settings.activeComicTitle,
                        fromCache = false,
                        stage2Running = false,
                        screenHash = screenHash,
                        progressLabel = progressLabel
                    )
                }
            }

            // Release cropped bitmap immediately once all rows finish
            if (!activeBitmap.isRecycled) activeBitmap.recycle()
            croppedBitmap = null

            // Flush batched PhraseCache & FrequencyLearner disk writes once per page
            activePhraseCache?.flush()
            app.frequencyLearner.flush()

            if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) return

            if (accumulatedBubbles.isEmpty()) {
                Toast.makeText(this, "Nenhum texto encontrado.", Toast.LENGTH_SHORT).show()
                return
            }

            val finalBubbles = applyManualEdits(accumulatedBubbles, sessionId)

            // Finalize badge (progressLabel = "") and persist complete page result into ContextMemory
            if (overlayVisible && currentOverlayScreenHash == screenHash) {
                showOverlayMask(
                    bubbles = finalBubbles,
                    comicMode = comicMode,
                    scanZone = scanZone,
                    sourceLanguageMode = settings.sourceLanguageMode,
                    activeComicTitle = settings.activeComicTitle,
                    fromCache = false,
                    stage2Running = false,
                    screenHash = screenHash,
                    progressLabel = ""
                )
            }

            // Do NOT cache untranslated results if offline model download/translation failed
            if (!anyTranslationFailed) {
                app.contextMemory.putCachedScreen(
                    ScreenTranslationResult(
                        screenHash = screenHash,
                        comicMode = comicMode,
                        bubbles = finalBubbles,
                        scanZone = scanZone,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        activeComicTitle = settings.activeComicTitle
                    )
                )
                recordBubblesHistory(finalBubbles, comicMode)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Toast.makeText(this, "Erro ao traduzir: ${e.message}", Toast.LENGTH_SHORT).show()
        } finally {
            fullBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            croppedBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            runCatching { activePhraseCache?.flush() }
            runCatching { app.frequencyLearner.flush() }
            app.ramManager.endActiveScan(settings.autoUnloadIdleMinutes)
            if (activeScanSessionId == sessionId) {
                sideButton?.visibility = View.VISIBLE
                sideButton?.isBusy = false
            }
        }
    }

    /**
     * Skips row bubbles already overlapping an already-translated bubble in accumulatedBubbles
     * (via ImageAnalysis.shouldDeduplicateBoxes), unless the new detection is strictly fuller/unclipped
     * so bubbles straddling a horizontal tile seam can be upgraded smoothly.
     */
    private fun filterNewOrFullerRowBubbles(
        accumulatedBubbles: List<TextBubble>,
        rowMapped: List<TextBubble>
    ): List<TextBubble> {
        if (accumulatedBubbles.isEmpty()) return rowMapped
        return rowMapped.filter { candidate ->
            val overlapping = accumulatedBubbles.filter { existing ->
                ImageAnalysis.shouldDeduplicateBoxes(
                    existing.bounds.left,
                    existing.bounds.top,
                    existing.bounds.right,
                    existing.bounds.bottom,
                    candidate.bounds.left,
                    candidate.bounds.top,
                    candidate.bounds.right,
                    candidate.bounds.bottom
                )
            }
            if (overlapping.isEmpty()) {
                true
            } else {
                val bestExistingLen = overlapping.maxOf { it.originalText.trim().length }
                candidate.originalText.trim().length > bestExistingLen
            }
        }
    }

    /**
     * Ideia 2 (Lupa/Alvo): Captures 100% native screen, crops a focused region around (rawX, rawY) using
     * ImageAnalysis.computeTargetLupaCropBounds, runs OCR (with cleanComicOcrText & 1.5x small-text boost)
     * and translation ONLY on that area, and displays only the targeted bubble(s).
     */
    private suspend fun runTargetLupaFlow(rawX: Float, rawY: Float) {
        val screenCapturer = capturer ?: return
        val sessionId = ++activeScanSessionId
        manualEditsByBubbleId.clear()
        manualEditsSessionId = sessionId

        val settings = applyAutoReaderProfileIfEnabled()
        val glossary = app.glossaryRepository.getEntriesForComic(settings.activeComicTitle)
        val phraseCacheMode = settings.phraseCacheMode
        val activePhraseCache = if (phraseCacheMode != PhraseCacheMode.OFF) app.phraseCache else null

        sideButton?.isBusy = true
        app.ramManager.beginActiveScan()

        var fullBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null
        try {
            val captured = screenCapturer.captureSingleFrame {
                sideButton?.visibility = View.INVISIBLE
                delay(CAPTURE_HIDE_DELAY_MS)
            }
            sideButton?.visibility = View.VISIBLE

            if (captured == null) {
                Toast.makeText(this, "Não foi possível capturar a tela.", Toast.LENGTH_SHORT).show()
                return
            }

            val capturedFull = captured.bitmap
            fullBitmap = capturedFull
            val centerX = (rawX / captured.scaleX).toInt().coerceIn(0, capturedFull.width - 1)
            val centerY = (rawY / captured.scaleY).toInt().coerceIn(0, capturedFull.height - 1)
            val lupaBounds = ImageAnalysis.computeTargetLupaCropBounds(
                width = capturedFull.width,
                height = capturedFull.height,
                centerX = centerX,
                centerY = centerY
            )
            val cropLeft = lupaBounds[0]
            val cropTop = lupaBounds[1]
            val cropWidth = (lupaBounds[2] - cropLeft).coerceAtLeast(16)
            val cropHeight = (lupaBounds[3] - cropTop).coerceAtLeast(16)

            val activeBitmap = withContext(Dispatchers.Default) {
                val cropped = Bitmap.createBitmap(
                    capturedFull,
                    cropLeft,
                    cropTop,
                    cropWidth,
                    cropHeight
                )
                if (cropped !== capturedFull && !capturedFull.isRecycled) {
                    capturedFull.recycle()
                }
                cropped
            }
            fullBitmap = null
            croppedBitmap = activeBitmap

            val comicMode = withContext(Dispatchers.Default) {
                ImageAnalysis.detectComicMode(activeBitmap, settings.readingMode)
            }
            val detectedCropped = withContext(Dispatchers.Default) {
                app.ocrEngine.detectBubbles(
                    screenBitmap = activeBitmap,
                    comicMode = comicMode,
                    filterSfx = settings.filterSfx,
                    sourceLanguageMode = settings.sourceLanguageMode,
                    useGrayscaleOcr = settings.grayscaleOcr
                )
            }
            if (!activeBitmap.isRecycled) activeBitmap.recycle()
            croppedBitmap = null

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
            val ensuredModelStatus = HashMap<String, Boolean>()
            val previousEnContext = app.contextMemory.recentContextForPrompt(limit = 1)
                .lastOrNull()
                ?.originalEn

            val stage1Result = translateBubblesStage1(
                detectedBubbles = targetedBubbles,
                glossary = glossary,
                activeComicTitle = settings.activeComicTitle,
                sourceLanguageMode = settings.sourceLanguageMode,
                phraseCache = activePhraseCache,
                phraseCacheMode = phraseCacheMode,
                ensuredModelStatus = ensuredModelStatus,
                previousEnContext = previousEnContext
            )
            val stage1Bubbles = stage1Result.bubbles
            val failedLangs = stage1Result.failedLangs
            val effectiveGlossary = stage1Result.effectiveGlossary
            activePhraseCache?.flush()
            app.frequencyLearner.flush()

            for (lang in failedLangs) {
                Toast.makeText(
                    this,
                    "Modelo offline ($lang) não baixado. Conecte à internet para baixar.",
                    Toast.LENGTH_LONG
                ).show()
            }

            if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) return

            val stage2Enabled = settings.enableStage2Revisor
            showOverlayMask(
                bubbles = applyManualEdits(stage1Bubbles, sessionId),
                comicMode = comicMode,
                scanZone = ScanZone.FULL,
                sourceLanguageMode = settings.sourceLanguageMode,
                activeComicTitle = settings.activeComicTitle,
                fromCache = false,
                stage2Running = stage2Enabled,
                customBadgeSuffix = "Lupa",
                screenHash = null
            )

            val finalBubbles = if (stage2Enabled) {
                val revised = applyManualEdits(
                    runStage2Revision(stage1Bubbles, comicMode, effectiveGlossary),
                    sessionId
                )
                if (activeScanSessionId == sessionId &&
                    dismissedScanSessionId != sessionId &&
                    overlayVisible &&
                    currentOverlayBadgeSuffix == "Lupa"
                ) {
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
                applyManualEdits(stage1Bubbles, sessionId)
            }

            if (failedLangs.isEmpty() && activeScanSessionId == sessionId) {
                recordBubblesHistory(finalBubbles, comicMode)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Toast.makeText(this, "Erro na Lupa: ${e.message}", Toast.LENGTH_SHORT).show()
        } finally {
            fullBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            croppedBitmap?.let { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
            runCatching { activePhraseCache?.flush() }
            runCatching { app.frequencyLearner.flush() }
            app.ramManager.endActiveScan(settings.autoUnloadIdleMinutes)
            if (activeScanSessionId == sessionId) {
                sideButton?.visibility = View.VISIBLE
                sideButton?.isBusy = false
            }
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

    private data class Stage1Result(
        val bubbles: List<TextBubble>,
        val failedLangs: Set<String>,
        val effectiveGlossary: List<GlossaryEntry>
    )

    private fun mergeGlossaryWithAutoNames(
        manualGlossary: List<GlossaryEntry>,
        autoNames: List<GlossaryEntry>
    ): List<GlossaryEntry> {
        if (autoNames.isEmpty()) return manualGlossary
        if (manualGlossary.isEmpty()) return autoNames
        val existingTerms = HashSet<String>(manualGlossary.size * 2)
        for (entry in manualGlossary) {
            existingTerms.add(entry.originalTerm.trim().lowercase())
        }
        val merged = ArrayList<GlossaryEntry>(manualGlossary.size + autoNames.size)
        merged.addAll(manualGlossary)
        for (auto in autoNames) {
            val key = auto.originalTerm.trim().lowercase()
            if (key.isNotEmpty() && existingTerms.add(key)) {
                merged.add(auto)
            }
        }
        return merged
    }

    private fun countBubbleWords(text: String): Int {
        var count = 0
        var inWord = false
        for (i in text.indices) {
            val c = text[i]
            if (c.isLetterOrDigit()) {
                if (!inWord) {
                    count++
                    inWord = true
                }
            } else if (c != '\'' && c != '’' && c != '-') {
                inWord = false
            }
        }
        return count
    }

    /**
     * Ideia 3 + Ideia 8 + FrequencyLearner + parallel Stage 1 translation:
     * Auto-detects language per page/bubble, records phrase/n-gram/name frequency observations,
     * merges auto-detected character names with manual glossary, respects PhraseCacheMode,
     * triggers multi-pass consensus refinement on repeated or short ambiguous comic phrases,
     * ensures offline models are downloaded ONCE per scan per language, and translates concurrently.
     */
    private suspend fun translateBubblesStage1(
        detectedBubbles: List<TextBubble>,
        glossary: List<GlossaryEntry>,
        activeComicTitle: String,
        sourceLanguageMode: SourceLanguageMode,
        phraseCache: PhraseCacheRepository?,
        phraseCacheMode: PhraseCacheMode,
        ensuredModelStatus: MutableMap<String, Boolean>,
        previousEnContext: String? = null
    ): Stage1Result = withContext(Dispatchers.Default) {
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

        // Ensure offline model download at most ONCE per scan per language
        val distinctLangs = withDetectedLang.map { it.detectedLanguageCode }.distinct()
        for (lang in distinctLangs) {
            if (!ensuredModelStatus.containsKey(lang)) {
                ensuredModelStatus[lang] = app.fastTranslator.ensureModelDownloaded(lang)
            }
        }

        // Record observations for all bubbles in reading order BEFORE translation so repeated
        // character names appearing twice on the same page (e.g. "Hiroki") are protected immediately.
        val observations = withDetectedLang.map { bubble ->
            app.frequencyLearner.recordObservation(
                comicTitle = activeComicTitle,
                sourceLang = bubble.detectedLanguageCode,
                originalText = bubble.originalText
            )
        }
        val effectiveGlossary = mergeGlossaryWithAutoNames(
            manualGlossary = glossary,
            autoNames = app.frequencyLearner.getAutoDetectedNames(activeComicTitle)
        )
        val effectivePhraseCache = if (phraseCacheMode == PhraseCacheMode.OFF) null else phraseCache

        val translatedPairs = coroutineScope {
            withDetectedLang.mapIndexed { index, bubble ->
                async {
                    val obs = observations[index]
                    val allowCacheWrite = when (phraseCacheMode) {
                        PhraseCacheMode.OFF -> false
                        PhraseCacheMode.SMART_REPEATED ->
                            app.frequencyLearner.shouldSaveToCache(phraseCacheMode, obs)
                        PhraseCacheMode.SAVE_ALL -> true
                    }
                    val wordCount = countBubbleWords(bubble.originalText)
                    val useDeepMultiPass =
                        obs.isRepeatedPhrase || obs.hasRepeatedNgram || wordCount <= 4
                    val bubblePrevEn = if (index > 0) {
                        withDetectedLang[index - 1].originalText
                    } else {
                        previousEnContext
                    }
                    val outcome = app.fastTranslator.translateWithStatus(
                        text = bubble.originalText,
                        glossary = effectiveGlossary,
                        sourceLangCode = bubble.detectedLanguageCode,
                        phraseCache = effectivePhraseCache,
                        allowCacheWrite = allowCacheWrite,
                        useDeepMultiPass = useDeepMultiPass,
                        previousEnContext = bubblePrevEn
                    )
                    val updated = bubble.copy(
                        draftTranslation = outcome.text,
                        finalTranslation = outcome.text
                    )
                    updated to outcome.translatedOk
                }
            }.awaitAll()
        }

        val failedLangs = LinkedHashSet<String>()
        val resultBubbles = ArrayList<TextBubble>(translatedPairs.size)
        for ((bubble, ok) in translatedPairs) {
            resultBubbles.add(bubble)
            if (!ok) {
                failedLangs.add(bubble.detectedLanguageCode)
            }
        }
        Stage1Result(
            bubbles = resultBubbles,
            failedLangs = failedLangs,
            effectiveGlossary = effectiveGlossary
        )
    }

    private suspend fun runStage2Revision(
        stage1Bubbles: List<TextBubble>,
        comicMode: DetectedComicMode,
        glossary: List<GlossaryEntry>,
        recentContext: MutableList<BubbleHistoryItem> =
            app.contextMemory.recentContextForPrompt(limit = 6).toMutableList()
    ): List<TextBubble> {
        val mutableBubbles = stage1Bubbles.toMutableList()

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

    private fun buildOverlayFlags(passThrough: Boolean): Int {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (passThrough) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        return flags
    }

    private fun updateOverlayPassThroughMode(passThrough: Boolean) {
        val view = overlayView ?: return
        val params = overlayParams ?: return
        val newFlags = buildOverlayFlags(passThrough)
        if (params.flags != newFlags) {
            params.flags = newFlags
            if (overlayVisible) {
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }
    }

    private fun showOverlayMask(
        bubbles: List<TextBubble>,
        comicMode: DetectedComicMode,
        scanZone: ScanZone,
        sourceLanguageMode: SourceLanguageMode,
        activeComicTitle: String,
        fromCache: Boolean,
        stage2Running: Boolean,
        customBadgeSuffix: String = "",
        screenHash: Long? = null,
        progressLabel: String = ""
    ) {
        currentOverlayBubbles = bubbles
        currentOverlayComicMode = comicMode
        currentOverlayScanZone = scanZone
        currentOverlaySourceLanguageMode = sourceLanguageMode
        currentOverlayActiveComicTitle = activeComicTitle
        currentOverlayFromCache = fromCache
        currentOverlayBadgeSuffix = customBadgeSuffix
        currentOverlayScreenHash = screenHash

        if (overlayView == null) {
            overlayView = OverlayMaskView(
                context = this,
                onDismissRequested = {
                    activeTranslateJob?.cancel()
                    hideOverlayMask()
                },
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
            customBadgeSuffix = customBadgeSuffix,
            progressLabel = progressLabel
        )

        if (!overlayVisible) {
            val (screenW, screenH) = getCurrentScreenSize()
            val passThrough = app.preferences.settings.value.passThroughOverlay

            val params = WindowManager.LayoutParams(
                screenW,
                screenH,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                buildOverlayFlags(passThrough),
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }

            overlayParams = params
            val added = runCatching {
                windowManager.addView(overlayView, params)
                true
            }.getOrDefault(false)
            if (added) {
                bringSideButtonToFront()
                overlayVisible = true
                sideButton?.isMaskVisible = true
            }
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
     * Hardened with ContextThemeWrapper, top-aligned ScrollView + IME bottom inset padding,
     * separate hide-keyboard vs discard-edit behavior, and API 33+ OnBackInvokedCallback.
     */
    private fun showQuickEditOverlay(bubble: TextBubble) {
        dismissQuickEditOverlay()
        overlayView?.clearPeek()

        val themedContext = ContextThemeWrapper(this, R.style.Theme_HQTranslate)
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val activeComic = app.preferences.settings.value.activeComicTitle
        var isImeVisible = false
        lateinit var editTextRef: EditText

        fun hideKeyboardOnly() {
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(editTextRef.windowToken, 0)
            }
            isImeVisible = false
        }

        fun handleBackOrOutsideTap() {
            if (isImeVisible) {
                hideKeyboardOnly()
            } else {
                dismissQuickEditOverlay()
            }
        }

        // Full-screen translucent backdrop that intercepts BACK and outside taps
        val backdrop = object : FrameLayout(themedContext) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    handleBackOrOutsideTap()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.argb(145, 8, 10, 18))
            isFocusableInTouchMode = true
        }

        val scrollView = ScrollView(themedContext).apply {
            isFillViewport = true
            clipToPadding = false
        }

        val scrollContent = FrameLayout(themedContext).apply {
            setOnClickListener { handleBackOrOutsideTap() }
        }

        val card = LinearLayout(themedContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.rgb(22, 24, 38))
                cornerRadius = 16f * density
                setStroke(dp(1), Color.argb(200, 108, 99, 255))
            }
            isClickable = true
        }

        val titleView = TextView(themedContext).apply {
            text = "Editar tradução"
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        card.addView(titleView)

        val originalPreview = TextView(themedContext).apply {
            text = "Original (${bubble.detectedLanguageCode.uppercase()}): ${bubble.originalText}"
            setTextColor(Color.rgb(168, 178, 204))
            textSize = 12.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(4), 0, dp(10))
        }
        card.addView(originalPreview)

        val editText = EditText(themedContext).apply {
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
        editTextRef = editText
        card.addView(
            editText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )

        val saveGlossaryCheck = CheckBox(themedContext).apply {
            text = "Salvar no Glossário da HQ ($activeComic)"
            setTextColor(Color.rgb(228, 232, 245))
            textSize = 13.5f
            buttonTintList = ColorStateList.valueOf(Color.rgb(108, 99, 255))
            setPadding(dp(4), dp(10), 0, dp(10))
        }
        card.addView(saveGlossaryCheck)

        val actionsRow = LinearLayout(themedContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(6), 0, 0)
        }

        val cancelBtn = Button(themedContext).apply {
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

        val saveBtn = Button(themedContext).apply {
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

        val (screenW, _) = getCurrentScreenSize()
        val cardWidth = (screenW * 0.90f).toInt().coerceAtLeast(dp(260))
        scrollContent.addView(
            card,
            FrameLayout.LayoutParams(
                cardWidth,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = dp(40)
                bottomMargin = dp(20)
            }
        )
        scrollView.addView(
            scrollContent,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
        )
        backdrop.addView(
            scrollView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        // Apply IME + system bar bottom padding so keyboard never covers Save/Cancel/Glossary
        backdrop.setOnApplyWindowInsetsListener { _, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val imeInsets = insets.getInsets(WindowInsets.Type.ime())
                val sysInsets = insets.getInsets(WindowInsets.Type.systemBars())
                isImeVisible = insets.isVisible(WindowInsets.Type.ime())
                scrollView.setPadding(
                    sysInsets.left,
                    sysInsets.top,
                    sysInsets.right,
                    max(imeInsets.bottom, sysInsets.bottom) + dp(12)
                )
            } else {
                @Suppress("DEPRECATION")
                val bottomInset = insets.systemWindowInsetBottom
                @Suppress("DEPRECATION")
                val topInset = insets.systemWindowInsetTop
                isImeVisible = bottomInset > dp(100)
                scrollView.setPadding(0, topInset, 0, bottomInset + dp(12))
            }
            insets
        }

        // Register OnBackInvokedCallback on Android 13+ (API 33+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback {
                handleBackOrOutsideTap()
            }
            quickEditBackCallback = callback
            backdrop.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    runCatching {
                        v.findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                            callback
                        )
                    }
                }

                override fun onViewDetachedFromWindow(v: View) {
                    runCatching {
                        v.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(callback)
                    }
                }
            })
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        // Only assign quickEditView AFTER addView succeeds
        val added = runCatching {
            windowManager.addView(backdrop, params)
            true
        }.getOrDefault(false)
        if (!added) {
            quickEditBackCallback = null
            return
        }
        quickEditView = backdrop

        editText.post {
            editText.requestFocus()
            runCatching {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
                isImeVisible = true
            }
        }
    }

    private fun applyQuickEditResult(
        bubble: TextBubble,
        editedTranslation: String,
        saveToGlossary: Boolean,
        comicTitle: String
    ) {
        // Persist in current session map so progressive rows 2-3 never overwrite a row-1 edit
        manualEditsByBubbleId[bubble.id] = editedTranslation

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
                    scanZone = currentOverlayScanZone,
                    sourceLanguageMode = currentOverlaySourceLanguageMode,
                    activeComicTitle = currentOverlayActiveComicTitle
                )
            )
        }

        // Update persistent phrase cache and flush immediately on Quick-Edit (unless cache is OFF)
        if (app.preferences.settings.value.phraseCacheMode != PhraseCacheMode.OFF) {
            app.phraseCache.put(
                sourceLangCode = bubble.detectedLanguageCode,
                originalText = bubble.originalText,
                translatedText = editedTranslation,
                flushNow = true
            )
        }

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
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = quickEditBackCallback as? OnBackInvokedCallback
            if (callback != null) {
                runCatching {
                    view.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(callback)
                }
            }
        }
        quickEditBackCallback = null
        runCatching {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        }
        runCatching { windowManager.removeViewImmediate(view) }
    }

    private fun bringSideButtonToFront() {
        val btn = sideButton ?: return
        val params = sideButtonParams ?: return
        if (btn.isCurrentlyDragging) return
        runCatching {
            windowManager.removeViewImmediate(btn)
            windowManager.addView(btn, params)
        }
    }

    private fun hideOverlayMask() {
        dismissedScanSessionId = activeScanSessionId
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
        isStopping = true
        super.onDestroy()
        _isRunning.value = false
        app.onExtraIdleCleanup = null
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
        private const val CAPTURE_HIDE_DELAY_MS = 36L
        private const val TILE_COLS = 1
        private const val TILE_ROWS = 3
        private const val TILE_OVERLAP_FRAC = 0.18f

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }
}
