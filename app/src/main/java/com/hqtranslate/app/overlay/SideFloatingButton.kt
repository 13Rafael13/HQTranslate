package com.hqtranslate.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Pure JVM-testable horizontal quick-shake detector.
 * Tracks horizontal travel direction and counts rapid direction reversals
 * of at least reversalThresholdPx within windowMs.
 */
internal class ShakeGestureTracker(
    private val reversalThresholdPx: Float,
    private val windowMs: Long = 650L,
    private val requiredReversals: Int = 3
) {
    private var hasStart = false
    private var anchorX = 0f
    private var extremeX = 0f
    private var direction = 0 // -1 = left, 0 = none yet, +1 = right
    private val reversalTimestamps = ArrayDeque<Long>()

    fun reset() {
        hasStart = false
        anchorX = 0f
        extremeX = 0f
        direction = 0
        reversalTimestamps.clear()
    }

    fun onSample(rawX: Float, timeMs: Long): Boolean {
        val threshold = reversalThresholdPx.coerceAtLeast(1f)
        if (!hasStart) {
            hasStart = true
            anchorX = rawX
            extremeX = rawX
            direction = 0
            return false
        }

        pruneExpired(timeMs)

        when (direction) {
            0 -> {
                val delta = rawX - anchorX
                if (delta >= threshold) {
                    direction = 1
                    extremeX = rawX
                } else if (delta <= -threshold) {
                    direction = -1
                    extremeX = rawX
                }
            }
            1 -> {
                if (rawX > extremeX) {
                    extremeX = rawX
                } else if (extremeX - rawX >= threshold) {
                    direction = -1
                    extremeX = rawX
                    return recordReversal(timeMs)
                }
            }
            -1 -> {
                if (rawX < extremeX) {
                    extremeX = rawX
                } else if (rawX - extremeX >= threshold) {
                    direction = 1
                    extremeX = rawX
                    return recordReversal(timeMs)
                }
            }
        }
        return false
    }

    private fun recordReversal(timeMs: Long): Boolean {
        reversalTimestamps.addLast(timeMs)
        pruneExpired(timeMs)
        return reversalTimestamps.size >= requiredReversals
    }

    private fun pruneExpired(nowMs: Long) {
        while (reversalTimestamps.isNotEmpty() && (nowMs - reversalTimestamps.first()) > windowMs) {
            reversalTimestamps.removeFirst()
        }
    }
}

/**
 * Compact edge-docked floating side button ("botão do lado").
 * - Single tap: Translate current screen, cancel an in-progress scan, or toggle the overlay mask
 * - Drag along edge: Move up/down to stay out of the way of comic panels
 * - Drag into screen interior (Ideia 2 - Lupa/Alvo): Turns into a crosshair target and releasing
 *   translates ONLY the bubble underneath the button, then snaps back to the nearest edge
 * - Quick horizontal shake: Opens floating Quick Settings & Work Area Selector overlay
 * - Idle fade & tuck (Ideia 1): Smoothly fades to semi-transparent and scales down after 3s of inactivity
 * - Long press: Cycle active scan zone (Full / Top Half / Bottom Half / Center)
 */
