package com.hqtranslate.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.util.TypedValue
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import com.hqtranslate.app.core.CustomWorkArea
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight full-screen Canvas overlay allowing the user to interactively drag or draw
 * their exact comic reading work area directly over any reader app (zero Compose overhead).
 *
 * Interactions:
 * - Drag any of the 4 circular corner handles (26dp touch radius) to resize
 * - Drag inside the selection rectangle to reposition it
 * - Drag outside the rectangle to draw a brand-new work area
 * - Tap bottom pill buttons: Confirmar, Tela inteira, or Cancelar
 */
@SuppressLint("ViewConstructor")
class AreaSelectorOverlayView(
    context: Context,
    initialArea: CustomWorkArea? = null,
    private val onAreaConfirmed: (CustomWorkArea) -> Unit,
    private val onResetFullScreen: () -> Unit,
    private val onCancelled: () -> Unit
) : View(context) {

    private enum class DragMode {
        NONE,
        CORNER_TL,
        CORNER_TR,
        CORNER_BL,
        CORNER_BR,
        MOVE_BOX,
        DRAW_NEW,
        BUTTON_CONFIRM,
        BUTTON_RESET,
        BUTTON_CANCEL
    }

    private val density = resources.displayMetrics.density
    private val scaledDensity = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        1f,
        resources.displayMetrics
    )

    private val handleTouchRadius = 26f * density
    private val handleVisualRadius = 10.5f * density
    private val handleInnerRadius = 4f * density
    private val minDrawDragPx = 16f * density

    private val initialNormLeft: Float
    private val initialNormTop: Float
    private val initialNormRight: Float
    private val initialNormBottom: Float

    private val selectionRect = RectF()
    private val preDrawRect = RectF()
    private var selectionInitialized = false

    private val topPillRect = RectF()
    private val sizePillRect = RectF()
    private val confirmBtnRect = RectF()
    private val resetBtnRect = RectF()
    private val cancelBtnRect = RectF()

    private var topSafeInset = 34f * density
    private var bottomSafeInset = 24f * density

    private var dragMode = DragMode.NONE
    private var downX = 0f
    private var downY = 0f
    private var lastMoveX = 0f
    private var lastMoveY = 0f
    private var drawMovedBeyondSlop = false

    // Pre-allocated Paints (zero per-frame allocations in onDraw)
    private val boldTypeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)

    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(155, 8, 10, 18)
        style = Paint.Style.FILL
    }

    private val outerGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(125, 108, 99, 255) // glowing violet aura
        style = Paint.Style.STROKE
        strokeWidth = 6f * density
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 211, 238) // crisp cyan highlight
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }

    private val guideLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(72, 165, 180, 252)
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    private val handleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(18, 22, 38)
        style = Paint.Style.FILL
    }

    private val handleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 211, 238)
        style = Paint.Style.STROKE
        strokeWidth = 2.6f * density
    }

    private val handleActiveRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(167, 139, 250)
        style = Paint.Style.STROKE
        strokeWidth = 3.2f * density
    }

    private val handleCenterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val instructionBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(232, 18, 20, 34)
        style = Paint.Style.FILL
    }

    private val instructionStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(195, 108, 99, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
    }

    private val instructionTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 13.5f * scaledDensity
        typeface = boldTypeface
    }

    private val sizeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(165, 243, 252)
        textAlign = Paint.Align.CENTER
        textSize = 11.5f * scaledDensity
        typeface = boldTypeface
    }

    private val confirmBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(108, 99, 255)
        style = Paint.Style.FILL
    }

    private val confirmPressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(88, 78, 230)
        style = Paint.Style.FILL
    }

    private val resetBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(236, 26, 34, 54)
        style = Paint.Style.FILL
    }

    private val resetPressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 38, 50, 78)
        style = Paint.Style.FILL
    }

    private val cancelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(236, 38, 28, 44)
        style = Paint.Style.FILL
    }

    private val cancelPressedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(245, 58, 36, 56)
        style = Paint.Style.FILL
    }

    private val btnStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(135, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }

    private val btnTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 13f * scaledDensity
        typeface = boldTypeface
    }

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        val valid = initialArea?.takeIf { it.isValid }
        if (valid != null) {
            initialNormLeft = valid.left
            initialNormTop = valid.top
            initialNormRight = valid.right
            initialNormBottom = valid.bottom
        } else {
            initialNormLeft = DEFAULT_INSET_FRAC
            initialNormTop = DEFAULT_INSET_FRAC
            initialNormRight = 1f - DEFAULT_INSET_FRAC
            initialNormBottom = 1f - DEFAULT_INSET_FRAC
        }
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            topSafeInset = max(bars.top.toFloat(), 24f * density)
            bottomSafeInset = max(bars.bottom.toFloat(), 20f * density)
        } else {
            @Suppress("DEPRECATION")
            topSafeInset = max(insets.systemWindowInsetTop.toFloat(), 24f * density)
            @Suppress("DEPRECATION")
            bottomSafeInset = max(insets.systemWindowInsetBottom.toFloat(), 20f * density)
        }
        updateUiChromeRects(width.toFloat(), height.toFloat())
        invalidate()
        return super.onApplyWindowInsets(insets)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        if (!selectionInitialized) {
            selectionRect.set(
                initialNormLeft * wf,
                initialNormTop * hf,
                initialNormRight * wf,
                initialNormBottom * hf
            )
            enforceValidRect(selectionRect, wf, hf)
            selectionInitialized = true
        } else if (oldw > 0 && oldh > 0) {
            val scaleX = wf / oldw.toFloat()
            val scaleY = hf / oldh.toFloat()
            selectionRect.set(
                selectionRect.left * scaleX,
                selectionRect.top * scaleY,
                selectionRect.right * scaleX,
                selectionRect.bottom * scaleY
            )
            enforceValidRect(selectionRect, wf, hf)
        }
        updateUiChromeRects(wf, hf)
    }

    private fun updateUiChromeRects(wf: Float, hf: Float) {
        if (wf <= 0f || hf <= 0f) return

        // Top instruction pill
        val topMargin = topSafeInset + 12f * density
        val maxPillW = (wf - 24f * density).coerceAtLeast(120f * density)
        val measuredTextW = instructionTextPaint.measureText(INSTRUCTION_TEXT)
        val pillW = min(maxPillW, measuredTextW + 28f * density)
        val pillH = 36f * density
        val pillLeft = (wf - pillW) / 2f
        topPillRect.set(pillLeft, topMargin, pillLeft + pillW, topMargin + pillH)

        // Bottom 3 touchable pill buttons: Confirmar | Tela inteira | Cancelar
        val sidePad = 12f * density
        val gap = 8f * density
        val btnH = 44f * density
        val btnBottom = hf - bottomSafeInset - 14f * density
        val btnTop = btnBottom - btnH
        val availW = (wf - sidePad * 2f - gap * 2f).coerceAtLeast(180f * density)

        val confirmW = availW * 0.35f
        val resetW = availW * 0.35f
        val cancelW = availW - confirmW - resetW

        var x = sidePad
        confirmBtnRect.set(x, btnTop, x + confirmW, btnBottom)
        x += confirmW + gap
        resetBtnRect.set(x, btnTop, x + resetW, btnBottom)
        x += resetW + gap
        cancelBtnRect.set(x, btnTop, x + cancelW, btnBottom)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
            onCancelled()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val wf = width.toFloat()
        val hf = height.toFloat()
        if (wf <= 0f || hf <= 0f) return

        // 1) Dark semi-transparent scrim strictly OUTSIDE selectionRect (crystal clear inside!)
        canvas.drawRect(0f, 0f, wf, selectionRect.top, scrimPaint)
        canvas.drawRect(0f, selectionRect.bottom, wf, hf, scrimPaint)
        canvas.drawRect(0f, selectionRect.top, selectionRect.left, selectionRect.bottom, scrimPaint)
        canvas.drawRect(selectionRect.right, selectionRect.top, wf, selectionRect.bottom, scrimPaint)

        // 2) Subtle rule-of-thirds guides inside selection while actively dragging
        if (dragMode == DragMode.CORNER_TL ||
            dragMode == DragMode.CORNER_TR ||
            dragMode == DragMode.CORNER_BL ||
            dragMode == DragMode.CORNER_BR ||
            dragMode == DragMode.MOVE_BOX ||
            dragMode == DragMode.DRAW_NEW
        ) {
            val thirdW = selectionRect.width() / 3f
            val thirdH = selectionRect.height() / 3f
            canvas.drawLine(
                selectionRect.left + thirdW, selectionRect.top,
                selectionRect.left + thirdW, selectionRect.bottom,
                guideLinePaint
            )
            canvas.drawLine(
                selectionRect.left + thirdW * 2f, selectionRect.top,
                selectionRect.left + thirdW * 2f, selectionRect.bottom,
                guideLinePaint
            )
            canvas.drawLine(
                selectionRect.left, selectionRect.top + thirdH,
                selectionRect.right, selectionRect.top + thirdH,
                guideLinePaint
            )
            canvas.drawLine(
                selectionRect.left, selectionRect.top + thirdH * 2f,
                selectionRect.right, selectionRect.top + thirdH * 2f,
                guideLinePaint
            )
        }

        // 3) Glowing violet outer border + crisp cyan inner border
        canvas.drawRect(selectionRect, outerGlowPaint)
        canvas.drawRect(selectionRect, borderPaint)

        // 4) 4 circular corner handles
        drawCornerHandle(canvas, selectionRect.left, selectionRect.top, dragMode == DragMode.CORNER_TL)
        drawCornerHandle(canvas, selectionRect.right, selectionRect.top, dragMode == DragMode.CORNER_TR)
        drawCornerHandle(canvas, selectionRect.left, selectionRect.bottom, dragMode == DragMode.CORNER_BL)
        drawCornerHandle(canvas, selectionRect.right, selectionRect.bottom, dragMode == DragMode.CORNER_BR)

        // 5) Top instruction pill + live area dimensions badge
        val topRadius = topPillRect.height() / 2f
        canvas.drawRoundRect(topPillRect, topRadius, topRadius, instructionBgPaint)
        canvas.drawRoundRect(topPillRect, topRadius, topRadius, instructionStrokePaint)
        drawCenteredText(canvas, INSTRUCTION_TEXT, topPillRect, instructionTextPaint)

        val pctW = ((selectionRect.width() / wf) * 100f).toInt().coerceIn(1, 100)
        val pctH = ((selectionRect.height() / hf) * 100f).toInt().coerceIn(1, 100)
        val dimText = "Área: $pctW% × $pctH%"
        val dimW = sizeTextPaint.measureText(dimText) + 20f * density
        val dimH = 24f * density
        val dimTop = topPillRect.bottom + 6f * density
        sizePillRect.set(
            (wf - dimW) / 2f,
            dimTop,
            (wf + dimW) / 2f,
            dimTop + dimH
        )
        canvas.drawRoundRect(sizePillRect, dimH / 2f, dimH / 2f, instructionBgPaint)
        drawCenteredText(canvas, dimText, sizePillRect, sizeTextPaint)

        // 6) Bottom 3 touchable pill buttons
        drawPillButton(
            canvas = canvas,
            rect = confirmBtnRect,
            label = "✓ Confirmar",
            bgPaint = if (dragMode == DragMode.BUTTON_CONFIRM) confirmPressedPaint else confirmBgPaint
        )
        drawPillButton(
            canvas = canvas,
            rect = resetBtnRect,
            label = "↺ Tela inteira",
            bgPaint = if (dragMode == DragMode.BUTTON_RESET) resetPressedPaint else resetBgPaint
        )
        drawPillButton(
            canvas = canvas,
            rect = cancelBtnRect,
            label = "✕ Cancelar",
            bgPaint = if (dragMode == DragMode.BUTTON_CANCEL) cancelPressedPaint else cancelBgPaint
        )
    }

    private fun drawCornerHandle(canvas: Canvas, cx: Float, cy: Float, active: Boolean) {
        val r = if (active) handleVisualRadius * 1.18f else handleVisualRadius
        canvas.drawCircle(cx, cy, r, handleFillPaint)
        canvas.drawCircle(cx, cy, r, if (active) handleActiveRingPaint else handleRingPaint)
        canvas.drawCircle(cx, cy, handleInnerRadius, handleCenterPaint)
    }

    private fun drawPillButton(canvas: Canvas, rect: RectF, label: String, bgPaint: Paint) {
        val radius = rect.height() / 2f
        canvas.drawRoundRect(rect, radius, radius, bgPaint)
        canvas.drawRoundRect(rect, radius, radius, btnStrokePaint)
        drawCenteredText(canvas, label, rect, btnTextPaint)
    }

    private fun drawCenteredText(canvas: Canvas, text: String, rect: RectF, paint: Paint) {
        val origSize = paint.textSize
        val maxTextW = (rect.width() - 14f * density).coerceAtLeast(24f * density)
        val measured = paint.measureText(text)
        if (measured > maxTextW && measured > 0f) {
            paint.textSize = (origSize * (maxTextW / measured)).coerceAtLeast(9.5f * scaledDensity)
        }
        val baseline = rect.centerY() - (paint.descent() + paint.ascent()) / 2f
        canvas.drawText(text, rect.centerX(), baseline, paint)
        paint.textSize = origSize
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val wf = width.toFloat()
        val hf = height.toFloat()
        if (wf <= 0f || hf <= 0f) return false

        val x = event.x.coerceIn(0f, wf)
        val y = event.y.coerceIn(0f, hf)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                lastMoveX = x
                lastMoveY = y
                drawMovedBeyondSlop = false

                dragMode = when {
                    confirmBtnRect.contains(x, y) -> DragMode.BUTTON_CONFIRM
                    resetBtnRect.contains(x, y) -> DragMode.BUTTON_RESET
                    cancelBtnRect.contains(x, y) -> DragMode.BUTTON_CANCEL
                    else -> hitTestCorner(x, y) ?: if (selectionRect.contains(x, y)) {
                        DragMode.MOVE_BOX
                    } else {
                        preDrawRect.set(selectionRect)
                        DragMode.DRAW_NEW
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val minW = wf * MIN_WIDTH_FRAC
                val minH = hf * MIN_HEIGHT_FRAC
                when (dragMode) {
                    DragMode.CORNER_TL -> {
                        selectionRect.left = x.coerceIn(0f, selectionRect.right - minW)
                        selectionRect.top = y.coerceIn(0f, selectionRect.bottom - minH)
                    }
                    DragMode.CORNER_TR -> {
                        selectionRect.right = x.coerceIn(selectionRect.left + minW, wf)
                        selectionRect.top = y.coerceIn(0f, selectionRect.bottom - minH)
                    }
                    DragMode.CORNER_BL -> {
                        selectionRect.left = x.coerceIn(0f, selectionRect.right - minW)
                        selectionRect.bottom = y.coerceIn(selectionRect.top + minH, hf)
                    }
                    DragMode.CORNER_BR -> {
                        selectionRect.right = x.coerceIn(selectionRect.left + minW, wf)
                        selectionRect.bottom = y.coerceIn(selectionRect.top + minH, hf)
                    }
                    DragMode.MOVE_BOX -> {
                        val dx = x - lastMoveX
                        val dy = y - lastMoveY
                        val boxW = selectionRect.width()
                        val boxH = selectionRect.height()
                        val newLeft = (selectionRect.left + dx).coerceIn(0f, (wf - boxW).coerceAtLeast(0f))
                        val newTop = (selectionRect.top + dy).coerceIn(0f, (hf - boxH).coerceAtLeast(0f))
                        selectionRect.set(newLeft, newTop, newLeft + boxW, newTop + boxH)
                    }
                    DragMode.DRAW_NEW -> {
                        if (!drawMovedBeyondSlop && hypot((x - downX).toDouble(), (y - downY).toDouble()) >= minDrawDragPx) {
                            drawMovedBeyondSlop = true
                        }
                        if (drawMovedBeyondSlop) {
                            selectionRect.set(
                                min(downX, x),
                                min(downY, y),
                                max(downX, x),
                                max(downY, y)
                            )
                        }
                    }
                    DragMode.BUTTON_CONFIRM,
                    DragMode.BUTTON_RESET,
                    DragMode.BUTTON_CANCEL,
                    DragMode.NONE -> Unit
                }
                lastMoveX = x
                lastMoveY = y
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP -> {
                val finishedMode = dragMode
                dragMode = DragMode.NONE

                when (finishedMode) {
                    DragMode.BUTTON_CONFIRM -> {
                        if (confirmBtnRect.contains(x, y)) {
                            enforceValidRect(selectionRect, wf, hf)
                            onAreaConfirmed(buildCurrentCustomWorkArea(wf, hf))
                        }
                    }
                    DragMode.BUTTON_RESET -> {
                        if (resetBtnRect.contains(x, y)) {
                            onResetFullScreen()
                        }
                    }
                    DragMode.BUTTON_CANCEL -> {
                        if (cancelBtnRect.contains(x, y)) {
                            onCancelled()
                        }
                    }
                    DragMode.DRAW_NEW -> {
                        if (!drawMovedBeyondSlop ||
                            abs(selectionRect.width()) < minDrawDragPx ||
                            abs(selectionRect.height()) < minDrawDragPx
                        ) {
                            selectionRect.set(preDrawRect)
                        } else {
                            enforceValidRect(selectionRect, wf, hf)
                        }
                    }
                    else -> {
                        enforceValidRect(selectionRect, wf, hf)
                    }
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (dragMode == DragMode.DRAW_NEW) {
                    selectionRect.set(preDrawRect)
                }
                dragMode = DragMode.NONE
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun hitTestCorner(x: Float, y: Float): DragMode? {
        val candidates = arrayOf(
            DragMode.CORNER_TL to hypot((x - selectionRect.left).toDouble(), (y - selectionRect.top).toDouble()),
            DragMode.CORNER_TR to hypot((x - selectionRect.right).toDouble(), (y - selectionRect.top).toDouble()),
            DragMode.CORNER_BL to hypot((x - selectionRect.left).toDouble(), (y - selectionRect.bottom).toDouble()),
            DragMode.CORNER_BR to hypot((x - selectionRect.right).toDouble(), (y - selectionRect.bottom).toDouble())
        )
        var bestMode: DragMode? = null
        var bestDist = handleTouchRadius.toDouble()
        for ((mode, dist) in candidates) {
            if (dist <= bestDist) {
                bestDist = dist
                bestMode = mode
            }
        }
        return bestMode
    }

    private fun enforceValidRect(rect: RectF, wf: Float, hf: Float) {
        val minW = wf * MIN_WIDTH_FRAC
        val minH = hf * MIN_HEIGHT_FRAC
        var l = min(rect.left, rect.right).coerceIn(0f, wf)
        var r = max(rect.left, rect.right).coerceIn(0f, wf)
        var t = min(rect.top, rect.bottom).coerceIn(0f, hf)
        var b = max(rect.top, rect.bottom).coerceIn(0f, hf)

        if (r - l < minW) {
            val cx = ((l + r) * 0.5f).coerceIn(minW * 0.5f, wf - minW * 0.5f)
            l = (cx - minW * 0.5f).coerceIn(0f, wf - minW)
            r = (l + minW).coerceAtMost(wf)
        }
        if (b - t < minH) {
            val cy = ((t + b) * 0.5f).coerceIn(minH * 0.5f, hf - minH * 0.5f)
            t = (cy - minH * 0.5f).coerceIn(0f, hf - minH)
            b = (t + minH).coerceAtMost(hf)
        }
        rect.set(l, t, r, b)
    }

    private fun buildCurrentCustomWorkArea(wf: Float, hf: Float): CustomWorkArea {
        val left = (selectionRect.left / wf).coerceIn(0f, 1f - MIN_WIDTH_FRAC)
        val top = (selectionRect.top / hf).coerceIn(0f, 1f - MIN_HEIGHT_FRAC)
        val right = (selectionRect.right / wf).coerceIn((left + MIN_WIDTH_FRAC).coerceAtMost(1f), 1f)
        val bottom = (selectionRect.bottom / hf).coerceIn((top + MIN_HEIGHT_FRAC).coerceAtMost(1f), 1f)
        return CustomWorkArea(
            left = left,
            top = top,
            right = right,
            bottom = bottom
        )
    }

    companion object {
        private const val INSTRUCTION_TEXT = "Arraste os cantos para definir a área da HQ"
        private const val DEFAULT_INSET_FRAC = 0.04f
        private const val MIN_WIDTH_FRAC = 0.14f
        private const val MIN_HEIGHT_FRAC = 0.12f
    }
}
