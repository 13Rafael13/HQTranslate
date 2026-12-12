package com.hqtranslate.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.ceil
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
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return 0L

        val cropTop = (height * 0.06f).toInt().coerceIn(0, height - 1)
        val cropBottom = (height * 0.96f).toInt().coerceIn(cropTop + 1, height)
        val cropHeight = (cropBottom - cropTop).coerceAtLeast(8)

        val luma = IntArray(9 * 8)
        val rowPixels = IntArray(width)
        for (y in 0 until 8) {
            val srcY = (cropTop + (y * cropHeight) / 8).coerceIn(0, height - 1)
            bitmap.getPixels(rowPixels, 0, width, 0, srcY, width, 1)
            val rowOffset = y * 9
            for (x in 0 until 9) {
                val srcX = ((x * width) / 9).coerceIn(0, width - 1)
                luma[rowOffset + x] = luminance(rowPixels[srcX])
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
     * Samples a 24x24 grid across the comic viewport using bulk row reads and fast RGB chroma
     * to measure how many pixels are genuinely colored.
     * - Low colored pixel ratio (< 8%) -> Black & White Mangá -> Right-to-Left reading order
     * - Higher colored pixel ratio -> Colored Western HQ / Manhwa -> Left-to-Right reading order
     */
    fun detectComicMode(bitmap: Bitmap, preference: ReadingModePreference): DetectedComicMode {
        return when (preference) {
            ReadingModePreference.MANGA_RTL -> DetectedComicMode.MANGA_RTL
            ReadingModePreference.WESTERN_LTR -> DetectedComicMode.WESTERN_LTR
            ReadingModePreference.AUTO -> {
                val width = bitmap.width
                val height = bitmap.height
                if (width <= 0 || height <= 0) return DetectedComicMode.MANGA_RTL

                val stepX = max(1, width / 24)
                val stepY = max(1, height / 24)
                val startY = (height * 0.08f).toInt().coerceIn(0, height - 1)
                val endY = (height * 0.92f).toInt().coerceIn(startY + 1, height)

                var total = 0
                var colorful = 0
                val rowPixels = IntArray(width)

                var y = startY
                while (y < endY) {
                    bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
                    var x = stepX / 2
                    while (x < width) {
                        val px = rowPixels[x]
                        val r = (px shr 16) and 0xFF
                        val g = (px shr 8) and 0xFF
                        val b = px and 0xFF
                        val maxC = max(r, max(g, b))
                        val minC = min(r, min(g, b))
                        if (maxC - minC > 32 && maxC > 40) {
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
     * (dark ink on uniform bright/dark bubble interiors) using bulk row reads, merges adjacent
     * active tiles, and returns refined candidate bounding boxes so OCR can focus on real text regions.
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
        val rowPixels = IntArray(width)
        val colTransitions = IntArray(cols)
        val colSamples = IntArray(cols)
        val strideX = max(2, cellW / 12)
        val strideY = max(2, cellH / 8)

        for (r in 0 until rows) {
            val top = r * cellH
            val rowBottom = min(height, top + cellH)
            colTransitions.fill(0)
            colSamples.fill(0)

            var y = top + strideY / 2
            while (y < rowBottom) {
                bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1)
                for (c in 0 until cols) {
                    val left = c * cellW
                    val colRight = min(width, left + cellW)
                    var prevLuma = -1
                    var x = left + strideX / 2
                    while (x < colRight) {
                        val luma = luminance(rowPixels[x])
                        if (prevLuma >= 0 && abs(luma - prevLuma) > 55) {
                            colTransitions[c]++
                        }
                        prevLuma = luma
                        colSamples[c]++
                        x += strideX
                    }
                }
                y += strideY
            }

            for (c in 0 until cols) {
                // Text regions produce repeated sharp luma edges within a cell
                val samples = colSamples[c]
                val edgeDensity = if (samples == 0) 0f else colTransitions[c].toFloat() / samples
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
     * Samples pixels along the border of the text bounding box using bulk row/column reads and
     * primitive arrays (zero boxing) to match the bubble's true background
     * (white speech bubble, dark dramatic bubble, tinted narration box, or floating text over art).
     */
    fun sampleBubbleColors(bitmap: Bitmap, bounds: Rect): BubbleColors {
        val bmpW = bitmap.width
        val bmpH = bitmap.height
        if (bmpW <= 0 || bmpH <= 0) {
            return BubbleColors(
                backgroundColor = Color.argb(242, 255, 255, 255),
                textColor = Color.rgb(20, 20, 24),
                isNarrationBox = false,
                isFloatingOnArt = false
            )
        }

        val left = (bounds.left - 4).coerceIn(0, bmpW - 1)
        val right = (bounds.right + 4).coerceIn(left, bmpW - 1)
        val top = (bounds.top - 4).coerceIn(0, bmpH - 1)
        val bottom = (bounds.bottom + 4).coerceIn(top, bmpH - 1)

        val spanW = (right - left + 1).coerceAtLeast(1)
        val spanH = (bottom - top + 1).coerceAtLeast(1)
        val topRow = IntArray(spanW)
        val bottomRow = IntArray(spanW)
        val leftCol = IntArray(spanH)
        val rightCol = IntArray(spanH)

        bitmap.getPixels(topRow, 0, spanW, left, top, spanW, 1)
        bitmap.getPixels(bottomRow, 0, spanW, left, bottom, spanW, 1)
        bitmap.getPixels(leftCol, 0, 1, left, top, 1, spanH)
        bitmap.getPixels(rightCol, 0, 1, right, top, 1, spanH)

        val samples = IntArray(36)
        val lumas = IntArray(36)
        val steps = 8
        val maxRelX = spanW - 1
        val maxRelY = spanH - 1
        var outIdx = 0
        for (i in 0..steps) {
            val relX = (maxRelX * i) / steps
            val relY = (maxRelY * i) / steps

            val pTop = topRow[relX]
            samples[outIdx] = pTop
            lumas[outIdx] = luminance(pTop)
            outIdx++

            val pBottom = bottomRow[relX]
            samples[outIdx] = pBottom
            lumas[outIdx] = luminance(pBottom)
            outIdx++

            val pLeft = leftCol[relY]
            samples[outIdx] = pLeft
            lumas[outIdx] = luminance(pLeft)
            outIdx++

            val pRight = rightCol[relY]
            samples[outIdx] = pRight
            lumas[outIdx] = luminance(pRight)
            outIdx++
        }

        // Ideia 5: Detect floating text over textured artwork via border luminance spread
        val spread = computeLumaSpread(lumas)
        if (spread > 34f) {
            return BubbleColors(
                backgroundColor = Color.argb(228, 18, 20, 28),
                textColor = Color.rgb(248, 248, 252),
                isNarrationBox = false,
                isFloatingOnArt = true
            )
        }

        // In-place insertion sort on 36 primitives (zero heap allocations) to pick 70th-percentile background
        for (i in 1 until 36) {
            val keyLuma = lumas[i]
            val keySample = samples[i]
            var j = i - 1
            while (j >= 0 && lumas[j] > keyLuma) {
                lumas[j + 1] = lumas[j]
                samples[j + 1] = samples[j]
                j--
            }
            lumas[j + 1] = keyLuma
            samples[j + 1] = keySample
        }

        val bgIdx = (36 * 0.7f).toInt().coerceIn(0, 35)
        val bg = samples[bgIdx]
        val bgLuma = lumas[bgIdx]

        val r = (bg shr 16) and 0xFF
        val g = (bg shr 8) and 0xFF
        val b = bg and 0xFF
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val isTinted = (maxC - minC) > 32 && maxC > 40 && bgLuma > 70

        val textColor = if (bgLuma > 135) Color.rgb(20, 20, 24) else Color.rgb(245, 245, 248)
        return BubbleColors(
            backgroundColor = Color.argb(242, r, g, b),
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
     * using 64-row bulk getPixels chunks, neutral UV = 128, and conservative 0.5%-99.5% contrast stretching
     * applied only to genuinely low-contrast scans (dynamic range < 180) so bright white bubbles in dark
     * night scenes are never blown out.
     */
    fun toHighContrastGrayscaleNv21(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return ByteArray(0)

        val ySize = width * height
        val uvSize = ((width + 1) / 2) * 2 * ((height + 1) / 2)
        val nv21 = ByteArray(ySize + uvSize)
        nv21.fill(128.toByte(), ySize, nv21.size)

        val chunkRows = min(64, height)
        val chunkPixels = IntArray(width * chunkRows)
        val histogram = IntArray(256)

        var y = 0
        while (y < height) {
            val rowsToRead = min(chunkRows, height - y)
            bitmap.getPixels(chunkPixels, 0, width, 0, y, width, rowsToRead)
            val count = width * rowsToRead
            val dstOffset = y * width
            for (i in 0 until count) {
                val px = chunkPixels[i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val luma = (r * 77 + g * 150 + b * 29) shr 8
                nv21[dstOffset + i] = luma.toByte()
                histogram[luma]++
            }
            y += rowsToRead
        }

        // Conservative 0.5th..99.5th percentile bounds preserve isolated white speech bubbles on dark pages
        val lowThreshold = (ySize * 0.005f).toInt()
        val highThreshold = (ySize * 0.995f).toInt().coerceAtLeast(lowThreshold + 1)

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

        val dynamicRange = maxLuma - minLuma
        if (dynamicRange in 24 until 180 && (minLuma > 10 || maxLuma < 245)) {
            val safeMin = (minLuma - 4).coerceAtLeast(0)
            val safeMax = (maxLuma + 4).coerceAtMost(255)
            val lut = ByteArray(256) { idx ->
                stretchContrastLuma(idx, safeMin, safeMax).toByte()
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

    private val HYPHEN_LINEBREAK_REGEX =
        Regex("([\\p{L}])[\\-\u2010\u2011\u2013\u00AD][ \\t]*\\r?\\n[ \\t]*([\\p{L}])")
    private val HYPHEN_SPACE_CONTINUATION_REGEX =
        Regex("([\\p{L}]{2,})[\\-\u2010\u2011][ \\t]+([\\p{Ll}]{2,})")
    private val HYPHEN_SPACE_UPPERCASE_REGEX =
        Regex("([\\p{Lu}]{2,})[\\-\u2010\u2011][ \\t]+([\\p{Lu}]{2,})")
    private val LINEBREAK_REGEX = Regex("\\r?\\n")
    private val MULTISPACE_REGEX = Regex("\\s+")

    /**
     * Cleans raw comic OCR text by rejoining words split across lines with a hyphen
     * (ASCII hyphen, Unicode hyphens, en-dash, or soft hyphen) including ALL CAPS hyphen-space
     * splits such as "IMPOS- SIBLE", and normalizing line breaks and whitespace without breaking
     * true hyphenated compounds such as "SPIDER-MAN" or "well-known".
     */
    fun cleanComicOcrText(rawText: String): String {
        if (rawText.isBlank()) return ""
        return rawText
            .replace(HYPHEN_LINEBREAK_REGEX, "$1$2")
            .replace(HYPHEN_SPACE_CONTINUATION_REGEX, "$1$2")
            .replace(HYPHEN_SPACE_UPPERCASE_REGEX, "$1$2")
            .replace(LINEBREAK_REGEX, " ")
            .replace(MULTISPACE_REGEX, " ")
            .trim()
    }

    /**
     * Splits an image area of size width x height into cols * rows overlapping tile bounds
     * ordered strictly top-to-bottom (row 0 cols 0..cols-1, row 1 cols 0..cols-1, ...).
     * Defaults to 1x3 full-width horizontal strips (18% vertical overlap) to avoid center vertical
     * seams splitting wide speech bubbles.
     * Each entry is intArrayOf(left, top, right, bottom) clamped cleanly inside 0..width and 0..height.
     */
    fun buildOverlappingTiles(
        width: Int,
        height: Int,
        cols: Int = 1,
        rows: Int = 3,
        overlapFrac: Float = 0.18f
    ): List<IntArray> {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val safeCols = cols.coerceAtLeast(1)
        val safeRows = rows.coerceAtLeast(1)
        val safeOverlap = overlapFrac.coerceIn(0f, 0.45f)

        val baseW = safeW.toFloat() / safeCols
        val baseH = safeH.toFloat() / safeRows
        val padX = if (safeOverlap > 0f && safeCols > 1) {
            ceil(baseW * safeOverlap * 0.5f).toInt()
        } else {
            0
        }
        val padY = if (safeOverlap > 0f && safeRows > 1) {
            ceil(baseH * safeOverlap * 0.5f).toInt()
        } else {
            0
        }

        val tiles = ArrayList<IntArray>(safeCols * safeRows)
        for (r in 0 until safeRows) {
            val rawTop = if (r == 0) 0 else (r * baseH).toInt() - padY
            val rawBottom = if (r == safeRows - 1) safeH else ((r + 1) * baseH).toInt() + padY
            val top = rawTop.coerceIn(0, safeH - 1)
            val bottom = rawBottom.coerceIn(top + 1, safeH)

            for (c in 0 until safeCols) {
                val rawLeft = if (c == 0) 0 else (c * baseW).toInt() - padX
                val rawRight = if (c == safeCols - 1) safeW else ((c + 1) * baseW).toInt() + padX
                val left = rawLeft.coerceIn(0, safeW - 1)
                val right = rawRight.coerceIn(left + 1, safeW)
                tiles.add(intArrayOf(left, top, right, bottom))
            }
        }
        return tiles
    }

    /**
     * Zero-copy fast empty-region skip: samples a 24x24 grid directly inside the given region of
     * bitmap using bulk row getPixels calls (no sub-bitmap allocation, no getPixel loops), checking
     * short 2-4px horizontal and vertical neighbor deltas for both fast luminance (>= 28) and max
     * RGB channel delta (>= 30). Returns true when edgeDensity >= 0.006f so small bubbles and
     * colored narration boxes are preserved while blank margins are skipped cleanly.
     */
    fun hasTextActivityInRegion(
        bitmap: Bitmap,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int
    ): Boolean {
        val bmpW = bitmap.width
        val bmpH = bitmap.height
        if (bmpW <= 0 || bmpH <= 0) return false

        val rLeft = left.coerceIn(0, bmpW)
        val rTop = top.coerceIn(0, bmpH)
        val rRight = right.coerceIn(rLeft, bmpW)
        val rBottom = bottom.coerceIn(rTop, bmpH)
        val regionW = rRight - rLeft
        val regionH = rBottom - rTop
        if (regionW <= 0 || regionH <= 0) return false
        if (regionW < 12 || regionH < 12) return true

        val grid = 24
        val dx = min(regionW - 1, (regionW / 240).coerceIn(2, 4)).coerceAtLeast(1)
        val dy = min(regionH - 1, (regionH / 240).coerceIn(2, 4)).coerceAtLeast(1)
        val stripRows = dy + 1
        val stripBuf = IntArray(regionW * stripRows)

        var transitions = 0
        var pairs = 0

        for (gy in 0 until grid) {
            val srcY = rTop + (((gy * 2 + 1) * regionH) / (grid * 2)).coerceIn(0, regionH - 1)
            val canLookDown = srcY + dy < rBottom
            val readTop = if (canLookDown) srcY else (srcY - dy).coerceAtLeast(rTop)
            val readHeight = (rBottom - readTop).coerceAtMost(stripRows).coerceAtLeast(1)
            bitmap.getPixels(stripBuf, 0, regionW, rLeft, readTop, regionW, readHeight)

            val baseRowIdx = (srcY - readTop).coerceIn(0, readHeight - 1)
            val vertNeighborRowIdx = if (canLookDown) {
                (baseRowIdx + dy).coerceAtMost(readHeight - 1)
            } else {
                0
            }
            val baseRowOffset = baseRowIdx * regionW
            val vertRowOffset = vertNeighborRowIdx * regionW

            for (gx in 0 until grid) {
                val localX = (((gx * 2 + 1) * regionW) / (grid * 2)).coerceIn(0, regionW - 1)
                val neighborX = if (localX + dx < regionW) {
                    localX + dx
                } else {
                    (localX - dx).coerceAtLeast(0)
                }

                val px = stripBuf[baseRowOffset + localX]
                val pxH = stripBuf[baseRowOffset + neighborX]
                if (hasContrastDelta(px, pxH)) {
                    transitions++
                }
                pairs++

                val pxV = stripBuf[vertRowOffset + localX]
                if (hasContrastDelta(px, pxV)) {
                    transitions++
                }
                pairs++
            }
        }

        val edgeDensity = if (pairs == 0) 0f else transitions.toFloat() / pairs.toFloat()
        return edgeDensity >= 0.006f
    }

    /**
     * Fast empty-cell skip delegating to hasTextActivityInRegion over the full bitmap.
     */
    fun hasTextActivity(bitmap: Bitmap): Boolean {
        return hasTextActivityInRegion(bitmap, 0, 0, bitmap.width, bitmap.height)
    }

    private fun hasContrastDelta(pxA: Int, pxB: Int): Boolean {
        val rA = (pxA shr 16) and 0xFF
        val gA = (pxA shr 8) and 0xFF
        val bA = pxA and 0xFF
        val rB = (pxB shr 16) and 0xFF
        val gB = (pxB shr 8) and 0xFF
        val bB = pxB and 0xFF

        val dr = abs(rA - rB)
        val dg = abs(gA - gB)
        val db = abs(bA - bB)
        if (max(dr, max(dg, db)) >= 30) return true

        val lumaA = (rA * 77 + gA * 150 + bA * 29) shr 8
        val lumaB = (rB * 77 + gB * 150 + bB * 29) shr 8
        return abs(lumaA - lumaB) >= 28
    }

    /**
     * Computes intersectionArea / min(areaA, areaB) between two axis-aligned boxes.
     * Returns 0f when disjoint or when either box has non-positive area.
     */
    fun boxOverlapRatio(
        aLeft: Int,
        aTop: Int,
        aRight: Int,
        aBottom: Int,
        bLeft: Int,
        bTop: Int,
        bRight: Int,
        bBottom: Int
    ): Float {
        val aW = (aRight - aLeft).coerceAtLeast(0).toLong()
        val aH = (aBottom - aTop).coerceAtLeast(0).toLong()
        val bW = (bRight - bLeft).coerceAtLeast(0).toLong()
        val bH = (bBottom - bTop).coerceAtLeast(0).toLong()
        val minArea = min(aW * aH, bW * bH)
        if (minArea <= 0L) return 0f

        val interW = (min(aRight, bRight) - max(aLeft, bLeft)).coerceAtLeast(0).toLong()
        val interH = (min(aBottom, bBottom) - max(aTop, bTop)).coerceAtLeast(0).toLong()
        val interArea = interW * interH
        if (interArea <= 0L) return 0f

        return (interArea.toFloat() / minArea.toFloat()).coerceIn(0f, 1f)
    }

    /**
     * Returns true when two bubble boxes overlap enough (ratio >= 0.45f) to represent
     * the same speech bubble detected across overlapping tiles.
     */
    fun shouldDeduplicateBoxes(
        aLeft: Int,
        aTop: Int,
        aRight: Int,
        aBottom: Int,
        bLeft: Int,
        bTop: Int,
        bRight: Int,
        bBottom: Int
    ): Boolean {
        return boxOverlapRatio(aLeft, aTop, aRight, aBottom, bLeft, bTop, bRight, bBottom) >= 0.45f
    }

    internal fun luminance(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (r * 77 + g * 150 + b * 29) shr 8
    }
}
