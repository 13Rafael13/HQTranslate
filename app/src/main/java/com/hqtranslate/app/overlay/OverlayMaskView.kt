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
import kotlin.math.hypot

/**
 * Full-screen transparent overlay that draws translated speech bubbles directly over the original text.
 *
 * Interactions designed for effortless comic reading:
 * - Drag/scroll up or down anywhere -> immediately dismisses the overlay ("mexer para cima/baixo tira a tradução")
 * - Tap outside any bubble -> closes active peek toolbar, or dismisses the overlay
 * - Double-tap on any bubble (Ideia 6) -> opens quick-edit & glossary card right over the screen
 * - Long-press on a bubble (Ideia 7) -> keeps bubble in peek mode showing original text + floating
 *   action toolbar with "Ouvir", "Copiar", and "X"
 * - Floating text over artwork (Ideia 5) -> rendered in a sleek dark translucent pill with soft white/violet stroke
 */
@SuppressLint("ViewConstructor")
class OverlayMaskView(
    context: Context,
    private val onDismissRequested: () -> Unit,
    private val onDoubleTapBubble: (TextBubble) -> Unit = {},
    private val onSpeakOriginal: (TextBubble) -> Unit = {},
    private val onCopyOriginal: (TextBubble) -> Unit = {}
) : View(context) {

    private data class LayoutCacheKey(
        val bubbleId: Int,
        val displayText: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val textColor: Int,
        val isNarration: Boolean
    )

    private var bubbles: List<TextBubble> = emptyList()
    private var statusBadgeText: String = ""
    private var peekingBubbleId: Int? = null
    private var justEnteredPeek: Boolean = false
    private var downInsidePeekBar: Boolean = false

    private val density = resources.displayMetrics.density
    private val scaledDensity = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        1f,
        resources.displayMetrics
    )
    private val minTextSizePx = 10f * scaledDensity
    private val maxTextSizePx = 22f * scaledDensity

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastTapBubbleId: Int? = null
    private var lastTapTimeMs: Long = 0L

    // Pre-allocated screen coordinate buffer for display cutout defense
    private val screenLocation = IntArray(2)

    private val longPressRunnable = Runnable {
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

    private val peekBtnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 13f * scaledDensity
        typeface = boldTypeface
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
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

    // Pre-allocated scratch RectF instances reused across draw & touch handling
    private val bubbleRect = RectF()
    private val shadowRect = RectF()
    private val pillRect = RectF()
    private val peekBarRect = RectF()
    private val speakBtnRect = RectF()
    private val copyBtnRect = RectF()
    private val closeBtnRect = RectF()

    // Incremental StaticLayout cache keyed by (bubble.id, displayText, bounds, style)
    private val layoutCache = HashMap<LayoutCacheKey, StaticLayout>()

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
            return
        }
        if (layoutCache.isEmpty()) return
        val activeById = HashMap<Int, TextBubble>(newBubbles.size * 2)
        for (i in newBubbles.indices) {
            val b = newBubbles[i]
            activeById[b.id] = b
        }
        val iter = layoutCache.entries.iterator()
        while (iter.hasNext()) {
            val key = iter.next().key
            val b = activeById[key.bubbleId]
            if (b == null ||
                b.displayText != key.displayText ||
                b.bounds.left != key.left ||
                b.bounds.top != key.top ||
                b.bounds.right != key.right ||
                b.bounds.bottom != key.bottom
            ) {
                iter.remove()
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
        layoutCache.clear()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (bubbles.isEmpty() && statusBadgeText.isBlank()) return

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
                    bubble = bubble,
                    rect = bubbleRect,
                    color = Color.rgb(248, 248, 252),
                    isNarration = bubble.isNarrationBox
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
                    bubble = bubble,
                    rect = bubbleRect,
                    color = bubble.textColor,
                    isNarration = bubble.isNarrationBox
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

        // Ideia 7: Draw floating Copy & Listen toolbar anchored to the peeking bubble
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

    private fun computePeekToolbarRects(bubble: TextBubble) {
        getLocationOnScreen(screenLocation)
        val screenOriginX = screenLocation[0].toFloat()
        val screenOriginY = screenLocation[1].toFloat()

        val padH = 8f * density
        val padV = 6f * density
        val gap = 6f * density
        val btnH = 34f * density
        val barH = btnH + padV * 2f

        val speakW = peekBtnTextPaint.measureText(LABEL_SPEAK) + 22f * density
        val copyW = peekBtnTextPaint.measureText(LABEL_COPY) + 22f * density
        val closeW = 34f * density
        val barW = padH * 2f + speakW + copyW + closeW + gap * 2f

        val screenMargin = 10f * density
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
        canvas.drawRoundRect(speakBtnRect, btnRadius, btnRadius, peekBtnBgPaint)
        canvas.drawRoundRect(copyBtnRect, btnRadius, btnRadius, peekBtnBgPaint)
        canvas.drawRoundRect(closeBtnRect, btnRadius, btnRadius, peekBtnBgPaint)

        val textBaselineOffset = -(peekBtnTextPaint.descent() + peekBtnTextPaint.ascent()) / 2f
        canvas.drawText(
            LABEL_SPEAK,
            speakBtnRect.centerX(),
            speakBtnRect.centerY() + textBaselineOffset,
            peekBtnTextPaint
        )
        canvas.drawText(
            LABEL_COPY,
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

    private fun drawFittedText(
        canvas: Canvas,
        bubble: TextBubble,
        rect: RectF,
        color: Int,
        isNarration: Boolean
    ) {
        val availW = (rect.width() - 6f * density).toInt().coerceAtLeast((16f * density).toInt())
        val availH = (rect.height() - 4f * density).toInt().coerceAtLeast((12f * density).toInt())

        val cacheKey = LayoutCacheKey(
            bubbleId = bubble.id,
            displayText = bubble.displayText,
            left = bubble.bounds.left,
            top = bubble.bounds.top,
            right = bubble.bounds.right,
            bottom = bubble.bounds.bottom,
            textColor = color,
            isNarration = isNarration
        )

        val cached = layoutCache[cacheKey]
        val layout = if (cached != null) {
            cached
        } else {
            val built = buildBestFitLayout(
                text = bubble.displayText,
                availW = availW,
                availH = availH,
                color = color,
                isNarration = isNarration
            )
            layoutCache[cacheKey] = built
            built
        }

        canvas.save()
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
        val words = text.split(' ', '\n', '\r', '\t').filter { it.isNotEmpty() }
        val tp = TextPaint(textPaint).apply {
            this.color = color
            typeface = if (isNarration) italicTypeface else boldTypeface
        }

        var lo = minTextSizePx
        var hi = (availH * 0.44f).coerceIn(minTextSizePx, maxTextSizePx)

        // Fast path: check upper bound first (many short/medium bubbles finish in 1 build)
        tp.textSize = hi
        if (allWordsFit(words, tp, availW.toFloat())) {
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
            if (allWordsFit(words, tp, availW.toFloat())) {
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

    private fun allWordsFit(words: List<String>, tp: TextPaint, maxWidth: Float): Boolean {
        for (i in words.indices) {
            if (tp.measureText(words[i]) > maxWidth) return false
        }
        return true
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
            screenX >= b.bounds.left - hitPad && screenX <= b.bounds.right + hitPad &&
                screenY >= b.bounds.top - hitPad && screenY <= b.bounds.bottom + hitPad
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

                // Protect taps on Ouvir/Copiar/X from small finger jitter inside peekBarRect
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
                    peekingBubbleId = null
                    lastTapBubbleId = null
                    onDismissRequested()
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                val startedOnPeekBar = downInsidePeekBar
                downInsidePeekBar = false

                if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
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
                if (dist > allowedTapSlop) return true

                // Handle taps while a bubble is in peek mode (Ideia 7 toolbar)
                val peeking = findPeekingBubble()
                if (peeking != null) {
                    computePeekToolbarRects(peeking)
                    when {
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
                            // Tapping outside toolbar closes peek mode cleanly
                            peekingBubbleId = null
                            invalidate()
                        }
                    }
                    return true
                }

                val tapped = findBubbleAt(touchX, touchY)
                if (tapped == null) {
                    lastTapBubbleId = null
                    onDismissRequested()
                } else {
                    // Ideia 6: Detect double-tap within 300ms inside the same bubble
                    val now = SystemClock.uptimeMillis()
                    if (lastTapBubbleId == tapped.id && (now - lastTapTimeMs) <= DOUBLE_TAP_WINDOW_MS) {
                        lastTapBubbleId = null
                        lastTapTimeMs = 0L
                        onDoubleTapBubble(tapped)
                    } else {
                        lastTapBubbleId = tapped.id
                        lastTapTimeMs = now
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        private const val LONG_PRESS_PEEK_MS = 320L
        private const val DOUBLE_TAP_WINDOW_MS = 300L
        private const val LABEL_SPEAK = "🔊 Ouvir"
        private const val LABEL_COPY = "📋 Copiar"
        private const val LABEL_CLOSE = "✕"
    }
}
