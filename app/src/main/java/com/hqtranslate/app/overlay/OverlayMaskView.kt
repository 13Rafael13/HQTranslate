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
 *   action toolbar with "🔊 Ouvir", "📋 Copiar", and "✕"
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

    private var bubbles: List<TextBubble> = emptyList()
    private var statusBadgeText: String = ""
    private var peekingBubbleId: Int? = null
    private var justEnteredPeek: Boolean = false

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var lastTapBubbleId: Int? = null
    private var lastTapTimeMs: Long = 0L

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
        strokeWidth = 2.5f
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
        textSize = 13f * density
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
        textSize = 30f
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

    // Cached StaticLayouts per bubble id to avoid rebuilding layouts every draw frame
    private val layoutCache = HashMap<Int, StaticLayout>()

    fun updateBubbles(
        newBubbles: List<TextBubble>,
        comicMode: DetectedComicMode,
        scanZone: ScanZone,
        fromCache: Boolean,
        stage2Running: Boolean,
        customBadgeSuffix: String = ""
    ) {
        bubbles = newBubbles
        layoutCache.clear()
        if (peekingBubbleId != null && newBubbles.none { it.id == peekingBubbleId }) {
            peekingBubbleId = null
        }
        val modeLabel = if (comicMode == DetectedComicMode.MANGA_RTL) "Mangá ←" else "HQ →"
        statusBadgeText = buildString {
            append(modeLabel)
            if (scanZone.shortBadge.isNotEmpty()) append(" • ${scanZone.shortBadge}")
            if (customBadgeSuffix.isNotEmpty()) append(" • $customBadgeSuffix")
            if (fromCache) append(" • Cache")
            else if (stage2Running) append(" • Ajustando...")
        }
        invalidate()
    }

    fun clearPeek() {
        if (peekingBubbleId != null) {
            peekingBubbleId = null
            justEnteredPeek = false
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
        if (bubbles.isEmpty()) return

        var activePeekBubble: TextBubble? = null

        for (i in bubbles.indices) {
            val bubble = bubbles[i]
            if (bubble.id == peekingBubbleId) {
                activePeekBubble = bubble
                // Draw subtle glowing outline while peeking at the original lettering
                bubbleRect.set(bubble.bounds)
                bubbleRect.inset(-6f, -4f)
                canvas.drawRoundRect(bubbleRect, 14f, 14f, peekOutlinePaint)
                continue
            }

            bubbleRect.set(bubble.bounds)

            if (bubble.isFloatingOnArt) {
                // Ideia 5: Adaptive contrast translucent dark rounded pill over artwork
                bubbleRect.inset(-11f, -8f)
                val pillRadius = 20f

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
                bubbleRect.inset(-8f, -6f)
                val cornerRadius = if (bubble.isNarrationBox) 8f else 18f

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
                canvas.drawCircle(bubbleRect.right - 8f, bubbleRect.top + 8f, 5f, revisedDotPaint)
            }
        }

        // Ideia 7: Draw floating Copy & Listen toolbar anchored to the peeking bubble
        if (activePeekBubble != null) {
            drawPeekToolbar(canvas, activePeekBubble)
        }

        // Compact floating mode/cache badge near top-center
        if (statusBadgeText.isNotBlank()) {
            val textW = badgeTextPaint.measureText(statusBadgeText)
            val cx = width / 2f
            val top = (height * 0.055f).coerceAtLeast(64f)
            pillRect.set(cx - textW / 2f - 24f, top, cx + textW / 2f + 24f, top + 52f)
            canvas.drawRoundRect(pillRect, 26f, 26f, badgeBgPaint)
            canvas.drawText(statusBadgeText, cx - textW / 2f, top + 36f, badgeTextPaint)
        }
    }

    private fun computePeekToolbarRects(bubble: TextBubble) {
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
        val maxLeft = (width - barW - screenMargin).coerceAtLeast(screenMargin)
        val barLeft = (bubble.bounds.exactCenterX() - barW / 2f).coerceIn(screenMargin, maxLeft)

        val anchorGap = 10f * density
        val preferredTop = bubble.bounds.top - anchorGap - barH
        val safeTop = 48f * density
        val barTop = if (preferredTop >= safeTop) {
            preferredTop
        } else {
            val belowTop = bubble.bounds.bottom + anchorGap
            belowTop.coerceAtMost((height - barH - 16f * density).coerceAtLeast(screenMargin))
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
        val availW = (rect.width() - 12f).toInt().coerceAtLeast(24)
        val availH = (rect.height() - 8f).toInt().coerceAtLeast(18)

        val cached = layoutCache[bubble.id]
        val layout = if (cached != null) {
            cached
        } else {
            val text = bubble.displayText
            val tp = TextPaint(textPaint).apply {
                this.color = color
                typeface = if (isNarration) italicTypeface else boldTypeface
            }

            var size = (availH * 0.42f).coerceIn(18f, 44f)
            var built: StaticLayout
            while (true) {
                tp.textSize = size
                built = StaticLayout.Builder
                    .obtain(text, 0, text.length, tp, availW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 0.96f)
                    .setIncludePad(false)
                    .build()
                if (built.height <= availH || size <= 15f) break
                size -= 2f
            }
            layoutCache[bubble.id] = built
            built
        }

        canvas.save()
        val dx = rect.left + (rect.width() - availW) / 2f
        val dy = rect.top + ((rect.height() - layout.height) / 2f).coerceAtLeast(4f)
        canvas.translate(dx, dy)
        layout.draw(canvas)
        canvas.restore()
    }

    private fun findBubbleAt(x: Float, y: Float): TextBubble? {
        return bubbles.firstOrNull { b ->
            x >= b.bounds.left - 12 && x <= b.bounds.right + 12 &&
                y >= b.bounds.top - 12 && y <= b.bounds.bottom + 12
        }
    }

    private fun findPeekingBubble(): TextBubble? {
        val id = peekingBubbleId ?: return null
        return bubbles.firstOrNull { it.id == id }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                justEnteredPeek = false
                if (peekingBubbleId == null) {
                    postDelayed(longPressRunnable, LONG_PRESS_PEEK_MS)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (!justEnteredPeek && (dy > touchSlop || dx > touchSlop)) {
                    // User scrolled/moved up or down -> immediately clear translation overlay!
                    removeCallbacks(longPressRunnable)
                    peekingBubbleId = null
                    lastTapBubbleId = null
                    onDismissRequested()
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    justEnteredPeek = false
                    return true
                }

                // If we just triggered long-press peek on this gesture, keep peek & toolbar visible!
                if (justEnteredPeek) {
                    justEnteredPeek = false
                    return true
                }

                val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                if (dist > touchSlop) return true

                // Handle taps while a bubble is in peek mode (Ideia 7 toolbar)
                val peeking = findPeekingBubble()
                if (peeking != null) {
                    computePeekToolbarRects(peeking)
                    val tapX = event.x
                    val tapY = event.y
                    when {
                        speakBtnRect.contains(tapX, tapY) -> {
                            onSpeakOriginal(peeking)
                        }
                        copyBtnRect.contains(tapX, tapY) -> {
                            onCopyOriginal(peeking)
                            peekingBubbleId = null
                            invalidate()
                        }
                        closeBtnRect.contains(tapX, tapY) -> {
                            peekingBubbleId = null
                            invalidate()
                        }
                        else -> {
                            // Tapping outside toolbar closes peek mode cleanly
                            peekingBubbleId = null
                            invalidate()
                        }
                    }
                    return true
                }

                val tapped = findBubbleAt(event.x, event.y)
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