@SuppressLint("ViewConstructor")
class SideFloatingButton(
    context: Context,
    private val onTapTranslate: () -> Unit,
    private val onLongPressMenu: () -> Unit,
    private val onDragged: (deltaX: Int, deltaY: Int) -> Unit,
    private val onDragFinished: () -> Unit,
    private val onDropTargetLupa: (rawX: Float, rawY: Float) -> Unit = { _, _ -> },
    private val onQuickShakeSettings: () -> Unit = {}
) : View(context) {

    var isBusy: Boolean = false
        set(value) {
            field = value
            if (value) {
                wakeUpAndCancelIdleFade()
            } else {
                scheduleIdleFade()
            }
            invalidate()
        }

    var isMaskVisible: Boolean = false
        set(value) {
            field = value
            if (value) {
                wakeUpAndCancelIdleFade()
            } else {
                scheduleIdleFade()
            }
            invalidate()
        }

    var idleFadeEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                scheduleIdleFade()
            } else {
                wakeUpAndCancelIdleFade()
            }
        }

    var targetLupaEnabled: Boolean = true

    val isCurrentlyDragging: Boolean
        get() = isDragging

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val shakeTracker = ShakeGestureTracker(
        reversalThresholdPx = SHAKE_REVERSAL_DP * density,
        windowMs = SHAKE_WINDOW_MS,
        requiredReversals = SHAKE_REQUIRED_REVERSALS
    )
    private var initialRawX = 0f
    private var initialRawY = 0f
    private var appliedDragX = 0
    private var appliedDragY = 0
    private var isDragging = false
    private var isInTargetZone = false
    private var longPressTriggered = false
    private var shakeTriggered = false

    private val longPressRunnable = Runnable {
        if (!isDragging && !isBusy && !shakeTriggered) {
            longPressTriggered = true
            onLongPressMenu()
        }
    }

    private val idleFadeRunnable = Runnable {
        if (canIdleFade()) {
            animate()
                .alpha(IDLE_ALPHA)
                .scaleX(IDLE_SCALE)
                .scaleY(IDLE_SCALE)
                .setDuration(IDLE_ANIM_MS)
                .start()
        }
    }

    // Pre-allocated drawing objects (zero allocations in onDraw)
    private val drawRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }

    private val targetRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 34, 211, 238) // crisp cyan
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    private fun canIdleFade(): Boolean {
        return idleFadeEnabled && !isBusy && !isDragging && !isMaskVisible
    }

    private fun wakeUpAndCancelIdleFade() {
        removeCallbacks(idleFadeRunnable)
        animate().cancel()
        alpha = 1f
        scaleX = 1f
        scaleY = 1f
    }

    private fun scheduleIdleFade() {
        removeCallbacks(idleFadeRunnable)
        if (canIdleFade()) {
            postDelayed(idleFadeRunnable, IDLE_DELAY_MS)
        } else {
            animate().cancel()
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scheduleIdleFade()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(idleFadeRunnable)
        removeCallbacks(longPressRunnable)
        animate().cancel()
        isDragging = false
        isInTargetZone = false
        shakeTriggered = false
        shakeTracker.reset()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val inset = 2f * density
        drawRect.set(inset, inset, width - inset, height - inset)
        val radius = width / 2f

        if (isInTargetZone && targetLupaEnabled) {
            // Ideia 2: Crisp target/crosshair mode ("◎" in amber/cyan)
            bgPaint.color = Color.argb(228, 12, 26, 44)
            canvas.drawRoundRect(drawRect, radius, radius, bgPaint)
            canvas.drawRoundRect(drawRect, radius, radius, targetRingPaint)

            textPaint.color = Color.rgb(251, 191, 36) // vivid amber
            textPaint.textSize = width * 0.54f
            val baseline = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText("◎", width / 2f, baseline, textPaint)
            return
        }

        bgPaint.color = when {
            isBusy -> Color.argb(235, 255, 160, 0)
            isMaskVisible -> Color.argb(235, 46, 184, 114)
            else -> Color.argb(215, 108, 99, 255)
        }
        canvas.drawRoundRect(drawRect, radius, radius, bgPaint)
        canvas.drawRoundRect(drawRect, radius, radius, strokePaint)

        val label = when {
            isBusy -> "..."
            isMaskVisible -> "✕"
            else -> "HQ"
        }
        textPaint.color = Color.WHITE
        textPaint.textSize = width * 0.34f
        val baseline = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, width / 2f, baseline, textPaint)
    }

    private fun isInteriorTargetZone(rawX: Float): Boolean {
        if (!targetLupaEnabled) return false
        val screenW = resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val edgeMargin = screenW * INTERIOR_MARGIN_FRACTION
        return rawX > edgeMargin && rawX < (screenW - edgeMargin)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                wakeUpAndCancelIdleFade()
                initialRawX = event.rawX
                initialRawY = event.rawY
                appliedDragX = 0
                appliedDragY = 0
                isDragging = false
                isInTargetZone = false
                longPressTriggered = false
                shakeTriggered = false
                shakeTracker.reset()
                shakeTracker.onSample(event.rawX, event.eventTime)
                if (!isBusy) {
                    postDelayed(longPressRunnable, LONG_PRESS_MS)
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (shakeTriggered) return true

                val totalDx = abs(event.rawX - initialRawX)
                val totalDy = abs(event.rawY - initialRawY)
                if (!isDragging && (totalDx > touchSlop || totalDy > touchSlop)) {
                    isDragging = true
                    removeCallbacks(longPressRunnable)
                }
                if (isDragging) {
                    if (shakeTracker.onSample(event.rawX, event.eventTime)) {
                        shakeTriggered = true
                        isDragging = false
                        appliedDragX = 0
                        appliedDragY = 0
                        if (isInTargetZone) {
                            isInTargetZone = false
                            invalidate()
                        }
                        onDragFinished()
                        onQuickShakeSettings()
                        scheduleIdleFade()
                        return true
                    }

                    // Cumulative offset from initialRawX/Y eliminates fractional toInt() drift
                    val cumulativeX = (event.rawX - initialRawX).roundToInt()
                    val cumulativeY = (event.rawY - initialRawY).roundToInt()
                    val dx = cumulativeX - appliedDragX
                    val dy = cumulativeY - appliedDragY
                    if (dx != 0 || dy != 0) {
                        appliedDragX = cumulativeX
                        appliedDragY = cumulativeY
                        onDragged(dx, dy)
                    }

                    val nowInTarget = isInteriorTargetZone(event.rawX)
                    if (nowInTarget != isInTargetZone) {
                        isInTargetZone = nowInTarget
                        invalidate()
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                shakeTracker.reset()

                if (shakeTriggered) {
                    shakeTriggered = false
                    isDragging = false
                    appliedDragX = 0
                    appliedDragY = 0
                    if (isInTargetZone) {
                        isInTargetZone = false
                        invalidate()
                    }
                    scheduleIdleFade()
                    return true
                }

                val wasDragging = isDragging
                val droppedInTarget =
                    wasDragging && isInTargetZone && targetLupaEnabled && event.actionMasked == MotionEvent.ACTION_UP
                val dropX = event.rawX
                val dropY = event.rawY

                isDragging = false
                appliedDragX = 0
                appliedDragY = 0
                if (isInTargetZone) {
                    isInTargetZone = false
                    invalidate()
                }

                when {
                    droppedInTarget -> {
                        onDragFinished()
                        onDropTargetLupa(dropX, dropY)
                    }
                    wasDragging -> {
                        onDragFinished()
                    }
                    !longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP -> {
                        // Tap stays active even while isBusy == true so tapping cancels an active scan
                        onTapTranslate()
                    }
                }
                scheduleIdleFade()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    companion object {
        private const val IDLE_DELAY_MS = 3000L
        private const val IDLE_ANIM_MS = 240L
        private const val IDLE_ALPHA = 0.30f
        private const val IDLE_SCALE = 0.86f
        private const val LONG_PRESS_MS = 550L
        private const val INTERIOR_MARGIN_FRACTION = 0.20f
        private const val SHAKE_REVERSAL_DP = 26f
        private const val SHAKE_WINDOW_MS = 650L
        private const val SHAKE_REQUIRED_REVERSALS = 3
    }
}
