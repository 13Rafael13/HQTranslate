package com.hqtranslate.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ScanZone
import com.hqtranslate.app.core.TextBubble
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Full-screen transparent overlay that draws translated speech bubbles directly over the original text.
 *
 * Interactions designed for effortless comic reading:
 * - Drag/scroll up or down anywhere -> immediately dismisses the overlay ("mexer para cima/baixo tira a tradução")
 * - Single tap on empty/untranslated area -> closes active peek toolbar, or triggers additive focused scan at tap point
 * - Single tap on a translated bubble -> focused high-accuracy re-scan of that bubble (delayed 260ms to allow double-tap)
 * - Double-tap on any bubble (Ideia 6) -> opens quick-edit & glossary card right over the screen
 * - Long-press on a bubble (Ideia 7) -> keeps bubble in peek mode showing original text + floating
 *   action toolbar with "Juntar" (when 2+ bubbles), "Ouvir", "Copiar", and "X"
 * - Floating text over artwork (Ideia 5) -> rendered in a sleek dark translucent pill with soft white/violet stroke
 */
@SuppressLint("ViewConstructor")
class OverlayMaskView(
    context: Context,
    private val onDismissRequested: () -> Unit,
    private val onDoubleTapBubble: (TextBubble) -> Unit = {},
    private val onSpeakOriginal: (TextBubble) -> Unit = {},
    private val onCopyOriginal: (TextBubble) -> Unit = {},
    private val onTapEmptyArea: (rawX: Float, rawY: Float) -> Unit = { _, _ -> },
    private val onSingleTapBubble: (TextBubble) -> Unit = {},
    private val onMergeBubbleRequested: (TextBubble) -> Unit = {}
) : View(context) {

    private data class LayoutCacheKey(
        val bubbleId: Int,
        val displayText: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val textColor: Int,
        val isNarration: Boolean,
        val isFloatingOnArt: Boolean,
        val minBoundX: Int,
        val minBoundY: Int,
        val maxBoundX: Int,
        val maxBoundY: Int
    )

    private data class ClampedLayoutCacheKey(
        val bubbleId: Int,
        val displayText: String,
        val availW: Int,
        val availH: Int,
        val textColor: Int,
        val isNarration: Boolean
    )

    private data class PreparedBubbleLayout(
        val layout: StaticLayout,
        val rectLeft: Float,
        val rectTop: Float,
        val rectRight: Float,
        val rectBottom: Float,
        val availW: Int
    )

    private var bubbles: List<TextBubble> = emptyList()
    private var statusBadgeText: String = ""
    private var peekingBubbleId: Int? = null
    private var justEnteredPeek: Boolean = false
    private var downInsidePeekBar: Boolean = false
    private var focusPulseActive: Boolean = false
    private var focusPulseRawX: Float = 0f
    private var focusPulseRawY: Float = 0f
    private var focusPulseStartMs: Long = 0L

    private val density = resources.displayMetrics.density
    private val scaledDensity = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        1f,
        resources.displayMetrics
    )
    private val minTextSizePx = 7.5f * scaledDensity
    private val maxTextSizePx = 22f * scaledDensity

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastTapBubbleId: Int? = null
    private var lastTapTimeMs: Long = 0L
    private var pendingSingleTapBubble: TextBubble? = null

    // Pre-allocated screen coordinate buffer for display cutout defense
    private val screenLocation = IntArray(2)

    private val pendingSingleTapRunnable = Runnable {
        val target = pendingSingleTapBubble
        pendingSingleTapBubble = null
        lastTapBubbleId = null
        lastTapTimeMs = 0L
        if (target != null && peekingBubbleId == null && bubbles.any { it.id == target.id }) {
            onSingleTapBubble(target)
        }
    }

    private val longPressRunnable = Runnable {
        removeCallbacks(pendingSingleTapRunnable)
        pendingSingleTapBubble = null
        val hit = findBubbleAt(downX, downY)
        if (hit != null) {
            peekingBubbleId = hit.id
            justEnteredPeek = true
            lastTapBubbleId = null
            invalidate()
        }
    }

    // Pre-allocated Typefaces and Paints (zero per-frame allocations in onDraw)
    private val boldTypeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private val italicTypeface = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }

    private val artShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val artFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(232, 16, 18, 28)
        style = Paint.Style.FILL
    }

    private val artStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 196, 188, 255) // crisp soft white/violet stroke
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    private val peekOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 129, 120, 255)
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }

    private val peekBarBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(242, 18, 20, 34)
        style = Paint.Style.FILL
    }

    private val peekBarStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(170, 148, 138, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }

    private val peekBtnBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(55, 255, 255, 255)
        style = Paint.Style.FILL
    }

    private val peekMergeBtnBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(135, 108, 99, 255)
        style = Paint.Style.FILL
    }

    private val peekBtnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 13f * scaledDensity
        typeface = boldTypeface
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = boldTypeface
    }

    // Reusable scratch TextPaint for non-cached measurement steps (zero allocation in width/height probes)
    private val scratchMeasurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = boldTypeface
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 20, 24, 40)
        style = Paint.Style.FILL
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 13f * scaledDensity
        typeface = boldTypeface
    }

    private val revisedDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(108, 99, 255)
        style = Paint.Style.FILL
    }

    // Pre-allocated paints for sleek violet/cyan target focus ring during 1-tap additive focused scan
    private val focusGlowFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(38, 34, 211, 238)
        style = Paint.Style.FILL
    }

    private val focusOuterRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 34, 211, 238)
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * density
    }

    private val focusInnerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(225, 129, 120, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    private val focusCenterDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 165, 243, 252)
        style = Paint.Style.FILL
    }

    // Pre-allocated scratch RectF instances reused across draw & touch handling
    private val bubbleRect = RectF()
    private val shadowRect = RectF()
    private val pillRect = RectF()
    private val peekBarRect = RectF()
    private val mergeBtnRect = RectF()
    private val speakBtnRect = RectF()
    private val copyBtnRect = RectF()
    private val closeBtnRect = RectF()
    private var showMergeInPeekBar: Boolean = false
    private var useCompactPeekLabels: Boolean = false

    // Incremental StaticLayout + expanded-bounds cache keyed by (bubble.id, displayText, bounds, style)
    private val layoutCache = HashMap<LayoutCacheKey, PreparedBubbleLayout>()
    private val clampedLayoutCache = HashMap<ClampedLayoutCacheKey, StaticLayout>()
    private val expandedBoundsById = HashMap<Int, FloatArray>()

    // Reusable per-frame buffers for two-pass drawing with visual overlap guard
    private val frameDrawBubbles = ArrayList<TextBubble>()
    private val frameDrawPrepared = ArrayList<PreparedBubbleLayout>()
    private val frameDrawRects = ArrayList<FloatArray>()
    private val frameDrawColors = ArrayList<Int>()

    fun showFocusPulseAt(rawX: Float, rawY: Float) {
        focusPulseActive = true
        focusPulseRawX = rawX
        focusPulseRawY = rawY
        focusPulseStartMs = SystemClock.uptimeMillis()
        invalidate()
    }

    fun clearFocusPulse() {
        if (focusPulseActive) {
            focusPulseActive = false
            invalidate()
        }
    }

    fun updateBubbles(
        newBubbles: List<TextBubble>,
        comicMode: DetectedComicMode,
        scanZone: ScanZone,
        fromCache: Boolean,
        stage2Running: Boolean,
        customBadgeSuffix: String = "",
        progressLabel: String = ""
    ) {
        bubbles = newBubbles
        pruneStaleLayoutCache(newBubbles)
        if (peekingBubbleId != null && newBubbles.none { it.id == peekingBubbleId }) {
            peekingBubbleId = null
            downInsidePeekBar = false
        }
        val modeLabel = if (comicMode == DetectedComicMode.MANGA_RTL) "Mangá ←" else "HQ →"
        statusBadgeText = buildString {
            append(modeLabel)
            if (scanZone.shortBadge.isNotEmpty()) append(" • ${scanZone.shortBadge}")
            if (customBadgeSuffix.isNotEmpty()) append(" • $customBadgeSuffix")
            if (progressLabel.isNotBlank()) append(" • $progressLabel")
            if (fromCache) append(" • Cache")
            else if (stage2Running && progressLabel.isBlank()) append(" • Ajustando...")
        }
        invalidate()
    }

    private fun pruneStaleLayoutCache(newBubbles: List<TextBubble>) {
        if (newBubbles.isEmpty()) {
            layoutCache.clear()
            clampedLayoutCache.clear()
            expandedBoundsById.clear()
            return
        }
        val activeById = HashMap<Int, TextBubble>(newBubbles.size * 2)
        for (i in newBubbles.indices) {
            val b = newBubbles[i]
            activeById[b.id] = b
        }
        if (layoutCache.isNotEmpty()) {
            val iter = layoutCache.entries.iterator()
            while (iter.hasNext()) {
                val key = iter.next().key
                val b = activeById[key.bubbleId]
                if (b == null ||
                    b.displayText != key.displayText ||
                    b.bounds.left != key.left ||
                    b.bounds.top != key.top ||
                    b.bounds.right != key.right ||
                    b.bounds.bottom != key.bottom ||
                    b.isFloatingOnArt != key.isFloatingOnArt
                ) {
                    iter.remove()
                }
            }
        }
        if (clampedLayoutCache.isNotEmpty()) {
            val clampedIter = clampedLayoutCache.entries.iterator()
            while (clampedIter.hasNext()) {
                val key = clampedIter.next().key
                val b = activeById[key.bubbleId]
                if (b == null || b.displayText != key.displayText) {
                    clampedIter.remove()
                }
            }
        }
        if (expandedBoundsById.isNotEmpty()) {
            val boundsIter = expandedBoundsById.keys.iterator()
            while (boundsIter.hasNext()) {
                if (!activeById.containsKey(boundsIter.next())) {
                    boundsIter.remove()
                }
            }
        }
    }

    fun clearPeek() {
        if (peekingBubbleId != null) {
            peekingBubbleId = null
            justEnteredPeek = false
            downInsidePeekBar = false
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(longPressRunnable)
        removeCallbacks(pendingSingleTapRunnable)
        pendingSingleTapBubble = null
        focusPulseActive = false
        layoutCache.clear()
        clampedLayoutCache.clear()
        expandedBoundsById.clear()
        frameDrawBubbles.clear()
        frameDrawPrepared.clear()
        frameDrawRects.clear()
        frameDrawColors.clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (bubbles.isEmpty() && statusBadgeText.isBlank() && !focusPulseActive) return

        // Display cutout defense: align screen-absolute bubble coordinates even if OEM shifts window
        getLocationOnScreen(screenLocation)
        val screenOriginX = screenLocation[0].toFloat()
        val screenOriginY = screenLocation[1].toFloat()

        var activePeekBubble: TextBubble? = null

        canvas.save()
        canvas.translate(-screenOriginX, -screenOriginY)

        val edgePad = 2f * density
        val minBoundX = screenOriginX + edgePad
        val maxBoundX = screenOriginX + width.toFloat() - edgePad
        val minBoundY = screenOriginY + edgePad
        val maxBoundY = screenOriginY + height.toFloat() - edgePad
        val minBoxSpan = 8f * density

        frameDrawBubbles.clear()
        frameDrawPrepared.clear()
        frameDrawRects.clear()
        frameDrawColors.clear()

        // Pass 1: Prepare all layouts & expanded rects
        for (i in bubbles.indices) {
            val bubble = bubbles[i]
            if (bubble.id == peekingBubbleId) {
                activePeekBubble = bubble
                // Draw subtle glowing outline while peeking at the original lettering
                bubbleRect.set(bubble.bounds)
                bubbleRect.inset(-3f * density, -2f * density)
                val peekRadius = 7f * density
                canvas.drawRoundRect(bubbleRect, peekRadius, peekRadius, peekOutlinePaint)
                continue
            }

            bubbleRect.set(bubble.bounds)
            val padX = (if (bubbleRect.width() < 80f * density) 7f else 5f) * density
            val padY = (if (bubble.isFloatingOnArt) 4f else 3.5f) * density
            bubbleRect.inset(-padX, -padY)
            if (width > (minBoxSpan + edgePad * 2f)) {
                bubbleRect.left = bubbleRect.left.coerceIn(
                    minBoundX,
                    (maxBoundX - minBoxSpan).coerceAtLeast(minBoundX)
                )
                bubbleRect.right = bubbleRect.right.coerceIn(
                    bubbleRect.left + minBoxSpan,
                    maxBoundX
                )
            }
            if (height > (minBoxSpan + edgePad * 2f)) {
                bubbleRect.top = bubbleRect.top.coerceIn(
                    minBoundY,
                    (maxBoundY - minBoxSpan).coerceAtLeast(minBoundY)
                )
                bubbleRect.bottom = bubbleRect.bottom.coerceIn(
                    bubbleRect.top + minBoxSpan,
                    maxBoundY
                )
            }

            // Prepare layout & auto-expand tiny boxes BEFORE drawing the bubble background
            // so zero translated words are ever clipped or broken mid-word.
            val resolvedTextColor = if (bubble.isFloatingOnArt) {
                Color.rgb(248, 248, 252)
            } else {
                bubble.textColor
            }
            val prepared = prepareBubbleRectAndLayout(
                bubble = bubble,
                initialRect = bubbleRect,
                color = resolvedTextColor,
                isNarration = bubble.isNarrationBox,
                minBoundX = minBoundX,
                minBoundY = minBoundY,
                maxBoundX = maxBoundX,
                maxBoundY = maxBoundY
            )
            val stored = expandedBoundsById[bubble.id]
            val rectArr = if (stored != null) {
                stored[0] = prepared.rectLeft
                stored[1] = prepared.rectTop
                stored[2] = prepared.rectRight
                stored[3] = prepared.rectBottom
                stored
            } else {
                floatArrayOf(
                    prepared.rectLeft,
                    prepared.rectTop,
                    prepared.rectRight,
                    prepared.rectBottom
                ).also { expandedBoundsById[bubble.id] = it }
            }

            frameDrawBubbles.add(bubble)
            frameDrawPrepared.add(prepared)
            frameDrawRects.add(rectArr)
            frameDrawColors.add(resolvedTextColor)
        }

        // Pass 2: Lightweight pairwise visual overlap guard so neighboring masks never cover each other
        if (frameDrawRects.size >= 2) {
            resolveVerticalRectOverlaps(
                rects = frameDrawRects,
                minHeightPx = 28f * density,
                gapPx = 1.5f * density
            )
        }

        // Pass 3: Render all bubbles with resolved non-overlapping rects
        val innerPadV = 4f * density
        val minAvailH = (12f * density).toInt()
        for (i in frameDrawBubbles.indices) {
            val bubble = frameDrawBubbles[i]
            val prepared = frameDrawPrepared[i]
            val rectArr = frameDrawRects[i]
            bubbleRect.set(rectArr[0], rectArr[1], rectArr[2], rectArr[3])

            val origH = prepared.rectBottom - prepared.rectTop
            val clampedH = bubbleRect.height()
            val resolvedColor = frameDrawColors[i]
            val layoutToDraw = if (clampedH + 0.5f < origH &&
                prepared.layout.height > (clampedH - innerPadV)
            ) {
                val clampedAvailH = (clampedH - innerPadV).toInt().coerceAtLeast(minAvailH)
                val clampedKey = ClampedLayoutCacheKey(
                    bubbleId = bubble.id,
                    displayText = bubble.displayText,
                    availW = prepared.availW,
                    availH = clampedAvailH,
                    textColor = resolvedColor,
                    isNarration = bubble.isNarrationBox
                )
                clampedLayoutCache[clampedKey] ?: buildBestFitLayout(
                    text = bubble.displayText,
                    availW = prepared.availW,
                    availH = clampedAvailH,
                    color = resolvedColor,
                    isNarration = bubble.isNarrationBox
                ).also { clampedLayoutCache[clampedKey] = it }
            } else {
                prepared.layout
            }

            if (bubble.isFloatingOnArt) {
                // Ideia 5: Adaptive contrast translucent dark rounded pill over artwork
                val pillRadius = 10f * density

                shadowRect.set(bubbleRect)
                shadowRect.offset(2f * density, 3f * density)
                canvas.drawRoundRect(shadowRect, pillRadius, pillRadius, artShadowPaint)

                canvas.drawRoundRect(bubbleRect, pillRadius, pillRadius, artFillPaint)
                canvas.drawRoundRect(bubbleRect, pillRadius, pillRadius, artStrokePaint)

                drawFittedText(
                    canvas = canvas,
                    layout = layoutToDraw,
                    rect = bubbleRect,
                    availW = prepared.availW
                )
            } else {
                // Standard solid speech bubble or narration box
                val cornerRadius = (if (bubble.isNarrationBox) 4f else 9f) * density

                fillPaint.color = bubble.backgroundColor
                canvas.drawRoundRect(bubbleRect, cornerRadius, cornerRadius, fillPaint)

                borderPaint.color = Color.argb(
                    55,
                    Color.red(bubble.textColor),
                    Color.green(bubble.textColor),
                    Color.blue(bubble.textColor)
                )
                canvas.drawRoundRect(bubbleRect, cornerRadius, cornerRadius, borderPaint)

                drawFittedText(
                    canvas = canvas,
                    layout = layoutToDraw,
                    rect = bubbleRect,
                    availW = prepared.availW
                )
            }

            // Subtle violet dot on top-right corner if Stage 2 Mini-LLM refined this bubble
            if (bubble.isRevisedByLlm) {
                val dotInset = 4.5f * density
                canvas.drawCircle(
                    bubbleRect.right - dotInset,
                    bubbleRect.top + dotInset,
                    2.5f * density,
                    revisedDotPaint
                )
            }
        }

        // Visual focus target ring during 1-tap additive focused scan / bubble re-scan
        if (focusPulseActive) {
            drawFocusPulse(canvas)
        }

        // Ideia 7: Draw floating Merge, Copy & Listen toolbar anchored to the peeking bubble
        if (activePeekBubble != null) {
            drawPeekToolbar(canvas, activePeekBubble)
        }

        canvas.restore()

        // Compact floating mode/cache badge near top-center (drawn in view coords so it stays visible)
        if (statusBadgeText.isNotBlank()) {
            val textW = badgeTextPaint.measureText(statusBadgeText)
            val fm = badgeTextPaint.fontMetrics
            val textH = fm.descent - fm.ascent
            val padH = 12f * density
            val padV = 6f * density
            val pillH = textH + padV * 2f
            val cx = width / 2f
            val top = (height * 0.055f).coerceAtLeast(32f * density)
            pillRect.set(cx - textW / 2f - padH, top, cx + textW / 2f + padH, top + pillH)
            val badgeRadius = pillH / 2f
            canvas.drawRoundRect(pillRect, badgeRadius, badgeRadius, badgeBgPaint)
            val baselineY = pillRect.centerY() - (fm.descent + fm.ascent) / 2f
            canvas.drawText(statusBadgeText, cx - textW / 2f, baselineY, badgeTextPaint)
        }
    }

    /**
     * Draws a sleek subtle pulsing violet/cyan concentric target ring at (focusPulseRawX, focusPulseRawY)
     * in screen coordinates while 1-tap additive focused scan or bubble re-scan runs (~150-250ms).
     */
    private fun drawFocusPulse(canvas: Canvas) {
        val elapsedMs = (SystemClock.uptimeMillis() - focusPulseStartMs).coerceAtLeast(0L)
        if (elapsedMs > FOCUS_PULSE_MAX_DURATION_MS) {
            focusPulseActive = false
            return
        }
        val phase = (elapsedMs % FOCUS_PULSE_PERIOD_MS).toFloat() / FOCUS_PULSE_PERIOD_MS.toFloat()
        val cx = focusPulseRawX
        val cy = focusPulseRawY

        val glowRadius = (16f + 12f * phase) * density
        focusGlowFillPaint.alpha = (42f * (1f - 0.55f * phase)).toInt().coerceIn(12, 60)
        canvas.drawCircle(cx, cy, glowRadius, focusGlowFillPaint)

        val outerRadius = (17f + 13f * phase) * density
        focusOuterRingPaint.alpha = (220f * (1f - 0.65f * phase)).toInt().coerceIn(55, 230)
        canvas.drawCircle(cx, cy, outerRadius, focusOuterRingPaint)

        val breath = sin(phase * Math.PI.toFloat())
        val innerRadius = (11.5f + 2.5f * breath) * density
        focusInnerRingPaint.alpha = (195f + 40f * breath).toInt().coerceIn(160, 245)
        canvas.drawCircle(cx, cy, innerRadius, focusInnerRingPaint)

        val tickInner = innerRadius + 2.2f * density
        val tickOuter = innerRadius + 6.0f * density
        canvas.drawLine(cx - tickOuter, cy, cx - tickInner, cy, focusOuterRingPaint)
        canvas.drawLine(cx + tickInner, cy, cx + tickOuter, cy, focusOuterRingPaint)
        canvas.drawLine(cx, cy - tickOuter, cx, cy - tickInner, focusOuterRingPaint)
        canvas.drawLine(cx, cy + tickInner, cx, cy + tickOuter, focusOuterRingPaint)

        canvas.drawCircle(cx, cy, 2.3f * density, focusCenterDotPaint)

        if (isAttachedToWindow && visibility == VISIBLE) {
            postInvalidateOnAnimation()
        }
    }

    private fun computePeekToolbarRects(bubble: TextBubble) {
        getLocationOnScreen(screenLocation)
        val screenOriginX = screenLocation[0].toFloat()
        val screenOriginY = screenLocation[1].toFloat()

        val padH = 8f * density
        val padV = 6f * density
        val gap = 6f * density
        val btnH = 34f * density
        val barH = btnH + padV * 2f
        val screenMargin = 10f * density
        val maxAllowedBarW = (width - screenMargin * 2f).coerceAtLeast(180f * density)

        val showMerge = bubbles.size >= 2
        showMergeInPeekBar = showMerge

        val mergeFullW = if (showMerge) peekBtnTextPaint.measureText(LABEL_MERGE) + 18f * density else 0f
        val speakFullW = peekBtnTextPaint.measureText(LABEL_SPEAK) + 20f * density
        val copyFullW = peekBtnTextPaint.measureText(LABEL_COPY) + 20f * density
        val closeW = 34f * density
        val gapCount = if (showMerge) 3 else 2
        val fullBarW = padH * 2f + mergeFullW + speakFullW + copyFullW + closeW + gap * gapCount

        val mergeW: Float
        val speakW: Float
        val copyW: Float
        val barW: Float
        if (showMerge && fullBarW > maxAllowedBarW) {
            useCompactPeekLabels = true
            mergeW = mergeFullW
            speakW = maxOf(38f * density, peekBtnTextPaint.measureText(LABEL_SPEAK_COMPACT) + 16f * density)
            copyW = maxOf(38f * density, peekBtnTextPaint.measureText(LABEL_COPY_COMPACT) + 16f * density)
            barW = padH * 2f + mergeW + speakW + copyW + closeW + gap * 3f
        } else {
            useCompactPeekLabels = false
            mergeW = mergeFullW
            speakW = speakFullW
            copyW = copyFullW
            barW = fullBarW
        }

        val minLeft = screenOriginX + screenMargin
        val maxLeft = (screenOriginX + width - barW - screenMargin).coerceAtLeast(minLeft)
        val barLeft = (bubble.bounds.exactCenterX() - barW / 2f).coerceIn(minLeft, maxLeft)

        val anchorGap = 10f * density
        val preferredTop = bubble.bounds.top - anchorGap - barH
        val safeTop = screenOriginY + 48f * density
        val barTop = if (preferredTop >= safeTop) {
            preferredTop
        } else {
            val belowTop = bubble.bounds.bottom + anchorGap
            val maxBottomTop = (screenOriginY + height - barH - 16f * density).coerceAtLeast(screenOriginY + screenMargin)
            belowTop.coerceAtMost(maxBottomTop)
        }

        peekBarRect.set(barLeft, barTop, barLeft + barW, barTop + barH)

        var cursorX = barLeft + padH
        val btnTop = barTop + padV
        val btnBottom = btnTop + btnH

        if (showMerge) {
            mergeBtnRect.set(cursorX, btnTop, cursorX + mergeW, btnBottom)
            cursorX += mergeW + gap
        } else {
            mergeBtnRect.setEmpty()
        }

        speakBtnRect.set(cursorX, btnTop, cursorX + speakW, btnBottom)
        cursorX += speakW + gap

        copyBtnRect.set(cursorX, btnTop, cursorX + copyW, btnBottom)
        cursorX += copyW + gap

        closeBtnRect.set(cursorX, btnTop, cursorX + closeW, btnBottom)
    }

    private fun drawPeekToolbar(canvas: Canvas, bubble: TextBubble) {
        computePeekToolbarRects(bubble)

        val barRadius = peekBarRect.height() / 2f
        shadowRect.set(peekBarRect)
        shadowRect.offset(0f, 3f * density)
        canvas.drawRoundRect(shadowRect, barRadius, barRadius, artShadowPaint)
        canvas.drawRoundRect(peekBarRect, barRadius, barRadius, peekBarBgPaint)
        canvas.drawRoundRect(peekBarRect, barRadius, barRadius, peekBarStrokePaint)

        val btnRadius = speakBtnRect.height() / 2f
        if (showMergeInPeekBar && !mergeBtnRect.isEmpty) {
            canvas.drawRoundRect(mergeBtnRect, btnRadius, btnRadius, peekMergeBtnBgPaint)
        }
        canvas.drawRoundRect(speakBtnRect, btnRadius, btnRadius, peekBtnBgPaint)
        canvas.drawRoundRect(copyBtnRect, btnRadius, btnRadius, peekBtnBgPaint)
        canvas.drawRoundRect(closeBtnRect, btnRadius, btnRadius, peekBtnBgPaint)

        val textBaselineOffset = -(peekBtnTextPaint.descent() + peekBtnTextPaint.ascent()) / 2f
        if (showMergeInPeekBar && !mergeBtnRect.isEmpty) {
            canvas.drawText(
                LABEL_MERGE,
                mergeBtnRect.centerX(),
                mergeBtnRect.centerY() + textBaselineOffset,
                peekBtnTextPaint
            )
        }
        canvas.drawText(
            if (useCompactPeekLabels) LABEL_SPEAK_COMPACT else LABEL_SPEAK,
            speakBtnRect.centerX(),
            speakBtnRect.centerY() + textBaselineOffset,
            peekBtnTextPaint
        )
        canvas.drawText(
            if (useCompactPeekLabels) LABEL_COPY_COMPACT else LABEL_COPY,
            copyBtnRect.centerX(),
            copyBtnRect.centerY() + textBaselineOffset,
            peekBtnTextPaint
        )
        canvas.drawText(
            LABEL_CLOSE,
            closeBtnRect.centerX(),
            closeBtnRect.centerY() + textBaselineOffset,
            peekBtnTextPaint
        )
    }

    /**
     * Measures & caches the best-fit StaticLayout for a bubble and symmetrically auto-expands
     * tiny boxes (clamped cleanly inside screen bounds) BEFORE drawing the background mask,
     * so long Portuguese words or phrases are never clipped or broken mid-word.
     */
    private fun prepareBubbleRectAndLayout(
        bubble: TextBubble,
        initialRect: RectF,
        color: Int,
        isNarration: Boolean,
        minBoundX: Float,
        minBoundY: Float,
        maxBoundX: Float,
        maxBoundY: Float
    ): PreparedBubbleLayout {
        val cacheKey = LayoutCacheKey(
            bubbleId = bubble.id,
            displayText = bubble.displayText,
            left = bubble.bounds.left,
            top = bubble.bounds.top,
            right = bubble.bounds.right,
            bottom = bubble.bounds.bottom,
            textColor = color,
            isNarration = isNarration,
            isFloatingOnArt = bubble.isFloatingOnArt,
            minBoundX = minBoundX.toInt(),
            minBoundY = minBoundY.toInt(),
            maxBoundX = maxBoundX.toInt(),
            maxBoundY = maxBoundY.toInt()
        )
        layoutCache[cacheKey]?.let { return it }

        val text = bubble.displayText
        val innerPadH = 6f * density
        val innerPadV = 4f * density
        val minAvailW = (16f * density).toInt()
        val minAvailH = (12f * density).toInt()

        val availW = (initialRect.width() - innerPadH).toInt().coerceAtLeast(minAvailW)
        val availH = (initialRect.height() - innerPadV).toInt().coerceAtLeast(minAvailH)

        val initialLayout = buildBestFitLayout(
            text = text,
            availW = availW,
            availH = availH,
            color = color,
            isNarration = isNarration
        )

        val longestWordAtLayoutSize = maxWordWidth(text, initialLayout.paint)
        val needsExpansion = text.isNotBlank() &&
            (initialLayout.height > availH || longestWordAtLayoutSize > availW.toFloat())

        val prepared = if (!needsExpansion) {
            PreparedBubbleLayout(
                layout = initialLayout,
                rectLeft = initialRect.left,
                rectTop = initialRect.top,
                rectRight = initialRect.right,
                rectBottom = initialRect.bottom,
                availW = availW
            )
        } else {
            val minTp = scratchMeasurePaint.apply {
                this.color = color
                typeface = if (isNarration) italicTypeface else boldTypeface
                textSize = minTextSizePx
            }
            val longestWordMinW = maxWordWidth(text, minTp)
            val singleLineText = if (text.indexOf('\n') >= 0) text.replace('\n', ' ') else text
            val singleLineMinW = minTp.measureText(singleLineText)
            val minWordAvailW = ceil(longestWordMinW + 2f * density)

            val targetAvailW = if (initialLayout.height > availH) {
                val ratio = (initialLayout.height.toFloat() / availH.coerceAtLeast(1)).coerceAtLeast(1f)
                val balancedW = availW.toFloat() * sqrt(ratio)
                maxOf(availW.toFloat(), minWordAvailW, balancedW)
                    .coerceAtMost(maxOf(minWordAvailW, singleLineMinW + 4f * density))
            } else {
                maxOf(availW.toFloat(), minWordAvailW)
            }
            val requiredBoxW = maxOf(initialRect.width(), targetAvailW + innerPadH)

            // First expand horizontally within screen bounds so vertical height measurement uses real width
            val horizExpanded = computeExpandedBoxBounds(
                left = initialRect.left,
                top = initialRect.top,
                right = initialRect.right,
                bottom = initialRect.bottom,
                requiredW = requiredBoxW,
                requiredH = initialRect.height(),
                minX = minBoundX,
                minY = minBoundY,
                maxX = maxBoundX,
                maxY = maxBoundY
            )
            val widenedAvailW = ((horizExpanded[2] - horizExpanded[0]) - innerPadH)
                .toInt()
                .coerceAtLeast(minAvailW)
            val minMeasureLayout = buildStaticLayout(text, minTp, widenedAvailW)
            val requiredBoxH = maxOf(
                initialRect.height(),
                minMeasureLayout.height + innerPadV + 2f * density
            )

            var expanded = computeExpandedBoxBounds(
                left = initialRect.left,
                top = initialRect.top,
                right = initialRect.right,
                bottom = initialRect.bottom,
                requiredW = requiredBoxW,
                requiredH = requiredBoxH,
                minX = minBoundX,
                minY = minBoundY,
                maxX = maxBoundX,
                maxY = maxBoundY
            )
            val finalAvailW = ((expanded[2] - expanded[0]) - innerPadH)
                .toInt()
                .coerceAtLeast(minAvailW)
            val finalAvailH = ((expanded[3] - expanded[1]) - innerPadV)
                .toInt()
                .coerceAtLeast(minAvailH)
            val finalLayout = buildBestFitLayout(
                text = text,
                availW = finalAvailW,
                availH = finalAvailH,
                color = color,
                isNarration = isNarration
            )
            if (finalLayout.height > finalAvailH) {
                expanded = computeExpandedBoxBounds(
                    left = expanded[0],
                    top = expanded[1],
                    right = expanded[2],
                    bottom = expanded[3],
                    requiredW = expanded[2] - expanded[0],
                    requiredH = finalLayout.height + innerPadV + 2f * density,
                    minX = minBoundX,
                    minY = minBoundY,
                    maxX = maxBoundX,
                    maxY = maxBoundY
                )
            }

            PreparedBubbleLayout(
                layout = finalLayout,
                rectLeft = expanded[0],
                rectTop = expanded[1],
                rectRight = expanded[2],
                rectBottom = expanded[3],
                availW = finalAvailW
            )
        }

        layoutCache[cacheKey] = prepared
        return prepared
    }

    private fun drawFittedText(
        canvas: Canvas,
        layout: StaticLayout,
        rect: RectF,
        availW: Int
    ) {
        canvas.save()
        canvas.clipRect(rect)
        val dx = rect.left + (rect.width() - availW) / 2f
        val dy = rect.top + ((rect.height() - layout.height) / 2f).coerceAtLeast(1.5f * density)
        canvas.translate(dx, dy)
        layout.draw(canvas)
        canvas.restore()
    }

    /**
     * Binary-searches font size across minTextSizePx..maxTextSizePx (max ~5 StaticLayout builds).
     */
    private fun buildBestFitLayout(
        text: String,
        availW: Int,
        availH: Int,
        color: Int,
        isNarration: Boolean
    ): StaticLayout {
        val tp = TextPaint(textPaint).apply {
            this.color = color
            typeface = if (isNarration) italicTypeface else boldTypeface
        }

        var lo = minTextSizePx
        var hi = (availH * 0.72f).coerceIn(minTextSizePx, maxTextSizePx)

        // Fast path: check upper bound first (many short/medium bubbles finish in 1 build)
        tp.textSize = hi
        if (allWordsFit(text, tp, availW.toFloat())) {
            val topLayout = buildStaticLayout(text, tp, availW)
            if (topLayout.height <= availH || hi <= lo + 0.5f) {
                return topLayout
            }
        }

        // Binary search (at most 4 iterations -> total <= 5 StaticLayout builds)
        var bestLayout: StaticLayout? = null
        var bestSize = lo
        val precision = 0.6f * scaledDensity
        var iter = 0
        while (iter < 4 && (hi - lo) > precision) {
            val mid = (lo + hi) * 0.5f
            tp.textSize = mid
            if (allWordsFit(text, tp, availW.toFloat())) {
                val candidate = buildStaticLayout(text, tp, availW)
                if (candidate.height <= availH) {
                    bestLayout = candidate
                    bestSize = mid
                    lo = mid
                } else {
                    hi = mid
                }
            } else {
                hi = mid
            }
            iter++
        }

        return if (bestLayout != null) {
            // Restore exact textSize used when bestLayout was measured (StaticLayout holds tp ref)
            tp.textSize = bestSize
            bestLayout
        } else {
            tp.textSize = lo
            buildStaticLayout(text, tp, availW)
        }
    }

    private fun isWordDelimiter(c: Char): Boolean {
        return c == ' ' || c == '\n' || c == '\r' || c == '\t'
    }

    private fun allWordsFit(text: String, tp: Paint, maxWidth: Float): Boolean {
        val len = text.length
        var start = -1
        for (i in 0 until len) {
            if (isWordDelimiter(text[i])) {
                if (start >= 0) {
                    if (tp.measureText(text, start, i) > maxWidth) return false
                    start = -1
                }
            } else if (start < 0) {
                start = i
            }
        }
        if (start >= 0 && tp.measureText(text, start, len) > maxWidth) {
            return false
        }
        return true
    }

    private fun maxWordWidth(text: String, tp: Paint): Float {
        val len = text.length
        var maxW = 0f
        var start = -1
        for (i in 0 until len) {
            if (isWordDelimiter(text[i])) {
                if (start >= 0) {
                    val w = tp.measureText(text, start, i)
                    if (w > maxW) maxW = w
                    start = -1
                }
            } else if (start < 0) {
                start = i
            }
        }
        if (start >= 0) {
            val w = tp.measureText(text, start, len)
            if (w > maxW) maxW = w
        }
        return maxW
    }

    private fun buildStaticLayout(text: String, tp: TextPaint, availW: Int): StaticLayout {
        return StaticLayout.Builder
            .obtain(text, 0, text.length, tp, availW)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .setLineSpacing(0f, 0.96f)
            .setIncludePad(false)
            .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
            .setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
            .build()
    }

    private fun findBubbleAt(screenX: Float, screenY: Float): TextBubble? {
        val hitPad = 6f * density
        return bubbles.firstOrNull { b ->
            val expanded = expandedBoundsById[b.id]
            val l = expanded?.get(0) ?: b.bounds.left.toFloat()
            val t = expanded?.get(1) ?: b.bounds.top.toFloat()
            val r = expanded?.get(2) ?: b.bounds.right.toFloat()
            val bt = expanded?.get(3) ?: b.bounds.bottom.toFloat()
            screenX >= l - hitPad && screenX <= r + hitPad &&
                screenY >= t - hitPad && screenY <= bt + hitPad
        }
    }

    private fun findPeekingBubble(): TextBubble? {
        val id = peekingBubbleId ?: return null
        return bubbles.firstOrNull { it.id == id }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        getLocationOnScreen(screenLocation)
        val touchX = event.x + screenLocation[0]
        val touchY = event.y + screenLocation[1]

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = touchX
                downY = touchY
                justEnteredPeek = false

                val peeking = findPeekingBubble()
                if (peeking != null) {
                    removeCallbacks(pendingSingleTapRunnable)
                    pendingSingleTapBubble = null
                    computePeekToolbarRects(peeking)
                    downInsidePeekBar = peekBarRect.contains(touchX, touchY)
                } else {
                    downInsidePeekBar = false
                    postDelayed(longPressRunnable, LONG_PRESS_PEEK_MS)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = abs(touchX - downX)
                val dy = abs(touchY - downY)

                // Protect taps on Juntar/Ouvir/Copiar/X from small finger jitter inside peekBarRect
                if (downInsidePeekBar) {
                    if (peekBarRect.contains(touchX, touchY) || (dx <= touchSlop * 2f && dy <= touchSlop * 2f)) {
                        return true
                    }
                    // Finger dragged well outside the peek toolbar -> treat as cancel of button press, not dismiss
                    return true
                }

                if (!justEnteredPeek && (dy > touchSlop || dx > touchSlop)) {
                    // User scrolled/moved up or down -> immediately clear translation overlay
                    removeCallbacks(longPressRunnable)
                    removeCallbacks(pendingSingleTapRunnable)
                    pendingSingleTapBubble = null
                    focusPulseActive = false
                    peekingBubbleId = null
                    lastTapBubbleId = null
                    lastTapTimeMs = 0L
                    onDismissRequested()
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                val startedOnPeekBar = downInsidePeekBar
                downInsidePeekBar = false

                if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    removeCallbacks(pendingSingleTapRunnable)
                    pendingSingleTapBubble = null
                    justEnteredPeek = false
                    return true
                }

                // If we just triggered long-press peek on this gesture, keep peek & toolbar visible
                if (justEnteredPeek) {
                    justEnteredPeek = false
                    return true
                }

                val dist = hypot((touchX - downX).toDouble(), (touchY - downY).toDouble())
                val allowedTapSlop = if (startedOnPeekBar) touchSlop * 2.5 else touchSlop.toDouble()
                if (dist > allowedTapSlop) {
                    removeCallbacks(pendingSingleTapRunnable)
                    pendingSingleTapBubble = null
                    return true
                }

                // Handle taps while a bubble is in peek mode (Ideia 7 toolbar + Merge)
                val peeking = findPeekingBubble()
                if (peeking != null) {
                    computePeekToolbarRects(peeking)
                    when {
                        showMergeInPeekBar && !mergeBtnRect.isEmpty && mergeBtnRect.contains(touchX, touchY) -> {
                            peekingBubbleId = null
                            invalidate()
                            onMergeBubbleRequested(peeking)
                        }
                        speakBtnRect.contains(touchX, touchY) -> {
                            onSpeakOriginal(peeking)
                        }
                        copyBtnRect.contains(touchX, touchY) -> {
                            onCopyOriginal(peeking)
                            peekingBubbleId = null
                            invalidate()
                        }
                        closeBtnRect.contains(touchX, touchY) -> {
                            peekingBubbleId = null
                            invalidate()
                        }
                        startedOnPeekBar && peekBarRect.contains(touchX, touchY) -> {
                            // Tapped on toolbar padding between buttons -> keep peek toolbar open
                        }
                        else -> {
                            // Tapping outside toolbar closes peek mode cleanly without dismissing overlay
                            peekingBubbleId = null
                            invalidate()
                        }
                    }
                    return true
                }

                val tapped = findBubbleAt(touchX, touchY)
                if (tapped == null) {
                    removeCallbacks(pendingSingleTapRunnable)
                    pendingSingleTapBubble = null
                    lastTapBubbleId = null
                    lastTapTimeMs = 0L
                    onTapEmptyArea(event.rawX, event.rawY)
                } else {
                    // Ideia 6 + Focused Re-Scan: 260ms debounce separates double-tap (Quick-Edit)
                    // from single-tap (Focused High-Accuracy Re-Scan) with zero conflicts.
                    val now = SystemClock.uptimeMillis()
                    if (lastTapBubbleId == tapped.id && (now - lastTapTimeMs) <= DOUBLE_TAP_WINDOW_MS) {
                        removeCallbacks(pendingSingleTapRunnable)
                        pendingSingleTapBubble = null
                        lastTapBubbleId = null
                        lastTapTimeMs = 0L
                        onDoubleTapBubble(tapped)
                    } else {
                        removeCallbacks(pendingSingleTapRunnable)
                        lastTapBubbleId = tapped.id
                        lastTapTimeMs = now
                        pendingSingleTapBubble = tapped
                        postDelayed(pendingSingleTapRunnable, DOUBLE_TAP_WINDOW_MS)
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        private const val LONG_PRESS_PEEK_MS = 320L
        private const val DOUBLE_TAP_WINDOW_MS = 260L
        private const val FOCUS_PULSE_PERIOD_MS = 520L
        private const val FOCUS_PULSE_MAX_DURATION_MS = 2500L
        private const val LABEL_MERGE = "🔗 Juntar"
        private const val LABEL_SPEAK = "🔊 Ouvir"
        private const val LABEL_COPY = "📋 Copiar"
        private const val LABEL_SPEAK_COMPACT = "🔊"
        private const val LABEL_COPY_COMPACT = "📋"
        private const val LABEL_CLOSE = "✕"

        /**
         * Pure JVM-testable helper that symmetrically expands a bubble box outward so its
         * width and height fit requiredW and requiredH without clipping text, while shifting
         * and clamping cleanly inside the visible screen area (minX..maxX, minY..maxY).
         * Returns a 4-element FloatArray of (newLeft, newTop, newRight, newBottom).
         */
        internal fun computeExpandedBoxBounds(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            requiredW: Float,
            requiredH: Float,
            minX: Float,
            minY: Float,
            maxX: Float,
            maxY: Float
        ): FloatArray {
            val safeMinX = minOf(minX, maxX)
            val safeMaxX = maxOf(minX, maxX)
            val safeMinY = minOf(minY, maxY)
            val safeMaxY = maxOf(minY, maxY)
            val maxSpanW = (safeMaxX - safeMinX).coerceAtLeast(0f)
            val maxSpanH = (safeMaxY - safeMinY).coerceAtLeast(0f)

            val curW = (right - left).coerceAtLeast(0f)
            val curH = (bottom - top).coerceAtLeast(0f)
            val targetW = maxOf(curW, requiredW).coerceAtMost(maxSpanW)
            val targetH = maxOf(curH, requiredH).coerceAtMost(maxSpanH)

            val cx = (left + right) * 0.5f
            val cy = (top + bottom) * 0.5f

            var newLeft = cx - targetW * 0.5f
            var newRight = newLeft + targetW
            if (newLeft < safeMinX) {
                newLeft = safeMinX
                newRight = (safeMinX + targetW).coerceAtMost(safeMaxX)
            } else if (newRight > safeMaxX) {
                newRight = safeMaxX
                newLeft = (safeMaxX - targetW).coerceAtLeast(safeMinX)
            }

            var newTop = cy - targetH * 0.5f
            var newBottom = newTop + targetH
            if (newTop < safeMinY) {
                newTop = safeMinY
                newBottom = (safeMinY + targetH).coerceAtMost(safeMaxY)
            } else if (newBottom > safeMaxY) {
                newBottom = safeMaxY
                newTop = (safeMaxY - targetH).coerceAtLeast(safeMinY)
            }

            return floatArrayOf(newLeft, newTop, newRight, newBottom)
        }

        /**
         * Pure JVM-testable pairwise visual overlap guard: when two vertically stacked bubble
         * rects intersect (one strictly above the other), clamps upper.bottom / lower.top toward
         * their midpoint so neighboring masks never cover each other's text, while preserving at
         * least minHeightPx for both bubbles.
         */
        internal fun resolveVerticalRectOverlaps(
            rects: List<FloatArray>,
            minHeightPx: Float,
            gapPx: Float = 1.5f
        ) {
            val n = rects.size
            if (n < 2) return
            val halfGap = (gapPx * 0.5f).coerceAtLeast(0f)
            for (i in 0 until n) {
                val a = rects[i]
                for (j in i + 1 until n) {
                    val b = rects[j]
                    if (a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1]) {
                        val aCenterY = (a[1] + a[3]) * 0.5f
                        val bCenterY = (b[1] + b[3]) * 0.5f
                        val upper: FloatArray
                        val lower: FloatArray
                        if (a[1] < b[1] && a[3] < b[3] && aCenterY < bCenterY) {
                            upper = a
                            lower = b
                        } else if (b[1] < a[1] && b[3] < a[3] && bCenterY < aCenterY) {
                            upper = b
                            lower = a
                        } else {
                            continue
                        }
                        val overlapY = upper[3] - lower[1]
                        if (overlapY <= 0f) continue
                        val minBubbleH = minOf(upper[3] - upper[1], lower[3] - lower[1])
                        // Skip side-by-side bubbles that merely graze horizontally
                        if (overlapY > minBubbleH * 0.75f) continue

                        val lowSplit = upper[1] + minHeightPx + halfGap
                        val highSplit = lower[3] - minHeightPx - halfGap
                        if (lowSplit <= highSplit) {
                            val mid = (upper[3] + lower[1]) * 0.5f
                            val split = mid.coerceIn(lowSplit, highSplit)
                            upper[3] = minOf(upper[3], split - halfGap)
                            lower[1] = maxOf(lower[1], split + halfGap)
                        }
                    }
                }
            }
        }
    }
}
