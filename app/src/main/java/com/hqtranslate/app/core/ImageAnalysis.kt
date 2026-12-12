package com.hqtranslate.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-logic utilities for:
 * 1) Perceptual hash (dHash 64-bit) to instantly reuse cached translations when the screen didn't change
 * 2) Color vs. B&W detection to automatically choose Mangá (RTL) vs. HQ/Webtoon (LTR)
 * 3) Coarse-to-fine grid scanner ("quadradinhos") to locate high-contrast text regions on weak phones
 * 4) Speech bubble reading-order sorting (RTL for Mangá, LTR for HQ)
 * 5) Bubble background/ink color sampling so the overlay mask blends naturally
 */
object ImageAnalysis {

    /**
     * Computes a 64-bit difference hash (dHash) over a 9x8 grayscale grid.
     * Fast (~1-2ms on 4GB RAM phones) and resilient to tiny status-bar clock/battery changes
     * because we ignore the top 6% (status bar) and bottom 4% (nav bar).
     */
    fun computeScreenDHash(bitmap: Bitmap): Long {
        val cropTop = (bitmap.height * 0.06f).toInt().coerceIn(0, bitmap.height - 1)
        val cropBottom = (bitmap.height * 0.96f).toInt().coerceIn(cropTop + 1, bitmap.height)
        val cropHeight = (cropBottom - cropTop).coerceAtLeast(8)

        val luma = IntArray(9 * 8)
        for (y in 0 until 8) {
            val srcY = cropTop + (y * cropHeight) / 8
            for (x in 0 until 9) {
                val srcX = (x * bitmap.width) / 9
                val pixel = bitmap.getPixel(
                    srcX.coerceIn(0, bitmap.width - 1),
                    srcY.coerceIn(0, bitmap.height - 1)
                )
                luma[y * 9 + x] = luminance(pixel)
            }
        }
        return computeDHashFromGrid(luma)
    }

    internal fun computeDHashFromGrid(luma9x8: IntArray): Long {
        require(luma9x8.size == 72) { "Expected 9x8 luma grid" }
        var hash = 0L
        var bitIndex = 0
        for (y in 0 until 8) {
            val rowOffset = y * 9
            for (x in 0 until 8) {
                if (luma9x8[rowOffset + x] > luma9x8[rowOffset + x + 1]) {
                    hash = hash or (1L shl bitIndex)
                }
                bitIndex++
            }
        }
        return hash
    }

    fun hammingDistance(hashA: Long, hashB: Long): Int {
        return java.lang.Long.bitCount(hashA xor hashB)
    }

    fun areScreensSame(hashA: Long, hashB: Long, maxDistance: Int = 5): Boolean {
        return hammingDistance(hashA, hashB) <= maxDistance
    }

    /**
     * Samples a 24x24 grid across the comic viewport and measures how many pixels are genuinely colored.
     * - Low colored pixel ratio (< 8%) -> Black & White Mangá -> Right-to-Left reading order
     * - Higher colored pixel ratio -> Colored Western HQ / Manhwa -> Left-to-Right reading order
     */
    fun detectComicMode(bitmap: Bitmap, preference: ReadingModePreference): DetectedComicMode {
        return when (preference) {
            ReadingModePreference.MANGA_RTL -> DetectedComicMode.MANGA_RTL
            ReadingModePreference.WESTERN_LTR -> DetectedComicMode.WESTERN_LTR
            ReadingModePreference.AUTO -> {
                val stepX = max(1, bitmap.width / 24)
                val stepY = max(1, bitmap.height / 24)
                val startY = (bitmap.height * 0.08f).toInt()
                val endY = (bitmap.height * 0.92f).toInt()

                var total = 0
                var colorful = 0
                val hsv = FloatArray(3)

                var y = startY
                while (y < endY) {
                    var x = stepX / 2
                    while (x < bitmap.width) {
                        val px = bitmap.getPixel(x, y)
                        Color.colorToHSV(px, hsv)
                        val sat = hsv[1]
                        val value = hsv[2]
                        if (sat > 0.22f && value > 0.15f) {
                            colorful++
                        }
                        total++
                        x += stepX
                    }
                    y += stepY
                }
                val colorRatio = if (total == 0) 0f else colorful.toFloat() / total.toFloat()
                classifyColorRatio(colorRatio)
            }
        }
    }

