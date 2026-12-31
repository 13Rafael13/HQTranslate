package com.hqtranslate.app.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.PersistableBundle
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
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.hqtranslate.app.HQTranslateApp
import com.hqtranslate.app.MainActivity
import com.hqtranslate.app.R
import com.hqtranslate.app.core.ComicOcrEngine
import com.hqtranslate.app.core.CustomWorkArea
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ImageAnalysis
import com.hqtranslate.app.core.LayeredScanPlanner
import com.hqtranslate.app.core.OcrTextRepair
import com.hqtranslate.app.core.PhraseCacheMode
import com.hqtranslate.app.core.ReadingModePreference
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
 * - Ideia 3: Persistent disk phrase cache (0 ms hits) + custom work area & active scan zone crop
 * - Ideia 4: Color-aware high-contrast OCR + ultra-fast panel/sector reading-order streaming
 * - Ideia 5: Adaptive contrast dark pills over artwork
 * - Ideia 6: Double-tap quick-edit overlay card with instant Glossary & PhraseCache save
 * - Ideia 7: Long-press peek original with native Android TTS ("Ouvir") & Copy toolbar
 * - Ideia 8: Multi-language auto-detection (EN/ES/JA/KO -> PT) with sticky script & parallel Stage 1 translation
 * - Ideia 9: Automatic per-reader-app profiles via UsageStatsManager
 * - Quick-Shake Menu: Floating settings card + interactive draggable Work Area selector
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
    private var quickSettingsView: View? = null
    private var quickSettingsBackCallback: Any? = null
    private var areaSelectorView: AreaSelectorOverlayView? = null
    private var areaSelectorBackCallback: Any? = null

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

    // Per-session manual edits so progressive sectors never overwrite a Quick-Edit
    private val manualEditsByBubbleId = HashMap<Int, String>()
    private var manualEditsSessionId: Long = -1L

    // Ideia 9: Tracks last foreground reader package whose profile was auto-applied
    private var lastAppliedReaderPackage: String? = null

    /**
     * When the user turns off the screen, immediately release capture resources,
     * hide any overlay/edit/settings/area cards, shut down TTS, and unload heavy OCR/Translator modules.
     */
    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                activeTranslateJob?.cancel()
                dismissQuickEditOverlay()
                dismissQuickSettingsOverlay()
                dismissAreaSelectorOverlay()
                hideOverlayMask()
                ttsHelper?.shutdown()
                ttsHelper = null
                capturer?.pauseIdleResources()
                app.ramManager.forceUnloadNow()
            }
        }
    }

    private fun wipeAllHistoryAndCaches() {
        app.contextMemory.clearAll()
        app.phraseCache.clear()
        app.frequencyLearner.clear()
        runCatching { app.srtSession.discardCheckpoint() }
    }

    override fun onCreate() {
        super.onCreate()
        app = application as HQTranslateApp
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        createNotificationChannel()
        ContextCompat.registerReceiver(
            this,
            screenOffReceiver,
            IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        // Allow RamManager idle/trim cleanup to also release TTS memory
        app.onExtraIdleCleanup = {
            ttsHelper?.shutdown()
        }

        // Keep SideFloatingButton, OverlayMaskView, and Incognito wipe synced live with Settings
        serviceScope.launch {
            var wasIncognito = false
            app.preferences.settings.collect { settings ->
                sideButton?.idleFadeEnabled = settings.idleFadeSideButton
                sideButton?.targetLupaEnabled = settings.enableTargetLupa
                updateOverlayPassThroughMode(settings.passThroughOverlay)
                if (settings.incognitoMode && !wasIncognito) {
                    wipeAllHistoryAndCaches()
                    lastAppliedReaderPackage = null
                }
                wasIncognito = settings.incognitoMode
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
        dismissQuickSettingsOverlay()
        dismissAreaSelectorOverlay()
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
            },
            onQuickShakeSettings = {
                showQuickSettingsOverlay()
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
        app.preferences.update { it.copy(scanZone = next, customWorkAreaEnabled = false) }

        // Keep current reader app profile in sync if auto-profile is active (never in Incognito)
        val activePkg = lastAppliedReaderPackage
        val currentSettings = app.preferences.settings.value
        if (activePkg != null && currentSettings.enableAutoReaderProfile && !currentSettings.incognitoMode) {
            val profile = app.readerProfiles.getOrCreateDefaultProfile(activePkg)
            app.readerProfiles.saveProfile(profile.copy(scanZone = next))
        }

        Toast.makeText(this, "Área de tradução: ${next.labelPt}", Toast.LENGTH_SHORT).show()
    }

    private fun handleSideButtonTap() {
        if (quickSettingsView != null) {
            dismissQuickSettingsOverlay()
            return
        }
        if (areaSelectorView != null) {
            dismissAreaSelectorOverlay()
            return
        }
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
     * Ideia 2 (Lupa/Alvo): Additive focused scan under where the user dropped the button,
     * preserving all currently displayed bubbles on screen.
     */
    private fun handleTargetLupaDrop(rawX: Float, rawY: Float) {
        dismissQuickEditOverlay()
        dismissQuickSettingsOverlay()
        dismissAreaSelectorOverlay()
        overlayView?.clearPeek()
        activeTranslateJob?.cancel()
        activeTranslateJob = serviceScope.launch {
            runTargetLupaFlow(rawX, rawY)
        }
    }

    /**
     * Additive 1-tap focused scan:
     * - When targetBubble == null (tapped empty/untranslated area): scans around (rawX, rawY)
     *   and adds newly detected bubble(s) onto existing translations without erasing them.
     * - When targetBubble != null (single-tapped an existing bubble): runs high-accuracy focused
     *   re-scan on that bubble's region and replaces only that bubble.
     */
    private fun launchAdditiveFocusedScan(
        rawX: Float,
        rawY: Float,
        targetBubble: TextBubble?
    ) {
        dismissQuickEditOverlay()
        dismissQuickSettingsOverlay()
        dismissAreaSelectorOverlay()
        overlayView?.clearPeek()
        activeTranslateJob?.cancel()
        activeTranslateJob = serviceScope.launch {
            runTargetLupaFlow(rawX = rawX, rawY = rawY, targetBubble = targetBubble)
        }
    }

    /**
     * Ideia 9: Detects active foreground reader app (when enabled & permitted) and automatically
     * applies its readingMode, scanZone, and activeComicTitle profile.
     * Skipped completely during Incognito Mode so no app profiles are auto-created or persisted.
     */
    private suspend fun applyAutoReaderProfileIfEnabled(): UserSettings {
        val initial = app.preferences.settings.value
        if (initial.incognitoMode ||
            !initial.enableAutoReaderProfile ||
            !app.readerProfiles.hasUsageStatsPermission()
        ) {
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
        val incognito = settings.incognitoMode
        val glossary = app.glossaryRepository.getEntriesForComic(settings.activeComicTitle)
        val scanZone = settings.scanZone
        val phraseCacheMode = settings.effectivePhraseCacheMode
        val activePhraseCache = if (!incognito && phraseCacheMode != PhraseCacheMode.OFF) {
            app.phraseCache
        } else {
            null
        }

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

            // STEP 2 (Crop to CustomWorkArea or active ScanZone, free full frame immediately)
            val useCustomArea = settings.customWorkAreaEnabled && settings.customWorkArea.isValid
            val effectiveScanZone = if (useCustomArea) ScanZone.FULL else scanZone
            val areaBadgeSuffix = if (useCustomArea) "Área" else ""

            val cropLeft: Int
            val cropTop: Int
            val cropWidth: Int
            val cropHeight: Int
            if (useCustomArea) {
                val area = settings.customWorkArea
                val bmpW = capturedFull.width
                val bmpH = capturedFull.height
                val minW = bmpW.coerceAtMost(16)
                val minH = bmpH.coerceAtMost(16)
                val left = (bmpW * area.left).toInt().coerceIn(0, (bmpW - minW).coerceAtLeast(0))
                val top = (bmpH * area.top).toInt().coerceIn(0, (bmpH - minH).coerceAtLeast(0))
                val right = (bmpW * area.right).toInt().coerceIn((left + minW).coerceAtMost(bmpW), bmpW)
                val bottom = (bmpH * area.bottom).toInt().coerceIn((top + minH).coerceAtMost(bmpH), bmpH)
                cropLeft = left
                cropTop = top
                cropWidth = (right - left).coerceAtLeast(1)
                cropHeight = (bottom - top).coerceAtLeast(1)
            } else {
                val cropBounds = ImageAnalysis.computeScanCropBounds(
                    width = capturedFull.width,
                    height = capturedFull.height,
                    scanZone = scanZone,
                    trimMarginPercent = settings.trimMarginPercent
                )
                cropLeft = cropBounds[0]
                cropTop = cropBounds[1]
                cropWidth = (cropBounds[2] - cropLeft).coerceAtLeast(16)
                cropHeight = (cropBounds[3] - cropTop).coerceAtLeast(16)
            }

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

            // STEP 3 (dHash cache check on cropped active area — 1-shot instant hit; skipped in Incognito)
            val screenHash = withContext(Dispatchers.Default) {
                ImageAnalysis.computeScreenDHash(activeBitmap)
            }

            val cached = if (incognito) {
                null
            } else {
                app.contextMemory.findCachedScreen(
                    screenHash = screenHash,
                    scanZone = effectiveScanZone,
                    sourceLanguageMode = settings.sourceLanguageMode,
                    activeComicTitle = settings.activeComicTitle
                )
            }
            if (cached != null && cached.bubbles.isNotEmpty()) {
                if (!activeBitmap.isRecycled) activeBitmap.recycle()
                croppedBitmap = null
                if (activeScanSessionId == sessionId && dismissedScanSessionId != sessionId) {
                    showOverlayMask(
                        bubbles = cached.bubbles,
                        comicMode = cached.comicMode,
                        scanZone = effectiveScanZone,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        activeComicTitle = settings.activeComicTitle,
                        fromCache = true,
                        stage2Running = false,
                        customBadgeSuffix = areaBadgeSuffix,
                        screenHash = screenHash
                    )
                }
                return
            }

            // STEP 4 (Detect Cor vs P&B once and split into comic panels/sectors in reading order)
            val comicMode = withContext(Dispatchers.Default) {
                ImageAnalysis.detectComicMode(activeBitmap, settings.readingMode)
            }
            val sectors = withContext(Dispatchers.Default) {
                ImageAnalysis.detectComicPanelsOrSectors(
                    bitmap = activeBitmap,
                    mode = comicMode,
                    maxSectors = MAX_SECTORS
                )
            }
            val totalSectors = sectors.size

            // STEP 5 (Ultra-fast reading-order sector-by-sector OCR + parallel translation + live streaming)
            var accumulatedBubbles: List<TextBubble> = emptyList()
            val recentContext = if (incognito) {
                mutableListOf()
            } else {
                app.contextMemory.recentContextForPrompt(limit = 6).toMutableList()
            }
            val stage2Enabled = settings.enableStage2Revisor
            var stickyAutoScript: String? = null
            val ensuredModelStatus = HashMap<String, Boolean>()
            val warnedFailedLangs = HashSet<String>()
            var anyTranslationFailed = false

            val foundActiveBoxes = ArrayList<IntArray>()

            // Shared by all 4 layers: repairs tiny-text OCR, maps active-bitmap boxes to screen space,
            // translates only new/fuller bubbles and ADDS them to what is already on screen.
            suspend fun integrateDetected(detectedActive: List<TextBubble>) {
                if (detectedActive.isEmpty()) return
                val mapped = detectedActive.mapNotNull { b ->
                    val repaired = if (b.detectedLanguageCode == "ja" || b.detectedLanguageCode == "ko") {
                        b.originalText
                    } else {
                        OcrTextRepair.repair(b.originalText)
                    }
                    if (repaired.isBlank()) return@mapNotNull null
                    b.copy(
                        originalText = repaired,
                        bounds = Rect(
                            ((b.bounds.left + cropLeft) * captured.scaleX).toInt(),
                            ((b.bounds.top + cropTop) * captured.scaleY).toInt(),
                            ((b.bounds.right + cropLeft) * captured.scaleX).toInt(),
                            ((b.bounds.bottom + cropTop) * captured.scaleY).toInt()
                        )
                    )
                }
                val newOrFuller = filterNewOrFullerRowBubbles(
                    accumulatedBubbles = accumulatedBubbles,
                    rowMapped = mapped
                )
                if (newOrFuller.isEmpty()) return
                val ordered = ImageAnalysis.sortByReadingOrder(items = newOrFuller, mode = comicMode) { it.bounds }
                val stage1Result = translateBubblesStage1(
                    detectedBubbles = ordered,
                    glossary = glossary,
                    activeComicTitle = settings.activeComicTitle,
                    sourceLanguageMode = settings.sourceLanguageMode,
                    phraseCache = activePhraseCache,
                    phraseCacheMode = phraseCacheMode,
                    ensuredModelStatus = ensuredModelStatus,
                    previousEnContext = recentContext.lastOrNull()?.originalEn,
                    incognitoMode = incognito
                )
                if (stage1Result.failedLangs.isNotEmpty()) {
                    anyTranslationFailed = true
                    for (lang in stage1Result.failedLangs) {
                        if (warnedFailedLangs.add(lang)) {
                            Toast.makeText(
                                this@ScreenTranslatorService,
                                "Modelo offline ($lang) não baixado. Conecte à internet para baixar.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                val translated = if (stage2Enabled) {
                    runStage2Revision(
                        stage1Bubbles = stage1Result.bubbles,
                        comicMode = comicMode,
                        glossary = stage1Result.effectiveGlossary,
                        recentContext = recentContext
                    )
                } else {
                    for (b in stage1Result.bubbles) {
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
                    stage1Result.bubbles
                }
                accumulatedBubbles = applyManualEdits(
                    app.ocrEngine.mergeAndDeduplicateBubbles(existing = accumulatedBubbles, incoming = translated),
                    sessionId
                )
            }

            for ((sectorIdx, sectorRect) in sectors.withIndex()) {
                if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) break

                val sectorDetected = withContext(Dispatchers.Default) {
                    ensureActive()
                    val sLeft = sectorRect.left.coerceIn(0, (activeBitmap.width - 1).coerceAtLeast(0))
                    val sTop = sectorRect.top.coerceIn(0, (activeBitmap.height - 1).coerceAtLeast(0))
                    val sRight = sectorRect.right.coerceIn((sLeft + 1).coerceAtMost(activeBitmap.width), activeBitmap.width)
                    val sBottom = sectorRect.bottom.coerceIn((sTop + 1).coerceAtMost(activeBitmap.height), activeBitmap.height)
                    val sWidth = sRight - sLeft
                    val sHeight = sBottom - sTop
                    if (sWidth < 2 || sHeight < 2) {
                        return@withContext emptyList<TextBubble>()
                    }

                    // Zero-copy activity check BEFORE allocating sectorBitmap
                    if (!ImageAnalysis.hasTextActivityInRegion(
                            activeBitmap,
                            sLeft,
                            sTop,
                            sRight,
                            sBottom
                        )
                    ) {
                        return@withContext emptyList<TextBubble>()
                    }

                    val sectorBitmap = Bitmap.createBitmap(
                        activeBitmap,
                        sLeft,
                        sTop,
                        sWidth,
                        sHeight
                    )
                    try {
                        val bubbles = app.ocrEngine.detectBubblesInSectorFast(
                            sectorBitmap = sectorBitmap,
                            offsetX = sLeft,
                            offsetY = sTop,
                            comicMode = comicMode,
                            filterSfx = settings.filterSfx,
                            sourceLanguageMode = settings.sourceLanguageMode,
                            useGrayscaleOcr = false,
                            preferredAutoScript = stickyAutoScript
                        )
                        if (bubbles.isNotEmpty() &&
                            settings.sourceLanguageMode == SourceLanguageMode.AUTO &&
                            stickyAutoScript == null
                        ) {
                            stickyAutoScript = bubbles.firstOrNull {
                                it.detectedLanguageCode == "ja" || it.detectedLanguageCode == "ko"
                            }?.detectedLanguageCode
                        }
                        bubbles
                    } finally {
                        if (sectorBitmap !== activeBitmap && !sectorBitmap.isRecycled) {
                            sectorBitmap.recycle()
                        }
                    }
                }

                if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) break

                for (b in sectorDetected) foundActiveBoxes.add(intArrayOf(b.bounds.left, b.bounds.top, b.bounds.right, b.bounds.bottom))
                integrateDetected(sectorDetected)

                if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) break

                val progressLabel = "Camada 1/4 · Setor ${sectorIdx + 1}/$totalSectors"
                if (accumulatedBubbles.isNotEmpty()) {
                    showOverlayMask(
                        bubbles = accumulatedBubbles,
                        comicMode = comicMode,
                        scanZone = effectiveScanZone,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        activeComicTitle = settings.activeComicTitle,
                        fromCache = false,
                        stage2Running = false,
                        customBadgeSuffix = areaBadgeSuffix,
                        screenHash = screenHash,
                        progressLabel = progressLabel
                    )
                }
            }

            // LAYERS 2-4 (run in background while the user is already reading Layer 1, only ADD bubbles)
            fun sessionAlive() = activeScanSessionId == sessionId && dismissedScanSessionId != sessionId
            if (sessionAlive()) {
                val layerResults = runProgressiveLayers(
                    activeBitmap = activeBitmap,
                    foundActiveBoxes = foundActiveBoxes,
                    comicMode = comicMode,
                    settings = settings,
                    preferredAutoScript = stickyAutoScript,
                    isAlive = { sessionAlive() },
                    onLayerDetected = { layerIdx, detected ->
                        if (detected.isNotEmpty()) integrateDetected(detected)
                        if (sessionAlive() && accumulatedBubbles.isNotEmpty()) {
                            showOverlayMask(
                                bubbles = accumulatedBubbles,
                                comicMode = comicMode,
                                scanZone = effectiveScanZone,
                                sourceLanguageMode = settings.sourceLanguageMode,
                                activeComicTitle = settings.activeComicTitle,
                                fromCache = false,
                                stage2Running = false,
                                customBadgeSuffix = areaBadgeSuffix,
                                screenHash = screenHash,
                                progressLabel = if (layerIdx < 4) "Camada ${layerIdx + 1}/4" else ""
                            )
                        }
                    }
                )
                if (layerResults < 0) return
            }

            // Release cropped bitmap immediately once all layers finish
            if (!activeBitmap.isRecycled) activeBitmap.recycle()
            croppedBitmap = null

            // Flush batched PhraseCache & FrequencyLearner disk writes once per page (never in Incognito)
            if (!incognito) {
                activePhraseCache?.flush()
                app.frequencyLearner.flush()
            }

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
                    scanZone = effectiveScanZone,
                    sourceLanguageMode = settings.sourceLanguageMode,
                    activeComicTitle = settings.activeComicTitle,
                    fromCache = false,
                    stage2Running = false,
                    customBadgeSuffix = areaBadgeSuffix,
                    screenHash = screenHash,
                    progressLabel = ""
                )
            }

            // Do NOT cache untranslated results or anything in Incognito Mode
            val latestSettings = app.preferences.settings.value
            val isIncognitoNow = incognito || latestSettings.incognitoMode
            if (!anyTranslationFailed && !isIncognitoNow) {
                app.contextMemory.putCachedScreen(
                    ScreenTranslationResult(
                        screenHash = screenHash,
                        comicMode = comicMode,
                        bubbles = finalBubbles,
                        scanZone = effectiveScanZone,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        activeComicTitle = settings.activeComicTitle
                    )
                )
                if (latestSettings.effectiveSaveHistory) {
                    recordBubblesHistory(finalBubbles, comicMode)
                }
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
            if (!incognito) {
                runCatching { activePhraseCache?.flush() }
                runCatching { app.frequencyLearner.flush() }
            }
            app.ramManager.endActiveScan(settings.autoUnloadIdleMinutes)
            if (activeScanSessionId == sessionId) {
                sideButton?.visibility = View.VISIBLE
                sideButton?.isBusy = false
            }
        }
    }

    /**
     * Layers 2-4 of the progressive scan (all coordinates in activeBitmap space). Each layer reports
     * its bubbles through onLayerDetected so the overlay grows layer by layer. Returns -1 if cancelled.
     */
    private suspend fun runProgressiveLayers(
        activeBitmap: Bitmap,
        foundActiveBoxes: MutableList<IntArray>,
        comicMode: DetectedComicMode,
        settings: UserSettings,
        preferredAutoScript: String?,
        isAlive: () -> Boolean,
        onLayerDetected: suspend (Int, List<TextBubble>) -> Unit
    ): Int {
        val w = activeBitmap.width
        val h = activeBitmap.height
        if (w < 32 || h < 32) return 0

        fun shift(b: TextBubble, dx: Int, dy: Int, scale: Float = 1f): TextBubble = b.copy(
            bounds = Rect(
                dx + (b.bounds.left / scale).toInt(),
                dy + (b.bounds.top / scale).toInt(),
                dx + (b.bounds.right / scale).toInt(),
                dy + (b.bounds.bottom / scale).toInt()
            )
        )
        fun record(list: List<TextBubble>) {
            for (b in list) foundActiveBoxes.add(intArrayOf(b.bounds.left, b.bounds.top, b.bounds.right, b.bounds.bottom))
        }

        // ---------- LAYER 2: halo around found text + adaptive bubble / dark-box candidates ----------
        val prioritized = withContext(Dispatchers.Default) {
            val cands = runCatching { LayeredScanPlanner.findAdaptiveCandidates(activeBitmap) }.getOrDefault(emptyList())
            val halos = LayeredScanPlanner.haloRegions(foundActiveBoxes, w, h)
            LayeredScanPlanner.prioritizeCandidates(cands, halos, foundActiveBoxes, w, h)
        }
        if (!isAlive()) return -1
        val layer2 = prioritized.take(LayeredScanPlanner.MAX_LAYER2_CANDIDATES)
        val layer2Found = ArrayList<TextBubble>()
        for (c in layer2) {
            if (!isAlive()) return -1
            val found = withContext(Dispatchers.Default) {
                val cw = (c[2] - c[0]).coerceAtLeast(2)
                val ch = (c[3] - c[1]).coerceAtLeast(2)
                val crop = try {
                    Bitmap.createBitmap(activeBitmap, c[0], c[1], cw.coerceAtMost(w - c[0]), ch.coerceAtMost(h - c[1]))
                } catch (_: Throwable) {
                    return@withContext emptyList<TextBubble>()
                }
                try {
                    app.ocrEngine.detectBubblesFocusedAtPoint(
                        cropBitmap = crop,
                        offsetX = c[0],
                        offsetY = c[1],
                        comicMode = comicMode,
                        filterSfx = settings.filterSfx,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        preferredAutoScript = preferredAutoScript
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                } finally {
                    if (crop !== activeBitmap && !crop.isRecycled) crop.recycle()
                }
            }
            layer2Found.addAll(found)
        }
        record(layer2Found)
        onLayerDetected(2, layer2Found)
        if (!isAlive()) return -1

        // ---------- LAYER 3: remaining small candidates zoomed into ONE mosaic atlas ----------
        val mosaicCands = prioritized.drop(layer2.size)
            .filter { LayeredScanPlanner.coveredFraction(it, foundActiveBoxes) < 0.6f }
            .take(LayeredScanPlanner.MAX_MOSAIC_CROPS)
        if (mosaicCands.isNotEmpty()) {
            val layer3Found = withContext(Dispatchers.Default) {
                val scales = mosaicCands.map { LayeredScanPlanner.mosaicScaleFor(it[3] - it[1]) }
                val sizes = mosaicCands.mapIndexed { i, c ->
                    intArrayOf(((c[2] - c[0]) * scales[i]).toInt().coerceAtLeast(2), ((c[3] - c[1]) * scales[i]).toInt().coerceAtLeast(2))
                }
                val packed = LayeredScanPlanner.packMosaic(sizes)
                val dims = packed.last()
                val atlas = try {
                    Bitmap.createBitmap(dims[0], dims[1], Bitmap.Config.ARGB_8888)
                } catch (_: OutOfMemoryError) {
                    return@withContext emptyList<TextBubble>()
                }
                try {
                    val canvas = Canvas(atlas)
                    canvas.drawColor(Color.WHITE)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
                    for (i in mosaicCands.indices) {
                        val p = packed[i]
                        if (p[0] < 0) continue
                        val c = mosaicCands[i]
                        canvas.drawBitmap(
                            activeBitmap,
                            Rect(c[0], c[1], c[2], c[3]),
                            Rect(p[0], p[1], p[0] + sizes[i][0], p[1] + sizes[i][1]),
                            paint
                        )
                    }
                    val raw = app.ocrEngine.detectBubblesInSectorFast(
                        sectorBitmap = atlas,
                        offsetX = 0,
                        offsetY = 0,
                        comicMode = comicMode,
                        filterSfx = settings.filterSfx,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        useGrayscaleOcr = false,
                        preferredAutoScript = preferredAutoScript
                    )
                    // Map each atlas bubble back to the crop whose placement contains its center
                    raw.mapNotNull { b ->
                        val cx = b.bounds.centerX()
                        val cy = b.bounds.centerY()
                        val i = mosaicCands.indices.firstOrNull { k ->
                            val p = packed[k]
                            p[0] >= 0 && cx >= p[0] && cx < p[0] + sizes[k][0] && cy >= p[1] && cy < p[1] + sizes[k][1]
                        } ?: return@mapNotNull null
                        val p = packed[i]
                        val c = mosaicCands[i]
                        val s = scales[i]
                        val l = (c[0] + ((b.bounds.left - p[0]).coerceAtLeast(0) / s)).toInt()
                        val t = (c[1] + ((b.bounds.top - p[1]).coerceAtLeast(0) / s)).toInt()
                        val r = (c[0] + ((b.bounds.right - p[0]).coerceAtMost(sizes[i][0]) / s)).toInt()
                        val btm = (c[1] + ((b.bounds.bottom - p[1]).coerceAtMost(sizes[i][1]) / s)).toInt()
                        b.copy(bounds = Rect(l, t, r.coerceAtLeast(l + 1), btm.coerceAtLeast(t + 1)))
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                } finally {
                    if (!atlas.isRecycled) atlas.recycle()
                }
            }
            record(layer3Found)
            onLayerDetected(3, layer3Found)
        } else {
            onLayerDetected(3, emptyList())
        }
        if (!isAlive()) return -1

        // ---------- LAYER 4 (last resort): 2x3 grid with upscaling, skipping covered / empty cells ----------
        val cells = LayeredScanPlanner.gridCells(w, h)
        val layer4Found = ArrayList<TextBubble>()
        for (cell in cells) {
            if (!isAlive()) return -1
            if (LayeredScanPlanner.coveredFraction(cell, foundActiveBoxes) > 0.85f) continue
            val found = withContext(Dispatchers.Default) {
                if (!ImageAnalysis.hasTextActivityInRegion(activeBitmap, cell[0], cell[1], cell[2], cell[3])) {
                    return@withContext emptyList<TextBubble>()
                }
                val cw = cell[2] - cell[0]
                val ch = cell[3] - cell[1]
                if (cw < 8 || ch < 8) return@withContext emptyList<TextBubble>()
                val scale = minOf(2.5f, LayeredScanPlanner.MOSAIC_MAX_DIM_PX.toFloat() / maxOf(cw, ch)).coerceAtLeast(1f)
                var crop: Bitmap? = null
                var up: Bitmap? = null
                try {
                    crop = Bitmap.createBitmap(activeBitmap, cell[0], cell[1], cw, ch)
                    up = if (scale > 1.05f) {
                        Bitmap.createScaledBitmap(crop, (cw * scale).toInt(), (ch * scale).toInt(), true)
                    } else {
                        crop
                    }
                    val effScale = up.width.toFloat() / cw
                    app.ocrEngine.detectBubblesInSectorFast(
                        sectorBitmap = up,
                        offsetX = 0,
                        offsetY = 0,
                        comicMode = comicMode,
                        filterSfx = settings.filterSfx,
                        sourceLanguageMode = settings.sourceLanguageMode,
                        useGrayscaleOcr = false,
                        preferredAutoScript = preferredAutoScript
                    ).map { shift(it, cell[0], cell[1], effScale) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    emptyList()
                } finally {
                    up?.let { if (it !== crop && !it.isRecycled) it.recycle() }
                    crop?.let { if (it !== activeBitmap && !it.isRecycled) it.recycle() }
                }
            }
            record(found)
            layer4Found.addAll(found)
        }
        onLayerDetected(4, layer4Found)
        return if (isAlive()) 0 else -1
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
     * Ideia 2 (Additive Lupa + 1-Tap Focused Scan):
     * Captures a fresh native frame while briefly hiding BOTH overlayView and sideButton (and
     * immediately restoring them right after capture so existing translations stay visible),
     * crops around (rawX, rawY) (or around targetBubble.bounds padded +24px when re-scanning an
     * existing bubble), runs ComicOcrEngine.detectBubblesFocusedAtPoint (2x RGB + Dark-Invert
     * Lanczos-3 fallback), translates via Stage 1 + Stage 2, and MERGES into existingBubbles
     * without erasing previously translated bubbles on screen.
     */
    private suspend fun runTargetLupaFlow(
        rawX: Float,
        rawY: Float,
        targetBubble: TextBubble? = null
    ) {
        val screenCapturer = capturer ?: return
        val sessionId = ++activeScanSessionId

        val hadExistingOverlay = overlayVisible && currentOverlayBubbles.isNotEmpty()
        val existingBubbles = if (overlayVisible) currentOverlayBubbles else emptyList()
        val preservedComicMode = if (hadExistingOverlay) currentOverlayComicMode else null
        val preservedScanZone = if (hadExistingOverlay) currentOverlayScanZone else ScanZone.FULL
        val preservedFromCache = if (hadExistingOverlay) currentOverlayFromCache else false
        val preservedBadgeSuffix = if (hadExistingOverlay) currentOverlayBadgeSuffix else "Lupa"
        val preservedScreenHash = if (hadExistingOverlay) currentOverlayScreenHash else null
        val preferredAutoScript = existingBubbles.firstOrNull {
            it.detectedLanguageCode == "ja" || it.detectedLanguageCode == "ko"
        }?.detectedLanguageCode

        manualEditsByBubbleId.clear()
        manualEditsSessionId = sessionId

        val settings = applyAutoReaderProfileIfEnabled()
        val incognito = settings.incognitoMode
        val glossary = app.glossaryRepository.getEntriesForComic(settings.activeComicTitle)
        val phraseCacheMode = settings.effectivePhraseCacheMode
        val activePhraseCache = if (!incognito && phraseCacheMode != PhraseCacheMode.OFF) {
            app.phraseCache
        } else {
            null
        }

        sideButton?.isBusy = true
        app.ramManager.beginActiveScan()

        var fullBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null
        try {
            val captured = try {
                screenCapturer.captureSingleFrame {
                    overlayView?.visibility = View.INVISIBLE
                    sideButton?.visibility = View.INVISIBLE
                    delay(CAPTURE_HIDE_DELAY_MS)
                }
            } finally {
                if (overlayVisible) {
                    overlayView?.visibility = View.VISIBLE
                }
                sideButton?.visibility = View.VISIBLE
            }

            if (captured == null) {
                Toast.makeText(this, "Não foi possível capturar a tela.", Toast.LENGTH_SHORT).show()
                return
            }

            val capturedFull = captured.bitmap
            fullBitmap = capturedFull

            val cropLeft: Int
            val cropTop: Int
            val cropWidth: Int
            val cropHeight: Int
            if (targetBubble != null) {
                val padPx = FOCUSED_RESCAN_PAD_PX
                val bLeft = (targetBubble.bounds.left / captured.scaleX).toInt()
                val bTop = (targetBubble.bounds.top / captured.scaleY).toInt()
                val bRight = (targetBubble.bounds.right / captured.scaleX).toInt()
                val bBottom = (targetBubble.bounds.bottom / captured.scaleY).toInt()
                val minW = capturedFull.width.coerceAtMost(16)
                val minH = capturedFull.height.coerceAtMost(16)
                val left = (bLeft - padPx).coerceIn(0, (capturedFull.width - minW).coerceAtLeast(0))
                val top = (bTop - padPx).coerceIn(0, (capturedFull.height - minH).coerceAtLeast(0))
                val right = (bRight + padPx).coerceIn((left + minW).coerceAtMost(capturedFull.width), capturedFull.width)
                val bottom = (bBottom + padPx).coerceIn((top + minH).coerceAtMost(capturedFull.height), capturedFull.height)
                cropLeft = left
                cropTop = top
                cropWidth = (right - left).coerceAtLeast(1)
                cropHeight = (bottom - top).coerceAtLeast(1)
            } else {
                val centerX = (rawX / captured.scaleX).toInt().coerceIn(0, capturedFull.width - 1)
                val centerY = (rawY / captured.scaleY).toInt().coerceIn(0, capturedFull.height - 1)
                val lupaBounds = ImageAnalysis.computeTargetLupaCropBounds(
                    width = capturedFull.width,
                    height = capturedFull.height,
                    centerX = centerX,
                    centerY = centerY
                )
                cropLeft = lupaBounds[0]
                cropTop = lupaBounds[1]
                cropWidth = (lupaBounds[2] - cropLeft).coerceAtLeast(16)
                cropHeight = (lupaBounds[3] - cropTop).coerceAtLeast(16)
            }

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

            val comicMode = preservedComicMode ?: withContext(Dispatchers.Default) {
                ImageAnalysis.detectComicMode(activeBitmap, settings.readingMode)
            }
            val detectedCropped = withContext(Dispatchers.Default) {
                app.ocrEngine.detectBubblesFocusedAtPoint(
                    cropBitmap = activeBitmap,
                    offsetX = cropLeft,
                    offsetY = cropTop,
                    comicMode = comicMode,
                    filterSfx = settings.filterSfx,
                    sourceLanguageMode = settings.sourceLanguageMode,
                    preferredAutoScript = preferredAutoScript
                )
            }
            if (!activeBitmap.isRecycled) activeBitmap.recycle()
            croppedBitmap = null

            if (detectedCropped.isEmpty()) {
                val msg = if (targetBubble != null) {
                    "Não foi possível refinar este balão."
                } else {
                    "Nenhum balão encontrado sob a lupa."
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                return
            }

            // detectBubblesFocusedAtPoint already applied (cropLeft, cropTop); scale into screen coordinates
            val mappedBubbles = detectedCropped.map { b ->
                b.copy(
                    bounds = Rect(
                        (b.bounds.left * captured.scaleX).toInt(),
                        (b.bounds.top * captured.scaleY).toInt(),
                        (b.bounds.right * captured.scaleX).toInt(),
                        (b.bounds.bottom * captured.scaleY).toInt()
                    )
                )
            }

            val targetedBubbles = if (targetBubble != null) {
                val overlappingTarget = mappedBubbles.filter { b ->
                    Rect.intersects(b.bounds, targetBubble.bounds)
                }
                if (overlappingTarget.isNotEmpty()) {
                    overlappingTarget
                } else {
                    selectTargetedBubbles(mappedBubbles, rawX, rawY)
                }
            } else {
                selectTargetedBubbles(mappedBubbles, rawX, rawY)
            }

            val ensuredModelStatus = HashMap<String, Boolean>()
            val previousEnContext = if (incognito) {
                null
            } else {
                app.contextMemory.recentContextForPrompt(limit = 1)
                    .lastOrNull()
                    ?.originalEn
            }

            val stage1Result = translateBubblesStage1(
                detectedBubbles = targetedBubbles,
                glossary = glossary,
                activeComicTitle = settings.activeComicTitle,
                sourceLanguageMode = settings.sourceLanguageMode,
                phraseCache = activePhraseCache,
                phraseCacheMode = phraseCacheMode,
                ensuredModelStatus = ensuredModelStatus,
                previousEnContext = previousEnContext,
                forceDeepMultiPass = true,
                incognitoMode = incognito
            )
            val stage1Bubbles = stage1Result.bubbles
            val failedLangs = stage1Result.failedLangs
            val effectiveGlossary = stage1Result.effectiveGlossary
            if (!incognito) {
                activePhraseCache?.flush()
                app.frequencyLearner.flush()
            }

            for (lang in failedLangs) {
                Toast.makeText(
                    this,
                    "Modelo offline ($lang) não baixado. Conecte à internet para baixar.",
                    Toast.LENGTH_LONG
                ).show()
            }

            if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) return

            fun mergeIntoExisting(translatedNew: List<TextBubble>): List<TextBubble> {
                val baseBubbles = if (targetBubble != null) {
                    existingBubbles.filter { existing ->
                        if (existing.id == targetBubble.id) {
                            false
                        } else {
                            translatedNew.none { fresh ->
                                ComicOcrEngine.shouldDeduplicateBubbleBoxes(
                                    existing.bounds.left,
                                    existing.bounds.top,
                                    existing.bounds.right,
                                    existing.bounds.bottom,
                                    fresh.bounds.left,
                                    fresh.bounds.top,
                                    fresh.bounds.right,
                                    fresh.bounds.bottom
                                )
                            }
                        }
                    }
                } else {
                    existingBubbles
                }
                val merged = app.ocrEngine.mergeAndDeduplicateBubbles(
                    existing = baseBubbles,
                    incoming = translatedNew
                )
                return ImageAnalysis.sortByReadingOrder(
                    items = merged,
                    mode = comicMode
                ) { it.bounds }.mapIndexed { idx, b -> b.copy(readingOrderIndex = idx) }
            }

            val stage2Enabled = settings.enableStage2Revisor
            val stage1Merged = applyManualEdits(mergeIntoExisting(stage1Bubbles), sessionId)
            showOverlayMask(
                bubbles = stage1Merged,
                comicMode = comicMode,
                scanZone = preservedScanZone,
                sourceLanguageMode = settings.sourceLanguageMode,
                activeComicTitle = settings.activeComicTitle,
                fromCache = preservedFromCache,
                stage2Running = stage2Enabled,
                customBadgeSuffix = preservedBadgeSuffix,
                screenHash = preservedScreenHash
            )

            val finalNewBubbles: List<TextBubble>
            val finalMergedBubbles = if (stage2Enabled) {
                val stage2Context = if (incognito) {
                    mutableListOf()
                } else {
                    app.contextMemory.recentContextForPrompt(limit = 6).toMutableList()
                }
                val revisedNew = runStage2Revision(
                    stage1Bubbles = stage1Bubbles,
                    comicMode = comicMode,
                    glossary = effectiveGlossary,
                    recentContext = stage2Context
                )
                finalNewBubbles = revisedNew
                val revisedMerged = applyManualEdits(mergeIntoExisting(revisedNew), sessionId)
                if (activeScanSessionId == sessionId &&
                    dismissedScanSessionId != sessionId &&
                    overlayVisible
                ) {
                    currentOverlayBubbles = revisedMerged
                    overlayView?.updateBubbles(
                        newBubbles = revisedMerged,
                        comicMode = comicMode,
                        scanZone = preservedScanZone,
                        fromCache = preservedFromCache,
                        stage2Running = false,
                        customBadgeSuffix = preservedBadgeSuffix
                    )
                }
                revisedMerged
            } else {
                finalNewBubbles = stage1Bubbles
                stage1Merged
            }

            val latestSettings = app.preferences.settings.value
            val isIncognitoNow = incognito || latestSettings.incognitoMode
            if (failedLangs.isEmpty() &&
                activeScanSessionId == sessionId &&
                dismissedScanSessionId != sessionId &&
                !isIncognitoNow
            ) {
                preservedScreenHash?.let { hash ->
                    app.contextMemory.putCachedScreen(
                        ScreenTranslationResult(
                            screenHash = hash,
                            comicMode = comicMode,
                            bubbles = finalMergedBubbles,
                            scanZone = preservedScanZone,
                            sourceLanguageMode = settings.sourceLanguageMode,
                            activeComicTitle = settings.activeComicTitle
                        )
                    )
                }
                if (latestSettings.effectiveSaveHistory) {
                    recordBubblesHistory(finalNewBubbles, comicMode)
                }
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
            if (!incognito) {
                runCatching { activePhraseCache?.flush() }
                runCatching { app.frequencyLearner.flush() }
            }
            app.ramManager.endActiveScan(settings.autoUnloadIdleMinutes)
            if (activeScanSessionId == sessionId) {
                if (overlayVisible) {
                    overlayView?.visibility = View.VISIBLE
                }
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
        previousEnContext: String? = null,
        forceDeepMultiPass: Boolean = false,
        incognitoMode: Boolean = false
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
        // In Incognito Mode, NEVER record or read FrequencyLearner or PhraseCache.
        val observations = if (incognitoMode) {
            null
        } else {
            withDetectedLang.map { bubble ->
                app.frequencyLearner.recordObservation(
                    comicTitle = activeComicTitle,
                    sourceLang = bubble.detectedLanguageCode,
                    originalText = bubble.originalText
                )
            }
        }
        val effectiveGlossary = if (incognitoMode) {
            glossary
        } else {
            mergeGlossaryWithAutoNames(
                manualGlossary = glossary,
                autoNames = app.frequencyLearner.getAutoDetectedNames(activeComicTitle)
            )
        }
        val effectivePhraseCacheMode = if (incognitoMode) PhraseCacheMode.OFF else phraseCacheMode
        val effectivePhraseCache = if (incognitoMode || effectivePhraseCacheMode == PhraseCacheMode.OFF) {
            null
        } else {
            phraseCache
        }

        val translatedPairs = coroutineScope {
            withDetectedLang.mapIndexed { index, bubble ->
                async {
                    val obs = observations?.get(index)
                    val allowCacheWrite = if (incognitoMode || obs == null) {
                        false
                    } else {
                        when (effectivePhraseCacheMode) {
                            PhraseCacheMode.OFF -> false
                            PhraseCacheMode.SMART_REPEATED ->
                                app.frequencyLearner.shouldSaveToCache(effectivePhraseCacheMode, obs)
                            PhraseCacheMode.SAVE_ALL -> true
                        }
                    }
                    val wordCount = countBubbleWords(bubble.originalText)
                    val useDeepMultiPass = forceDeepMultiPass ||
                        (obs?.isRepeatedPhrase == true) ||
                        (obs?.hasRepeatedNgram == true) ||
                        wordCount <= 4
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
        if (!app.preferences.settings.value.effectiveSaveHistory) return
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
                onCopyOriginal = { bubble -> copyBubbleOriginal(bubble) },
                onTapEmptyArea = { rawX, rawY ->
                    launchAdditiveFocusedScan(rawX, rawY, targetBubble = null)
                },
                onSingleTapBubble = { bubble ->
                    launchAdditiveFocusedScan(
                        bubble.bounds.exactCenterX(),
                        bubble.bounds.exactCenterY(),
                        targetBubble = bubble
                    )
                },
                onMergeBubbleRequested = { bubble -> mergeWithNearestBubble(bubble) }
            )
        }
        overlayView?.visibility = View.VISIBLE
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

    private fun rectEdgeDistancePx(a: Rect, b: Rect): Double {
        val dx = when {
            a.right < b.left -> (b.left - a.right).toDouble()
            b.right < a.left -> (a.left - b.right).toDouble()
            else -> 0.0
        }
        val dy = when {
            a.bottom < b.top -> (b.top - a.bottom).toDouble()
            b.bottom < a.top -> (a.top - b.bottom).toDouble()
            else -> 0.0
        }
        return hypot(dx, dy)
    }

    private fun findNearestMergeNeighbor(
        target: TextBubble,
        allBubbles: List<TextBubble>,
        maxDistancePx: Double
    ): TextBubble? {
        var best: TextBubble? = null
        var bestEdgeDist = Double.MAX_VALUE
        var bestCenterDist = Double.MAX_VALUE
        val targetCx = target.bounds.exactCenterX().toDouble()
        val targetCy = target.bounds.exactCenterY().toDouble()

        for (candidate in allBubbles) {
            if (candidate.id == target.id) continue
            val edgeDist = rectEdgeDistancePx(target.bounds, candidate.bounds)
            if (edgeDist > maxDistancePx) continue
            val centerDist = hypot(
                candidate.bounds.exactCenterX().toDouble() - targetCx,
                candidate.bounds.exactCenterY().toDouble() - targetCy
            )
            if (edgeDist < bestEdgeDist - 0.5 ||
                (kotlin.math.abs(edgeDist - bestEdgeDist) <= 0.5 && centerDist < bestCenterDist)
            ) {
                bestEdgeDist = edgeDist
                bestCenterDist = centerDist
                best = candidate
            }
        }
        return best
    }

    /**
     * Manual Merge ("Juntar") from Peek toolbar: combines the selected bubble with its closest
     * overlapping or adjacent neighbor (within 260dp) into ONE unified box, joins original text
     * in reading order, re-translates as one sentence with deep multi-pass + Stage 2, and updates
     * the overlay & screen cache immediately.
     */
    private fun mergeWithNearestBubble(target: TextBubble) {
        val snapshot = currentOverlayBubbles
        val maxNeighborDistPx = 260.0 * resources.displayMetrics.density
        val neighbor = findNearestMergeNeighbor(target, snapshot, maxNeighborDistPx)
        if (neighbor == null) {
            Toast.makeText(this, "Nenhum balão próximo para juntar.", Toast.LENGTH_SHORT).show()
            return
        }

        dismissQuickEditOverlay()
        overlayView?.clearPeek()
        activeTranslateJob?.cancel()

        val comicMode = currentOverlayComicMode
        val scanZone = currentOverlayScanZone
        val sourceLanguageMode = currentOverlaySourceLanguageMode
        val activeComicTitle = currentOverlayActiveComicTitle
        val badgeSuffix = currentOverlayBadgeSuffix
        val screenHash = currentOverlayScreenHash

        activeTranslateJob = serviceScope.launch {
            val sessionId = ++activeScanSessionId
            manualEditsByBubbleId.remove(target.id)
            manualEditsByBubbleId.remove(neighbor.id)

            val settings = app.preferences.settings.value
            val incognito = settings.incognitoMode
            val glossary = app.glossaryRepository.getEntriesForComic(activeComicTitle)
            val phraseCacheMode = settings.effectivePhraseCacheMode
            val activePhraseCache = if (!incognito && phraseCacheMode != PhraseCacheMode.OFF) {
                app.phraseCache
            } else {
                null
            }

            sideButton?.isBusy = true
            app.ramManager.beginActiveScan()
            try {
                val unionRect = Rect(target.bounds).apply { union(neighbor.bounds) }
                val ordered = ImageAnalysis.sortByReadingOrder(
                    items = listOf(target, neighbor),
                    mode = comicMode
                ) { it.bounds }
                val combinedOriginal = ImageAnalysis.cleanComicOcrText(
                    "${ordered[0].originalText} ${ordered[1].originalText}"
                )
                val targetArea = target.bounds.width().toLong() * target.bounds.height().toLong()
                val neighborArea = neighbor.bounds.width().toLong() * neighbor.bounds.height().toLong()
                val primary = if (targetArea >= neighborArea) target else neighbor
                val mergedSeed = TextBubble(
                    id = target.id,
                    bounds = unionRect,
                    originalText = combinedOriginal,
                    backgroundColor = primary.backgroundColor,
                    textColor = primary.textColor,
                    isNarrationBox = target.isNarrationBox && neighbor.isNarrationBox,
                    readingOrderIndex = ordered[0].readingOrderIndex,
                    isFloatingOnArt = primary.isFloatingOnArt,
                    detectedLanguageCode = ordered[0].detectedLanguageCode
                )

                val ensuredModelStatus = HashMap<String, Boolean>()
                val previousEnContext = if (incognito) {
                    null
                } else {
                    app.contextMemory.recentContextForPrompt(limit = 1)
                        .lastOrNull()
                        ?.originalEn
                }

                val stage1Result = translateBubblesStage1(
                    detectedBubbles = listOf(mergedSeed),
                    glossary = glossary,
                    activeComicTitle = activeComicTitle,
                    sourceLanguageMode = sourceLanguageMode,
                    phraseCache = activePhraseCache,
                    phraseCacheMode = phraseCacheMode,
                    ensuredModelStatus = ensuredModelStatus,
                    previousEnContext = previousEnContext,
                    forceDeepMultiPass = true,
                    incognitoMode = incognito
                )
                val failedLangs = stage1Result.failedLangs
                val effectiveGlossary = stage1Result.effectiveGlossary
                if (!incognito) {
                    activePhraseCache?.flush()
                    app.frequencyLearner.flush()
                }

                for (lang in failedLangs) {
                    Toast.makeText(
                        this@ScreenTranslatorService,
                        "Modelo offline ($lang) não baixado. Conecte à internet para baixar.",
                        Toast.LENGTH_LONG
                    ).show()
                }

                if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId) return@launch

                val finalUnifiedList = if (settings.enableStage2Revisor) {
                    val stage2Context = if (incognito) {
                        mutableListOf()
                    } else {
                        app.contextMemory.recentContextForPrompt(limit = 6).toMutableList()
                    }
                    runStage2Revision(
                        stage1Bubbles = stage1Result.bubbles,
                        comicMode = comicMode,
                        glossary = effectiveGlossary,
                        recentContext = stage2Context
                    )
                } else {
                    stage1Result.bubbles
                }
                val unifiedBubble = finalUnifiedList.firstOrNull() ?: return@launch

                if (activeScanSessionId != sessionId || dismissedScanSessionId == sessionId || !overlayVisible) {
                    return@launch
                }

                val remaining = snapshot.filter { it.id != target.id && it.id != neighbor.id }
                val updatedBubbles = ImageAnalysis.sortByReadingOrder(
                    items = remaining + unifiedBubble,
                    mode = comicMode
                ) { it.bounds }.mapIndexed { idx, b -> b.copy(readingOrderIndex = idx) }

                currentOverlayBubbles = updatedBubbles
                overlayView?.updateBubbles(
                    newBubbles = updatedBubbles,
                    comicMode = comicMode,
                    scanZone = scanZone,
                    fromCache = currentOverlayFromCache,
                    stage2Running = false,
                    customBadgeSuffix = badgeSuffix
                )

                val latestSettings = app.preferences.settings.value
                val isIncognitoNow = incognito || latestSettings.incognitoMode
                if (failedLangs.isEmpty() && !isIncognitoNow) {
                    screenHash?.let { hash ->
                        app.contextMemory.putCachedScreen(
                            ScreenTranslationResult(
                                screenHash = hash,
                                comicMode = comicMode,
                                bubbles = updatedBubbles,
                                scanZone = scanZone,
                                sourceLanguageMode = sourceLanguageMode,
                                activeComicTitle = activeComicTitle
                            )
                        )
                    }
                    if (latestSettings.effectiveSaveHistory) {
                        recordBubblesHistory(listOf(unifiedBubble), comicMode)
                    }
                }

                Toast.makeText(this@ScreenTranslatorService, "Balões juntados!", Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(
                    this@ScreenTranslatorService,
                    "Erro ao juntar balões: ${e.message}",
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                if (!incognito) {
                    runCatching { activePhraseCache?.flush() }
                    runCatching { app.frequencyLearner.flush() }
                }
                app.ramManager.endActiveScan(settings.autoUnloadIdleMinutes)
                if (activeScanSessionId == sessionId) {
                    sideButton?.visibility = View.VISIBLE
                    sideButton?.isBusy = false
                }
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
     * In Incognito Mode on Android 13+ (API 33+), marks the clip with EXTRA_IS_SENSITIVE
     * so Android hides the copied text from clipboard previews/history.
     */
    private fun copyBubbleOriginal(bubble: TextBubble) {
        runCatching {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("HQTranslate Original", bubble.originalText)
            if (app.preferences.settings.value.incognitoMode &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
            ) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            clipboard.setPrimaryClip(clip)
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

        val settings = app.preferences.settings.value
        if (!settings.incognitoMode) {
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
            if (settings.effectivePhraseCacheMode != PhraseCacheMode.OFF) {
                app.phraseCache.put(
                    sourceLangCode = bubble.detectedLanguageCode,
                    originalText = bubble.originalText,
                    translatedText = editedTranslation,
                    flushNow = true
                )
            }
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

    private fun formatReadingModeButtonLabel(mode: ReadingModePreference): String {
        val suffix = when (mode) {
            ReadingModePreference.AUTO -> "Auto"
            ReadingModePreference.MANGA_RTL -> "Mangá ←"
            ReadingModePreference.WESTERN_LTR -> "HQ →"
        }
        return "📖 Ordem: $suffix"
    }

    private fun formatPassThroughButtonLabel(enabled: Boolean): String {
        return "👆 Leitura Livre (1 arraste): ${if (enabled) "ON" else "OFF"}"
    }

    private fun formatIncognitoButtonLabel(enabled: Boolean): String {
        return "🕵️ Modo Anônimo: ${if (enabled) "ATIVO" else "DESLIGADO"}"
    }

    /**
     * Quick-Shake Floating Settings Menu: lightweight dark-themed TYPE_APPLICATION_OVERLAY card
     * triggered by shaking the floating side button horizontally.
     */
    private fun showQuickSettingsOverlay() {
        dismissQuickSettingsOverlay()
        dismissAreaSelectorOverlay()
        dismissQuickEditOverlay()
        overlayView?.clearPeek()

        val themedContext = ContextThemeWrapper(this, R.style.Theme_HQTranslate)
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val currentSettings = app.preferences.settings.value

        val backdrop = object : FrameLayout(themedContext) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismissQuickSettingsOverlay()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.argb(148, 8, 10, 18))
            isFocusableInTouchMode = true
        }

        val scrollView = ScrollView(themedContext).apply {
            isFillViewport = true
            clipToPadding = false
        }

        val scrollContent = FrameLayout(themedContext).apply {
            setOnClickListener { dismissQuickSettingsOverlay() }
        }

        val card = LinearLayout(themedContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.rgb(22, 24, 38))
                cornerRadius = 18f * density
                setStroke(dp(1), Color.argb(210, 108, 99, 255))
            }
            isClickable = true
        }

        val titleView = TextView(themedContext).apply {
            text = "Configurações Rápidas"
            setTextColor(Color.WHITE)
            textSize = 17f
            setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
            setPadding(0, 0, 0, dp(4))
        }
        card.addView(titleView)

        val areaStatusText = TextView(themedContext).apply {
            val activeArea = currentSettings.customWorkArea
            if (currentSettings.customWorkAreaEnabled && activeArea.isValid) {
                val pctW = ((activeArea.right - activeArea.left) * 100f).toInt()
                val pctH = ((activeArea.bottom - activeArea.top) * 100f).toInt()
                text = "Área personalizada ativa ($pctW% × $pctH%)"
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
            setTextColor(Color.rgb(165, 243, 252))
            textSize = 12.5f
            setPadding(0, 0, 0, dp(8))
        }
        card.addView(areaStatusText)

        fun makeActionButton(
            label: String,
            bgColor: Int,
            strokeColor: Int = Color.argb(75, 255, 255, 255),
            bold: Boolean = false
        ): Button {
            return Button(themedContext).apply {
                text = label
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(Color.WHITE)
                textSize = 14.5f
                if (bold) {
                    setTypeface(Typeface.SANS_SERIF, Typeface.BOLD)
                }
                setPadding(dp(14), dp(11), dp(14), dp(11))
                background = GradientDrawable().apply {
                    setColor(bgColor)
                    cornerRadius = 12f * density
                    setStroke(dp(1), strokeColor)
                }
            }
        }

        fun addCardButton(btn: Button, topMarginDp: Int = 8) {
            card.addView(
                btn,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(topMarginDp)
                }
            )
        }

        // 1) Select Custom Work Area
        val selectAreaBtn = makeActionButton(
            label = "✂️ Selecionar Área de Trabalho",
            bgColor = Color.rgb(108, 99, 255),
            strokeColor = Color.argb(140, 196, 188, 255),
            bold = true
        ).apply {
            setOnClickListener {
                dismissQuickSettingsOverlay()
                showAreaSelectorOverlay()
            }
        }
        addCardButton(selectAreaBtn, topMarginDp = 6)

        // 2) Reset to Full Screen (shown only when customWorkAreaEnabled is true)
        val resetFullScreenBtn = makeActionButton(
            label = "↺ Usar Tela Inteira",
            bgColor = Color.rgb(34, 46, 70),
            strokeColor = Color.argb(120, 34, 211, 238)
        ).apply {
            visibility = if (currentSettings.customWorkAreaEnabled) View.VISIBLE else View.GONE
            setOnClickListener {
                app.preferences.update { it.copy(customWorkAreaEnabled = false) }
                app.contextMemory.clearAll()
                visibility = View.GONE
                areaStatusText.visibility = View.GONE
                Toast.makeText(this@ScreenTranslatorService, "Usando tela inteira.", Toast.LENGTH_SHORT).show()
            }
        }
        addCardButton(resetFullScreenBtn)

        // 3) Cycle Reading Mode live
        val readingModeBtn = makeActionButton(
            label = formatReadingModeButtonLabel(currentSettings.readingMode),
            bgColor = Color.rgb(34, 38, 58)
        )
        readingModeBtn.setOnClickListener {
            val modes = ReadingModePreference.entries
            val cur = app.preferences.settings.value.readingMode
            val next = modes[(cur.ordinal + 1) % modes.size]
            app.preferences.update { it.copy(readingMode = next) }
            val activePkg = lastAppliedReaderPackage
            val updatedSettings = app.preferences.settings.value
            if (activePkg != null && updatedSettings.enableAutoReaderProfile && !updatedSettings.incognitoMode) {
                val profile = app.readerProfiles.getOrCreateDefaultProfile(activePkg)
                app.readerProfiles.saveProfile(profile.copy(readingMode = next))
            }
            readingModeBtn.text = formatReadingModeButtonLabel(next)
        }
        addCardButton(readingModeBtn)

        // 4) Toggle Pass-Through Reading Mode live
        val passThroughBtn = makeActionButton(
            label = formatPassThroughButtonLabel(currentSettings.passThroughOverlay),
            bgColor = Color.rgb(34, 38, 58)
        )
        passThroughBtn.setOnClickListener {
            val next = !app.preferences.settings.value.passThroughOverlay
            app.preferences.update { it.copy(passThroughOverlay = next) }
            passThroughBtn.text = formatPassThroughButtonLabel(next)
        }
        addCardButton(passThroughBtn)

        // 5) Toggle Incognito Mode live
        val incognitoBtn = makeActionButton(
            label = formatIncognitoButtonLabel(currentSettings.incognitoMode),
            bgColor = if (currentSettings.incognitoMode) Color.rgb(66, 36, 94) else Color.rgb(34, 38, 58),
            strokeColor = if (currentSettings.incognitoMode) {
                Color.argb(160, 192, 132, 252)
            } else {
                Color.argb(75, 255, 255, 255)
            }
        )
        incognitoBtn.setOnClickListener {
            val next = !app.preferences.settings.value.incognitoMode
            if (next) {
                wipeAllHistoryAndCaches()
                lastAppliedReaderPackage = null
            }
            app.preferences.update { it.copy(incognitoMode = next) }
            incognitoBtn.text = formatIncognitoButtonLabel(next)
            incognitoBtn.background = GradientDrawable().apply {
                setColor(if (next) Color.rgb(66, 36, 94) else Color.rgb(34, 38, 58))
                cornerRadius = 12f * density
                setStroke(
                    dp(1),
                    if (next) Color.argb(160, 192, 132, 252) else Color.argb(75, 255, 255, 255)
                )
            }
            val msg = if (next) {
                "Modo Anônimo ativado — histórico apagado!"
            } else {
                "Modo Anônimo desligado."
            }
            Toast.makeText(this@ScreenTranslatorService, msg, Toast.LENGTH_SHORT).show()
        }
        addCardButton(incognitoBtn)

        // 6) Open Full App (MainActivity)
        val openAppBtn = makeActionButton(
            label = "⚙️ Abrir App Completo",
            bgColor = Color.rgb(34, 38, 58)
        ).apply {
            setOnClickListener {
                dismissQuickSettingsOverlay()
                val intent = Intent(this@ScreenTranslatorService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { startActivity(intent) }
            }
        }
        addCardButton(openAppBtn)

        // 6) Close Quick Menu
        val closeBtn = makeActionButton(
            label = "✕ Fechar",
            bgColor = Color.rgb(48, 34, 52),
            strokeColor = Color.argb(100, 248, 113, 113)
        ).apply {
            gravity = Gravity.CENTER
            setOnClickListener { dismissQuickSettingsOverlay() }
        }
        addCardButton(closeBtn, topMarginDp = 10)

        val (screenW, _) = getCurrentScreenSize()
        val cardWidth = (screenW * 0.88f).toInt().coerceAtLeast(dp(260))
        scrollContent.addView(
            card,
            FrameLayout.LayoutParams(
                cardWidth,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                topMargin = dp(24)
                bottomMargin = dp(24)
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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback {
                dismissQuickSettingsOverlay()
            }
            quickSettingsBackCallback = callback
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val added = runCatching {
            windowManager.addView(backdrop, params)
            true
        }.getOrDefault(false)
        if (!added) {
            quickSettingsBackCallback = null
            return
        }
        quickSettingsView = backdrop
        backdrop.requestFocus()
    }

    private fun dismissQuickSettingsOverlay() {
        val view = quickSettingsView ?: return
        quickSettingsView = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = quickSettingsBackCallback as? OnBackInvokedCallback
            if (callback != null) {
                runCatching {
                    view.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(callback)
                }
            }
        }
        quickSettingsBackCallback = null
        runCatching { windowManager.removeViewImmediate(view) }
    }

    /**
     * Opens the full-screen interactive Work Area selector overlay with 1:1 display cutout alignment.
     */
    private fun showAreaSelectorOverlay() {
        dismissQuickSettingsOverlay()
        dismissQuickEditOverlay()
        dismissAreaSelectorOverlay()
        activeTranslateJob?.cancel()
        if (overlayVisible) {
            hideOverlayMask()
        }

        val currentSettings = app.preferences.settings.value
        val initialArea: CustomWorkArea? =
            if (currentSettings.customWorkAreaEnabled && currentSettings.customWorkArea.isValid) {
                currentSettings.customWorkArea
            } else {
                null
            }

        val selectorView = AreaSelectorOverlayView(
            context = this,
            initialArea = initialArea,
            onAreaConfirmed = { area ->
                app.preferences.update {
                    it.copy(customWorkAreaEnabled = true, customWorkArea = area)
                }
                app.contextMemory.clearAll()
                dismissAreaSelectorOverlay()
                Toast.makeText(this, "Área de trabalho salva!", Toast.LENGTH_SHORT).show()
            },
            onResetFullScreen = {
                app.preferences.update { it.copy(customWorkAreaEnabled = false) }
                app.contextMemory.clearAll()
                dismissAreaSelectorOverlay()
                Toast.makeText(this, "Usando tela inteira.", Toast.LENGTH_SHORT).show()
            },
            onCancelled = {
                dismissAreaSelectorOverlay()
            }
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback {
                dismissAreaSelectorOverlay()
            }
            areaSelectorBackCallback = callback
            selectorView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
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

        val (screenW, screenH) = getCurrentScreenSize()
        val params = WindowManager.LayoutParams(
            screenW,
            screenH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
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

        sideButton?.visibility = View.INVISIBLE
        val added = runCatching {
            windowManager.addView(selectorView, params)
            true
        }.getOrDefault(false)
        if (!added) {
            areaSelectorBackCallback = null
            if (!isStopping) {
                sideButton?.visibility = View.VISIBLE
            }
            return
        }
        areaSelectorView = selectorView
        selectorView.requestFocus()
    }

    private fun dismissAreaSelectorOverlay() {
        val view = areaSelectorView ?: return
        areaSelectorView = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = areaSelectorBackCallback as? OnBackInvokedCallback
            if (callback != null) {
                runCatching {
                    view.findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(callback)
                }
            }
        }
        areaSelectorBackCallback = null
        runCatching { windowManager.removeViewImmediate(view) }
        if (!isStopping) {
            sideButton?.visibility = View.VISIBLE
        }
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
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ScreenTranslatorService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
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
        dismissQuickSettingsOverlay()
        dismissAreaSelectorOverlay()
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
        private const val FOCUSED_RESCAN_PAD_PX = 24
        private const val MAX_SECTORS = 6

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }
}
