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

/**
 * Compact edge-docked floating side button ("botão do lado").
 * - Single tap: Translate current screen (or instantly restore from dHash cache if screen didn't change)
 * - Drag up/down: Move along screen edge to stay out of the way of comic panels
 * - Long press: Toggle quick mode (Auto / Mangá / HQ) or dismiss
 */
@SuppressLint("ViewConstructor")
class SideFloatingButton(
    context: Context,
    private val onTapTranslate: () -> Unit,
    private val onLongPressMenu: () -> Unit,
    private val onDragged: (deltaX: Int, deltaY: Int) -> Unit,
    private val onDragFinished: () -> Unit
) : View(context) {

    var isBusy: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var isMaskVisible: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var initialRawX = 0f
    private var initialRawY = 0f
    private var lastRawX = 0f
    private var lastRawY = 0f
    private var isDragging = false
    private var longPressTriggered = false

    private val longPressRunnable = Runnable {
        if (!isDragging) {
            longPressTriggered = true
            onLongPressMenu()
        }
    }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val rect = RectF(4f, 4f, width - 4f, height - 4f)
        val radius = width / 2f

        bgPaint.color = when {
            isBusy -> Color.argb(235, 255, 160, 0)
            isMaskVisible -> Color.argb(235, 46, 184, 114)
            else -> Color.argb(215, 108, 99, 255)
        }
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        canvas.drawRoundRect(rect, radius, radius, strokePaint)

        val label = when {
            isBusy -> "..."
            isMaskVisible -> "✕"
            else -> "HQ"
        }
        textPaint.textSize = width * 0.34f
        val baseline = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(label, width / 2f, baseline, textPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                initialRawX = event.rawX
                initialRawY = event.rawY
                lastRawX = event.rawX
                lastRawY = event.rawY
                isDragging = false
                longPressTriggered = false
                postDelayed(longPressRunnable, 550L)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val totalDx = abs(event.rawX - initialRawX)
                val totalDy = abs(event.rawY - initialRawY)
                if (!isDragging && (totalDx > touchSlop || totalDy > touchSlop)) {
                    isDragging = true
                    removeCallbacks(longPressRunnable)
                }
                if (isDragging) {
                    val dx = (event.rawX - lastRawX).toInt()
                    val dy = (event.rawY - lastRawY).toInt()
                    lastRawX = event.rawX
                    lastRawY = event.rawY
                    onDragged(dx, dy)
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                if (isDragging) {
                    onDragFinished()
                } else if (!longPressTriggered) {
                    onTapTranslate()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
