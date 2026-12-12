package com.hqtranslate.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.TextBubble
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Full-screen transparent overlay that draws translated speech bubbles directly over the original text.
 *
 * Interactions designed for effortless comic reading:
 * - Drag/scroll up or down anywhere -> immediately dismisses the overlay ("mexer para cima/baixo tira a tradução")
 * - Tap outside any bubble -> dismisses the overlay
 * - Long-press on a bubble -> temporarily makes that bubble transparent to peek at the original English text
 */
@SuppressLint("ViewConstructor")
class OverlayMaskView(
    context: Context,
    private val onDismissRequested: () -> Unit
) : View(context) {

    private var bubbles: List<TextBubble> = emptyList()
    private var statusBadgeText: String = ""
    private var peekingBubbleId: Int? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var isLongPressing = false

    private val longPressRunnable = Runnable {
        val hit = findBubbleAt(downX, downY)
        if (hit != null) {
            isLongPressing = true
            peekingBubbleId = hit.id
            invalidate()
        }
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }

    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 20, 24, 40)
        style = Paint.Style.FILL
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 30f
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private val revisedDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(108, 99, 255)
        style = Paint.Style.FILL
    }

    fun updateBubbles(
        newBubbles: List<TextBubble>,
        comicMode: DetectedComicMode,
        fromCache: Boolean,
        stage2Running: Boolean
    ) {
        bubbles = newBubbles
        val modeLabel = if (comicMode == DetectedComicMode.MANGA_RTL) "Mangá ←" else "HQ →"
        statusBadgeText = buildString {
            append(modeLabel)
            if (fromCache) append(" • Cache")
            else if (stage2Running) append(" • Ajustando IA...")
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (bubbles.isEmpty()) return

        for (bubble in bubbles) {
            if (bubble.id == peekingBubbleId) {
                // Draw only a dashed/subtle outline while peeking at the original English text
                borderPaint.color = Color.argb(180, 108, 99, 255)
                val r = RectF(bubble.bounds)
                r.inset(-6f, -4f)
                canvas.drawRoundRect(r, 14f, 14f, borderPaint)
                continue
            }

            val rect = RectF(bubble.bounds)
            // Slight padding to cleanly cover original lettering
            rect.inset(-8f, -6f)
            val cornerRadius = if (bubble.isNarrationBox) 8f else 18f

            fillPaint.color = bubble.backgroundColor
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)

            borderPaint.color = Color.argb(55, Color.red(bubble.textColor), Color.green(bubble.textColor), Color.blue(bubble.textColor))
            canvas.drawRoundRect(rect, cornerRadius, cornerRadius, borderPaint)

            // Draw auto-sized centered comic text
            drawFittedText(canvas, bubble.displayText, rect, bubble.textColor, bubble.isNarrationBox)

            // Subtle violet dot on top-right corner if Stage 2 Mini-LLM refined this bubble
            if (bubble.isRevisedByLlm) {
                canvas.drawCircle(rect.right - 8f, rect.top + 8f, 5f, revisedDotPaint)
            }
        }

        // Compact floating mode/cache badge near top-center
        if (statusBadgeText.isNotBlank()) {
            val textW = badgeTextPaint.measureText(statusBadgeText)
            val cx = width / 2f
            val top = (height * 0.055f).coerceAtLeast(64f)
            val pill = RectF(cx - textW / 2f - 24f, top, cx + textW / 2f + 24f, top + 52f)
            canvas.drawRoundRect(pill, 26f, 26f, badgeBgPaint)
            canvas.drawText(statusBadgeText, cx - textW / 2f, top + 36f, badgeTextPaint)
        }
    }

    private fun drawFittedText(
        canvas: Canvas,
        text: String,
        rect: RectF,
        color: Int,
        isNarration: Boolean
    ) {
        val availW = (rect.width() - 12f).toInt().coerceAtLeast(24)
        val availH = (rect.height() - 8f).toInt().coerceAtLeast(18)

        textPaint.color = color
        textPaint.typeface = if (isNarration) {
            Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
        } else {
            Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }

        // Binary-like step down from generous comic size until text fits inside bubble bounds
        var size = (availH * 0.42f).coerceIn(18f, 44f)
        var layout: StaticLayout
        while (true) {
            textPaint.textSize = size
            layout = StaticLayout.Builder
                .obtain(text, 0, text.length, textPaint, availW)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 0.96f)
                .setIncludePad(false)
                .build()
            if (layout.height <= availH || size <= 15f) break
            size -= 2f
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

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                isLongPressing = false
                peekingBubbleId = null
                postDelayed(longPressRunnable, 320L)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (!isLongPressing && (dy > touchSlop || dx > touchSlop)) {
                    // User scrolled/moved up or down -> immediately clear translation overlay!
                    removeCallbacks(longPressRunnable)
                    onDismissRequested()
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                if (isLongPressing) {
                    // Release peek -> restore translated bubble
                    isLongPressing = false
                    peekingBubbleId = null
                    invalidate()
                    return true
                }
                val dist = hypot((event.x - downX).toDouble(), (event.y - downY).toDouble())
                if (dist <= touchSlop) {
                    // Tap outside bubbles dismisses cleanly
                    if (findBubbleAt(event.x, event.y) == null) {
                        onDismissRequested()
                    }
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