    internal fun classifyColorRatio(colorRatio: Float): DetectedComicMode {
        return if (colorRatio < 0.08f) {
            DetectedComicMode.MANGA_RTL
        } else {
            DetectedComicMode.WESTERN_LTR
        }
    }

    /**
     * Coarse-to-fine grid scanner ("quadradinhos"):
     * Splits the image into an 8x12 grid, scores each tile for text-like high-contrast transitions
     * (dark ink on uniform bright/dark bubble interiors), merges adjacent active tiles, and returns
     * refined candidate bounding boxes so OCR can focus on real text regions.
     */
    fun scanCandidateTextRegions(
        bitmap: Bitmap,
        cols: Int = 8,
        rows: Int = 12
    ): List<Rect> {
        val width = bitmap.width
        val height = bitmap.height
        if (width < cols * 4 || height < rows * 4) {
            return listOf(Rect(0, 0, width, height))
        }

        val cellW = width / cols
        val cellH = height / rows
        val active = Array(rows) { BooleanArray(cols) }

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val left = c * cellW
                val top = r * cellH
                var transitions = 0
                var samples = 0

                val strideX = max(2, cellW / 12)
                val strideY = max(2, cellH / 8)
                var y = top + strideY / 2
                while (y < min(height, top + cellH)) {
                    var prevLuma = -1
                    var x = left + strideX / 2
                    while (x < min(width, left + cellW)) {
                        val luma = luminance(bitmap.getPixel(x, y))
                        if (prevLuma >= 0 && abs(luma - prevLuma) > 55) {
                            transitions++
                        }
                        prevLuma = luma
                        samples++
                        x += strideX
                    }
                    y += strideY
                }

                // Text regions produce repeated sharp luma edges within a cell
                val edgeDensity = if (samples == 0) 0f else transitions.toFloat() / samples
                active[r][c] = edgeDensity in 0.06f..0.65f
            }
        }

        // Connected-components BFS to merge adjacent active "quadradinhos" into tight regions
        val visited = Array(rows) { BooleanArray(cols) }
        val regions = mutableListOf<Rect>()
        val dirs = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (!active[r][c] || visited[r][c]) continue
                var minR = r
                var maxR = r
                var minC = c
                var maxC = c
                val queue = ArrayDeque<Pair<Int, Int>>()
                queue.add(r to c)
                visited[r][c] = true

                while (queue.isNotEmpty()) {
                    val (cr, cc) = queue.removeFirst()
                    minR = min(minR, cr)
                    maxR = max(maxR, cr)
                    minC = min(minC, cc)
                    maxC = max(maxC, cc)

                    for (d in dirs) {
                        val nr = cr + d[0]
                        val nc = cc + d[1]
                        if (nr in 0 until rows && nc in 0 until cols && active[nr][nc] && !visited[nr][nc]) {
                            visited[nr][nc] = true
                            queue.add(nr to nc)
                        }
                    }
                }

                val padX = cellW / 4
                val padY = cellH / 4
                regions.add(
                    Rect(
                        (minC * cellW - padX).coerceAtLeast(0),
                        (minR * cellH - padY).coerceAtLeast(0),
                        ((maxC + 1) * cellW + padX).coerceAtMost(width),
                        ((maxR + 1) * cellH + padY).coerceAtMost(height)
                    )
                )
            }
        }

        return if (regions.isEmpty()) listOf(Rect(0, 0, width, height)) else regions
    }

    /**
     * Sorts bubbles into natural comic reading order:
     * - MANGA_RTL: top-to-bottom bands, right-to-left within each band
     * - WESTERN_LTR: top-to-bottom bands, left-to-right within each band
     */
    fun <T> sortByReadingOrder(
        items: List<T>,
        mode: DetectedComicMode,
        boundsOf: (T) -> Rect
    ): List<T> {
        if (items.size <= 1) return items

        // Group into horizontal reading strips using vertical overlap tolerance
        val sortedByTop = items.sortedBy { boundsOf(it).top }
        val bands = mutableListOf<MutableList<T>>()

        for (item in sortedByTop) {
            val rect = boundsOf(item)
            val targetBand = bands.lastOrNull()?.let { band ->
                val bandTop = band.minOf { boundsOf(it).top }
                val bandBottom = band.maxOf { boundsOf(it).bottom }
                val bandHeight = (bandBottom - bandTop).coerceAtLeast(1)
                val overlap = min(bandBottom, rect.bottom) - max(bandTop, rect.top)
                val sameRow = overlap > min(rect.height(), bandHeight) * 0.35f ||
                    abs(rect.centerY() - (bandTop + bandBottom) / 2) < bandHeight * 0.45f
                if (sameRow) band else null
            }

            if (targetBand != null) {
                targetBand.add(item)
            } else {
                bands.add(mutableListOf(item))
            }
        }

        return bands.flatMap { band ->
            when (mode) {
                DetectedComicMode.MANGA_RTL -> band.sortedByDescending { boundsOf(it).centerX() }
                DetectedComicMode.WESTERN_LTR -> band.sortedBy { boundsOf(it).centerX() }
            }
        }
    }

    data class BubbleColors(
        val backgroundColor: Int,
        val textColor: Int,
        val isNarrationBox: Boolean,
        val isFloatingOnArt: Boolean = false
    )

    /**
     * Ideia 5: Pure JVM-testable luminance standard deviation of border samples.
     * High spread (> 34f) means detailed comic artwork/lines sit directly behind the text
     * rather than a uniform speech bubble interior.
     */
    internal fun computeLumaSpread(lumas: IntArray): Float {
        if (lumas.size <= 1) return 0f
        var sum = 0.0
        for (v in lumas) {
            sum += v
        }
        val mean = sum / lumas.size
        var sqDiffSum = 0.0
        for (v in lumas) {
            val diff = v - mean
            sqDiffSum += diff * diff
        }
        return sqrt(sqDiffSum / lumas.size).toFloat()
    }

    /**
     * Samples pixels along the border of the text bounding box to match the bubble's true background
     * (white speech bubble, dark dramatic bubble, tinted narration box, or floating text over art).
     */
    fun sampleBubbleColors(bitmap: Bitmap, bounds: Rect): BubbleColors {
        val left = (bounds.left - 4).coerceIn(0, bitmap.width - 1)
        val right = (bounds.right + 4).coerceIn(0, bitmap.width - 1)
        val top = (bounds.top - 4).coerceIn(0, bitmap.height - 1)
        val bottom = (bounds.bottom + 4).coerceIn(0, bitmap.height - 1)

        val samples = mutableListOf<Int>()
        val steps = 8
        for (i in 0..steps) {
            val x = left + ((right - left) * i) / steps
            val y = top + ((bottom - top) * i) / steps
            samples.add(bitmap.getPixel(x, top))
            samples.add(bitmap.getPixel(x, bottom))
            samples.add(bitmap.getPixel(left, y))
            samples.add(bitmap.getPixel(right, y))
        }

        // Ideia 5: Detect floating text over textured artwork via border luminance spread
        val lumas = IntArray(samples.size) { luminance(samples[it]) }
        val spread = computeLumaSpread(lumas)
        if (spread > 34f) {
            return BubbleColors(
                backgroundColor = Color.argb(228, 18, 20, 28),
                textColor = Color.rgb(248, 248, 252),
                isNarrationBox = false,
                isFloatingOnArt = true
            )
        }

        // Pick median-luminance pixel as representative background (ignores dark ink strokes)
        val sorted = samples.sortedBy { luminance(it) }
        val bg = sorted[(sorted.size * 0.7f).toInt().coerceIn(0, sorted.lastIndex)]
        val bgLuma = luminance(bg)

        val hsv = FloatArray(3)
        Color.colorToHSV(bg, hsv)
        val isTinted = hsv[1] > 0.18f && bgLuma > 70

        val textColor = if (bgLuma > 135) Color.rgb(20, 20, 24) else Color.rgb(245, 245, 248)
        return BubbleColors(
            backgroundColor = Color.argb(242, Color.red(bg), Color.green(bg), Color.blue(bg)),
            textColor = textColor,
            isNarrationBox = isTinted,
            isFloatingOnArt = false
        )
    }

    /**
     * Ideia 4: Pure JVM-testable linear contrast stretching of a single luminance value (0..255)
     * from minLuma..maxLuma into 0..255.
     */
    internal fun stretchContrastLuma(luma: Int, minLuma: Int, maxLuma: Int): Int {
        val clamped = luma.coerceIn(0, 255)
        val range = maxLuma - minLuma
        if (range <= 0) return clamped
        return (((clamped - minLuma) * 255) / range).coerceIn(0, 255)
    }

    /**
     * Ideia 4: Converts RGBA pixels into a compact NV21 YUV byte array (1.5 bytes/pixel vs 4 bytes/pixel)
     * with neutral UV = 128 and a contrast-stretched Y luma plane for sharper, lower-RAM OCR.
     */
    fun toHighContrastGrayscaleNv21(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return ByteArray(0)

        val ySize = width * height
        val uvSize = ((width + 1) / 2) * 2 * ((height + 1) / 2)
        val nv21 = ByteArray(ySize + uvSize)
        nv21.fill(128.toByte(), ySize, nv21.size)

        val rowPixels = IntArray(width)
        val histogram = IntArray(256)

        for (y in 0 until height) {
            bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
            val rowOffset = y * width
            for (x in 0 until width) {
                val luma = luminance(rowPixels[x])
                nv21[rowOffset + x] = luma.toByte()
                histogram[luma]++
            }
        }

        // 2nd..98th percentile bounds ignore isolated pure-black/white artifacts on scanned pages
        val lowThreshold = (ySize * 0.02f).toInt()
        val highThreshold = (ySize * 0.98f).toInt().coerceAtLeast(lowThreshold + 1)

        var cumulative = 0
        var minLuma = 0
        for (i in 0..255) {
            cumulative += histogram[i]
            if (cumulative > lowThreshold) {
                minLuma = i
                break
            }
        }

        cumulative = 0
        var maxLuma = 255
        for (i in 0..255) {
            cumulative += histogram[i]
            if (cumulative >= highThreshold) {
                maxLuma = i
                break
            }
        }

        if (maxLuma - minLuma >= 24 && (minLuma > 4 || maxLuma < 251)) {
            val lut = ByteArray(256) { idx ->
                stretchContrastLuma(idx, minLuma, maxLuma).toByte()
            }
            for (i in 0 until ySize) {
                nv21[i] = lut[nv21[i].toInt() and 0xFF]
            }
        }

        return nv21
    }

    /**
     * Ideia 2 (Lupa / Alvo de 1 balão):
     * Computes (left, top, right, bottom) centered on (centerX, centerY), covering ~55% of width
     * and ~26% of height, clamped inside (0..width, 0..height).
     */
    fun computeTargetLupaCropBounds(
        width: Int,
        height: Int,
        centerX: Int,
        centerY: Int
    ): IntArray {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val cropW = (safeW * 0.55f).toInt().coerceIn(1, safeW)
        val cropH = (safeH * 0.26f).toInt().coerceIn(1, safeH)

        val left = (centerX - cropW / 2).coerceIn(0, safeW - cropW)
        val top = (centerY - cropH / 2).coerceIn(0, safeH - cropH)
        return intArrayOf(left, top, left + cropW, top + cropH)
    }

    /**
     * Ideia 3: Computes the active crop area (left, top, right, bottom) for the selected ScanZone
     * and vertical fixed-bar margin trim (0..20%).
     * Returned as IntArray(4) so unit tests run cleanly on JVM without Android Rect stubs.
     */
    fun computeScanCropBounds(
        width: Int,
        height: Int,
        scanZone: ScanZone,
        trimMarginPercent: Int
    ): IntArray {
        val safeW = width.coerceAtLeast(16)
        val safeH = height.coerceAtLeast(16)
        val marginFrac = (trimMarginPercent.coerceIn(0, 20)) / 100f

        val baseTop = (safeH * marginFrac).toInt()
        val baseBottom = (safeH * (1f - marginFrac)).toInt().coerceAtLeast(baseTop + 16)
        val usableH = (baseBottom - baseTop).coerceAtLeast(16)

        val (top, bottom, sideFrac) = when (scanZone) {
            ScanZone.FULL -> Triple(baseTop, baseBottom, 0f)
            ScanZone.TOP_HALF -> Triple(baseTop, baseTop + (usableH * 0.54f).toInt(), 0f)
            ScanZone.BOTTOM_HALF -> Triple(baseTop + (usableH * 0.46f).toInt(), baseBottom, 0f)
            ScanZone.CENTER -> Triple(
                baseTop + (usableH * 0.14f).toInt(),
                baseBottom - (usableH * 0.14f).toInt(),
                0.02f
            )
        }

        val left = (safeW * sideFrac).toInt().coerceIn(0, safeW - 16)
        val right = (safeW * (1f - sideFrac)).toInt().coerceIn(left + 16, safeW)
        val clampedTop = top.coerceIn(0, safeH - 16)
        val clampedBottom = bottom.coerceIn(clampedTop + 16, safeH)
        return intArrayOf(left, clampedTop, right, clampedBottom)
    }

    internal fun luminance(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (r * 299 + g * 587 + b * 114) / 1000
    }
}
