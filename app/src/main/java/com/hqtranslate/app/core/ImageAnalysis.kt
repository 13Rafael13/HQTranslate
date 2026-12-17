package com.hqtranslate.app.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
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
     * High spread (> 42f) combined with the absence of a dominant uniform bubble plateau means
     * detailed comic artwork/lines sit directly behind the text rather than a solid speech bubble.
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
     * Pure JVM-testable solid speech-bubble detector over sorted border luminance samples.
     * Inspects the brighter 60% plateau and 75th-percentile cluster: if at least 45% of samples
     * cluster within +/-24 luma of the 75th-percentile background (or the brighter-60% span is
     * tight, or a dominant dark bubble interior covers at least 55% of samples), returns true so
     * black bubble borders or ink strokes along up to ~40% of the sample ring never falsely flag a
     * solid speech bubble as floating text on textured artwork.
     */
    internal fun isUniformBubbleBackground(sortedLumas: IntArray): Boolean {
        val n = sortedLumas.size
        if (n <= 3) return true

        var alreadySorted = true
        for (i in 1 until n) {
            if (sortedLumas[i] < sortedLumas[i - 1]) {
                alreadySorted = false
                break
            }
        }
        val arr = if (alreadySorted) sortedLumas else sortedLumas.copyOf().also { it.sort() }

        val p25Idx = ((n - 1) * 0.25f).toInt().coerceIn(0, n - 1)
        val p40Idx = ((n - 1) * 0.40f).toInt().coerceIn(0, n - 1)
        val p75Idx = ((n - 1) * 0.75f).toInt().coerceIn(0, n - 1)
        val p80Idx = ((n - 1) * 0.80f).toInt().coerceIn(0, n - 1)

        val p25 = arr[p25Idx]
        val p75 = arr[p75Idx]
        val brightIqr = arr[p80Idx] - arr[p40Idx]

        // Tight upper-60% plateau (e.g. solid white bubble with dark outline on <= 40% of border)
        if (brightIqr <= 28) return true

        var nearP75 = 0
        var nearP25 = 0
        for (v in arr) {
            if (abs(v - p75) <= 24) nearP75++
            if (abs(v - p25) <= 24) nearP25++
        }

        val brightFrac = nearP75.toFloat() / n.toFloat()
        val darkFrac = nearP25.toFloat() / n.toFloat()

        // Equal 50/50 high-contrast screentone or hatching has no single dominant solid bubble
        val isBimodalSplit = (p75 - p25) > 48 && brightFrac >= 0.45f && darkFrac >= 0.45f
        if (isBimodalSplit) return false

        return brightFrac >= 0.45f || (darkFrac >= 0.55f && p25 <= 75)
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
                backgroundColor = Color.argb(248, 252, 252, 254),
                textColor = Color.rgb(18, 18, 22),
                isNarrationBox = false,
                isFloatingOnArt = false
            )
        }

        // Sample 2px outside the tight text box along the middle 20%..80% of each edge
        // (excluding the 4 corners, which often poke outside oval speech bubbles into dark art)
        val left = (bounds.left - 2).coerceIn(0, bmpW - 1)
        val right = (bounds.right + 2).coerceIn(left, bmpW - 1)
        val top = (bounds.top - 2).coerceIn(0, bmpH - 1)
        val bottom = (bounds.bottom + 2).coerceIn(top, bmpH - 1)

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
            // 20%..80% mid-edge positions: (40 + 15 * i) / 200
            val edgeWeight = 40 + 15 * i
            val relX = ((maxRelX * edgeWeight) / 200).coerceIn(0, maxRelX)
            val relY = ((maxRelY * edgeWeight) / 200).coerceIn(0, maxRelY)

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

        val spread = computeLumaSpread(lumas)

        // In-place insertion sort on 36 primitives (zero heap allocations)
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

        // Ideia 5: Only treat as floating text over artwork when there is NO dominant uniform
        // bubble plateau AND luminance spread exceeds 42f.
        if (!isUniformBubbleBackground(lumas) && spread > 42f) {
            return BubbleColors(
                backgroundColor = Color.argb(228, 18, 20, 28),
                textColor = Color.rgb(248, 248, 252),
                isNarrationBox = false,
                isFloatingOnArt = true
            )
        }

        val p25Luma = lumas[9]
        val p75Luma = lumas[26]
        var nearDark = 0
        var nearBright = 0
        for (v in lumas) {
            if (abs(v - p25Luma) <= 24) nearDark++
            if (abs(v - p75Luma) <= 24) nearBright++
        }
        val bgIdx = if (p25Luma <= 75 && nearDark >= 20 && nearDark > nearBright) 9 else 26
        val bg = samples[bgIdx]
        val bgLuma = lumas[bgIdx]

        val r = (bg shr 16) and 0xFF
        val g = (bg shr 8) and 0xFF
        val b = bg and 0xFF
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val isTinted = (maxC - minC) > 32 && maxC > 40 && bgLuma > 70

        if (bgLuma >= 200 && !isTinted) {
            return BubbleColors(
                backgroundColor = Color.argb(248, 252, 252, 254),
                textColor = Color.rgb(18, 18, 22),
                isNarrationBox = false,
                isFloatingOnArt = false
            )
        }

        val textColor = if (bgLuma > 135) Color.rgb(18, 18, 22) else Color.rgb(245, 245, 248)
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
     * Pure JVM-testable unsharp-mask pixel calculation: sharpens center against its local 3x3
     * average by amountPercent and clamps cleanly to 0..255.
     */
    internal fun applyUnsharpPixel(center: Int, avgNeighbor: Int, amountPercent: Int = 65): Int {
        val c = center.coerceIn(0, 255)
        val avg = avgNeighbor.coerceIn(0, 255)
        val amount = amountPercent.coerceAtLeast(0)
        return (c + ((c - avg) * amount) / 100).coerceIn(0, 255)
    }

    /**
     * Fast in-place 3x3 box-blur unsharp mask directly on the Y luma plane of an NV21 buffer.
     * Uses only three rolling width-sized IntArrays (zero extra Bitmap allocations, ~20 KB peak)
     * so tiny or blurry manga/book lettering becomes razor-sharp for ML Kit OCR on 4 GB RAM devices.
     */
    fun sharpenNv21YPlane(nv21: ByteArray, width: Int, height: Int, amountPercent: Int = 65) {
        if (width < 3 || height < 3 || amountPercent <= 0) return
        val ySize = width * height
        if (nv21.size < ySize) return

        var prevRow = IntArray(width)
        var currRow = IntArray(width)
        var nextRow = IntArray(width)

        for (x in 0 until width) {
            prevRow[x] = nv21[x].toInt() and 0xFF
            currRow[x] = nv21[width + x].toInt() and 0xFF
        }

        for (y in 1 until height - 1) {
            val nextOffset = (y + 1) * width
            for (x in 0 until width) {
                nextRow[x] = nv21[nextOffset + x].toInt() and 0xFF
            }

            val rowOffset = y * width
            var col0 = prevRow[0] + currRow[0] + nextRow[0]
            var col1 = prevRow[1] + currRow[1] + nextRow[1]

            for (x in 1 until width - 1) {
                val col2 = prevRow[x + 1] + currRow[x + 1] + nextRow[x + 1]
                val avg = (col0 + col1 + col2) / 9
                nv21[rowOffset + x] = applyUnsharpPixel(currRow[x], avg, amountPercent).toByte()
                col0 = col1
                col1 = col2
            }

            val recycled = prevRow
            prevRow = currRow
            currRow = nextRow
            nextRow = recycled
        }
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
    private val LEADING_SINGLE_DOT_REGEX =
        Regex("^(?:\\.(?!\\.)|[·•])(?:\\s*(?=[\\p{L}])|\\s+(?=\\.\\.\\.|…))")

    /**
     * Cleans raw comic OCR text by rejoining words split across lines with a hyphen
     * (ASCII hyphen, Unicode hyphens, en-dash, or soft hyphen) including ALL CAPS hyphen-space
     * splits such as "IMPOS- SIBLE", normalizing line breaks and whitespace without breaking
     * true hyphenated compounds such as "SPIDER-MAN" or "well-known", and stripping stray
     * leading single-dot/bullet noise (e.g. ".SERIOUSLY" -> "SERIOUSLY") while keeping "..." intact.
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
            .replace(LEADING_SINGLE_DOT_REGEX, "")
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
     * Splits a horizontal strip (width x height) into overlapping sub-cells (default 2x2 with
     * 16% overlap) for Pass-2 zoomed sub-cell OCR rescue of tiny comic or book lettering.
     * Each entry is intArrayOf(left, top, right, bottom) clamped cleanly inside 0..width and 0..height.
     */
    fun buildSubZoomCells(
        width: Int,
        height: Int,
        cols: Int = 2,
        rows: Int = 2,
        overlapFrac: Float = 0.16f
    ): List<IntArray> {
        return buildOverlappingTiles(
            width = width,
            height = height,
            cols = cols,
            rows = rows,
            overlapFrac = overlapFrac
        )
    }

    /**
     * Zero-copy fast empty-region skip: samples a 24x24 grid directly inside the given region of
     * bitmap using bulk row getPixels calls (no sub-bitmap allocation, no getPixel loops), checking
     * short 2-4px horizontal and vertical neighbor deltas for both fast luminance (>= 28) and max
     * RGB channel delta (>= 30). Immediately returns true if any 4x4 sub-block reaches at least
     * 2 contrast transitions so large black letterbox bars never dilute local text activity below
     * the global edgeDensity >= 0.006f threshold.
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
        val subBlockTransitions = IntArray(16)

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
            val subRowOffset = (gy / 6) * 4

            for (gx in 0 until grid) {
                val localX = (((gx * 2 + 1) * regionW) / (grid * 2)).coerceIn(0, regionW - 1)
                val neighborX = if (localX + dx < regionW) {
                    localX + dx
                } else {
                    (localX - dx).coerceAtLeast(0)
                }
                val blockIdx = subRowOffset + (gx / 6)

                val px = stripBuf[baseRowOffset + localX]
                val pxH = stripBuf[baseRowOffset + neighborX]
                if (hasContrastDelta(px, pxH)) {
                    transitions++
                    subBlockTransitions[blockIdx]++
                    if (subBlockTransitions[blockIdx] >= 2) return true
                }
                pairs++

                val pxV = stripBuf[vertRowOffset + localX]
                if (hasContrastDelta(px, pxV)) {
                    transitions++
                    subBlockTransitions[blockIdx]++
                    if (subBlockTransitions[blockIdx] >= 2) return true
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

    /**
     * Tecnologia 1: Fast connected-components white speech-bubble and narration-box detector
     * operating directly on a 1-byte grayscale luma grid using flat primitive arrays (zero boxing).
     * Finds 4-connected bright regions (luma >= 205), filters by relative area (0.25%..28%),
     * minimum dimensions (width >= 8, height >= 6), outer-border exclusion (rejects regions
     * touching 2 or more outer image borders simultaneously), and internal dark-ink verification
     * (luma < 140, ink ratio between 2% and 55% inside the horizontal white span of each inset
     * row) so empty white skies, shirts, or margins are rejected while bubbles with dark comic
     * lettering pass cleanly.
     * Returns at most 16 best regions as intArrayOf(left, top, right, bottom) sorted top-to-bottom.
     */
    internal fun findWhiteBubbleRegionsFromLuma(
        luma: ByteArray,
        width: Int,
        height: Int
    ): List<IntArray> {
        if (width < 8 || height < 6) return emptyList()
        val totalPixels = width * height
        if (totalPixels <= 0 || luma.size < totalPixels) return emptyList()

        val minArea = max(1, (totalPixels * 0.0025f).toInt())
        val maxArea = (totalPixels * 0.28f).toInt()
        if (maxArea < minArea) return emptyList()

        val visited = ByteArray(totalPixels)
        var qCap = min(totalPixels, 4096).coerceAtLeast(16)
        var queue = IntArray(qCap)

        val candidateBoxes = ArrayList<IntArray>()
        var candidateScores = IntArray(32)
        var candidateCount = 0

        for (startY in 0 until height) {
            val startRowOffset = startY * width
            for (startX in 0 until width) {
                val startIdx = startRowOffset + startX
                if (visited[startIdx] != 0.toByte()) continue
                if ((luma[startIdx].toInt() and 0xFF) < 205) continue

                visited[startIdx] = 1
                var qHead = 0
                var qTail = 1
                var qCount = 1
                queue[0] = startIdx

                var minX = startX
                var maxX = startX
                var minY = startY
                var maxY = startY
                var compArea = 0

                while (qCount > 0) {
                    val curr = queue[qHead]
                    qHead++
                    if (qHead == qCap) qHead = 0
                    qCount--

                    compArea++
                    val cy = curr / width
                    val cx = curr - cy * width
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    for (dir in 0 until 4) {
                        val nx: Int
                        val ny: Int
                        when (dir) {
                            0 -> {
                                nx = cx - 1
                                ny = cy
                            }
                            1 -> {
                                nx = cx + 1
                                ny = cy
                            }
                            2 -> {
                                nx = cx
                                ny = cy - 1
                            }
                            else -> {
                                nx = cx
                                ny = cy + 1
                            }
                        }
                        if (nx < 0 || nx >= width || ny < 0 || ny >= height) continue
                        val nIdx = ny * width + nx
                        if (visited[nIdx] != 0.toByte()) continue
                        if ((luma[nIdx].toInt() and 0xFF) < 205) continue

                        visited[nIdx] = 1
                        if (qCount == qCap) {
                            val newCap = min(totalPixels, qCap * 2).coerceAtLeast(qCap + 1)
                            val newQueue = IntArray(newCap)
                            val firstPart = qCap - qHead
                            if (firstPart >= qCount) {
                                System.arraycopy(queue, qHead, newQueue, 0, qCount)
                            } else {
                                System.arraycopy(queue, qHead, newQueue, 0, firstPart)
                                System.arraycopy(queue, 0, newQueue, firstPart, qCount - firstPart)
                            }
                            queue = newQueue
                            qHead = 0
                            qTail = qCount
                            qCap = newCap
                        }
                        queue[qTail] = nIdx
                        qTail++
                        if (qTail == qCap) qTail = 0
                        qCount++
                    }
                }

                if (compArea < minArea || compArea > maxArea) continue

                val boxW = maxX - minX + 1
                val boxH = maxY - minY + 1
                if (boxW < 8 || boxH < 6) continue

                var bordersTouched = 0
                if (minX == 0) bordersTouched++
                if (maxX == width - 1) bordersTouched++
                if (minY == 0) bordersTouched++
                if (maxY == height - 1) bordersTouched++
                if (bordersTouched >= 2) continue

                // Crucial text-inside check: inspect dark ink (luma < 140) strictly inside the
                // horizontal white span of each inset row so empty ovals/rects on dark panels are
                // rejected while white bubbles containing comic text pass cleanly.
                var interiorPixels = 0
                var darkInkPixels = 0
                val innerTop = minY + 1
                val innerBottom = maxY - 1
                for (y in innerTop..innerBottom) {
                    val rowOffset = y * width
                    var rowLeft = minX
                    while (rowLeft <= maxX && (luma[rowOffset + rowLeft].toInt() and 0xFF) < 205) {
                        rowLeft++
                    }
                    var rowRight = maxX
                    while (rowRight >= rowLeft && (luma[rowOffset + rowRight].toInt() and 0xFF) < 205) {
                        rowRight--
                    }
                    if (rowRight - rowLeft < 2) continue
                    for (x in (rowLeft + 1) until rowRight) {
                        interiorPixels++
                        if ((luma[rowOffset + x].toInt() and 0xFF) < 140) {
                            darkInkPixels++
                        }
                    }
                }

                if (interiorPixels <= 0) continue
                val inkRatio = darkInkPixels.toFloat() / interiorPixels.toFloat()
                if (inkRatio < 0.02f || inkRatio > 0.55f) continue

                candidateBoxes.add(intArrayOf(minX, minY, maxX + 1, maxY + 1))
                if (candidateCount == candidateScores.size) {
                    candidateScores = candidateScores.copyOf(candidateScores.size * 2)
                }
                candidateScores[candidateCount] = compArea
                candidateCount++
            }
        }

        if (candidateCount == 0) return emptyList()

        val selected = if (candidateCount <= 16) {
            candidateBoxes
        } else {
            val order = IntArray(candidateCount) { it }
            for (i in 0 until 16) {
                var bestIdx = i
                var bestScore = candidateScores[order[i]]
                for (j in (i + 1) until candidateCount) {
                    val s = candidateScores[order[j]]
                    if (s > bestScore) {
                        bestScore = s
                        bestIdx = j
                    }
                }
                val tmp = order[i]
                order[i] = order[bestIdx]
                order[bestIdx] = tmp
            }
            ArrayList<IntArray>(16).also { out ->
                for (i in 0 until 16) {
                    out.add(candidateBoxes[order[i]])
                }
            }
        }

        selected.sortWith(compareBy({ it[1] }, { it[0] }))
        return selected
    }

    /**
     * Tecnologia 1: Downsamples bitmap by 4x (or 2x if width < 480) into a tiny 1-byte luma
     * buffer using bulk block getPixels reads and minimum-luminance pooling across each block so
     * thin 1-2px black speech-bubble outlines are strictly preserved without leaking into white
     * backgrounds, locates white speech bubbles and narration boxes containing dark ink via
     * findWhiteBubbleRegionsFromLuma, and maps them back to full bitmap coordinates with +4px
     * clamped padding.
     */
    fun findWhiteBubbleRegions(bitmap: Bitmap): List<Rect> {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return emptyList()

        val step = if (width < 480) 2 else 4
        val dsW = width / step
        val dsH = height / step
        if (dsW < 8 || dsH < 6) return emptyList()

        val luma = ByteArray(dsW * dsH)
        val blockPixels = IntArray(width * step)

        for (dy in 0 until dsH) {
            val baseY = dy * step
            val blockRows = min(step, height - baseY)
            bitmap.getPixels(blockPixels, 0, width, 0, baseY, width, blockRows)
            val dstRowOffset = dy * dsW
            for (dx in 0 until dsW) {
                val baseX = dx * step
                val blockCols = min(step, width - baseX)
                var minLuma = 255
                for (by in 0 until blockRows) {
                    val rowOffset = by * width + baseX
                    for (bx in 0 until blockCols) {
                        val px = blockPixels[rowOffset + bx]
                        val r = (px shr 16) and 0xFF
                        val g = (px shr 8) and 0xFF
                        val b = px and 0xFF
                        val v = (r * 77 + g * 150 + b * 29) shr 8
                        if (v < minLuma) {
                            minLuma = v
                            if (minLuma == 0) break
                        }
                    }
                    if (minLuma == 0) break
                }
                luma[dstRowOffset + dx] = minLuma.toByte()
            }
        }

        val boxes = findWhiteBubbleRegionsFromLuma(luma, dsW, dsH)
        if (boxes.isEmpty()) return emptyList()

        val pad = 4
        val result = ArrayList<Rect>(boxes.size)
        for (b in boxes) {
            val left = (b[0] * step - pad).coerceIn(0, width - 1)
            val top = (b[1] * step - pad).coerceIn(0, height - 1)
            val right = (b[2] * step + pad).coerceIn(left + 1, width)
            val bottom = (b[3] * step + pad).coerceIn(top + 1, height)
            result.add(Rect(left, top, right, bottom))
        }
        return result
    }

    /**
     * Tecnologia 2: Computes the optimal upscale factor to bring an estimated character height up
     * to targetCharHeightPx (clamped to 1.0f..3.5f, defaulting to 2.5f when estimatedCharHeightPx
     * is non-positive), capped so max(srcW, srcH) * scale <= maxOutputDim.
     */
    fun computeTargetUpscaleForCharHeight(
        estimatedCharHeightPx: Float,
        srcW: Int,
        srcH: Int,
        targetCharHeightPx: Float = 22f,
        maxOutputDim: Int = 1280
    ): Float {
        if (srcW <= 0 || srcH <= 0) return 1.0f
        val safeTarget = targetCharHeightPx.coerceAtLeast(1f)
        val rawScale = if (estimatedCharHeightPx <= 0f) {
            2.5f
        } else {
            (safeTarget / estimatedCharHeightPx).coerceIn(1.0f, 3.5f)
        }
        val maxSrcDim = max(srcW, srcH)
        if (maxOutputDim <= 0 || maxSrcDim >= maxOutputDim) return 1.0f
        val maxAllowedScale = maxOutputDim.toFloat() / maxSrcDim.toFloat()
        return min(rawScale, maxAllowedScale).coerceAtLeast(1.0f)
    }

    private fun lanczos3Weight(x: Double): Double {
        val ax = abs(x)
        if (ax < 1e-9) return 1.0
        if (ax >= 3.0) return 0.0
        val piX = PI * ax
        val piX3 = piX / 3.0
        return (sin(piX) / piX) * (sin(piX3) / piX3)
    }

    private fun buildLanczos3AxisTable(srcLen: Int, dstLen: Int): Pair<IntArray, IntArray> {
        val indices = IntArray(dstLen * 6)
        val weights = IntArray(dstLen * 6)
        val rawW = DoubleArray(6)
        val ratio = srcLen.toDouble() / dstLen.toDouble()
        val maxSrc = srcLen - 1

        for (i in 0 until dstLen) {
            val srcCenter = (i + 0.5) * ratio - 0.5
            val base = floor(srcCenter).toInt() - 2
            var wSum = 0.0
            for (k in 0 until 6) {
                val tap = base + k
                val w = lanczos3Weight(srcCenter - tap)
                rawW[k] = w
                wSum += w
            }

            val outBase = i * 6
            if (abs(wSum) < 1e-9) {
                val nearest = srcCenter.roundToInt().coerceIn(0, maxSrc)
                for (k in 0 until 6) {
                    indices[outBase + k] = nearest
                    weights[outBase + k] = if (k == 0) 1024 else 0
                }
            } else {
                val invSum = 1024.0 / wSum
                var intSum = 0
                var maxTapK = 0
                var maxTapW = Int.MIN_VALUE
                for (k in 0 until 6) {
                    val clampedTap = (base + k).coerceIn(0, maxSrc)
                    val q = (rawW[k] * invSum).roundToInt()
                    indices[outBase + k] = clampedTap
                    weights[outBase + k] = q
                    intSum += q
                    if (q > maxTapW) {
                        maxTapW = q
                        maxTapK = k
                    }
                }
                weights[outBase + maxTapK] += (1024 - intSum)
            }
        }
        return indices to weights
    }

    /**
     * Tecnologia 2: Separable fixed-point 6-tap Lanczos-3 (a = 3) upscaler operating directly on a
     * 1-byte grayscale ByteArray (zero Bitmap allocation, zero floating-point math in pixel loops).
     * Precomputed fixed-point weights are normalized per output coordinate to exact sum 1024 so
     * flat areas remain bit-exact while step edges stay crisp; every output pixel is clamped to
     * 0..255.
     */
    internal fun upscaleGrayscaleLanczos3(
        srcLuma: ByteArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int
    ): ByteArray {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return ByteArray(0)
        val srcSize = srcW * srcH
        if (srcLuma.size < srcSize) return ByteArray(0)
        if (dstW == srcW && dstH == srcH) return srcLuma.copyOf(srcSize)

        val temp: ByteArray = if (dstW == srcW) {
            srcLuma
        } else {
            val (xIdx, xW) = buildLanczos3AxisTable(srcW, dstW)
            val horiz = ByteArray(dstW * srcH)
            for (y in 0 until srcH) {
                val srcRow = y * srcW
                val dstRow = y * dstW
                for (x in 0 until dstW) {
                    val base = x * 6
                    val acc =
                        (srcLuma[srcRow + xIdx[base]].toInt() and 0xFF) * xW[base] +
                            (srcLuma[srcRow + xIdx[base + 1]].toInt() and 0xFF) * xW[base + 1] +
                            (srcLuma[srcRow + xIdx[base + 2]].toInt() and 0xFF) * xW[base + 2] +
                            (srcLuma[srcRow + xIdx[base + 3]].toInt() and 0xFF) * xW[base + 3] +
                            (srcLuma[srcRow + xIdx[base + 4]].toInt() and 0xFF) * xW[base + 4] +
                            (srcLuma[srcRow + xIdx[base + 5]].toInt() and 0xFF) * xW[base + 5]
                    val v = (acc + 512) shr 10
                    horiz[dstRow + x] = (if (v < 0) 0 else if (v > 255) 255 else v).toByte()
                }
            }
            horiz
        }

        if (dstH == srcH) return temp

        val (yIdx, yW) = buildLanczos3AxisTable(srcH, dstH)
        val dst = ByteArray(dstW * dstH)
        for (y in 0 until dstH) {
            val base = y * 6
            val r0 = yIdx[base] * dstW
            val r1 = yIdx[base + 1] * dstW
            val r2 = yIdx[base + 2] * dstW
            val r3 = yIdx[base + 3] * dstW
            val r4 = yIdx[base + 4] * dstW
            val r5 = yIdx[base + 5] * dstW
            val w0 = yW[base]
            val w1 = yW[base + 1]
            val w2 = yW[base + 2]
            val w3 = yW[base + 3]
            val w4 = yW[base + 4]
            val w5 = yW[base + 5]
            val dstRow = y * dstW
            for (x in 0 until dstW) {
                val acc =
                    (temp[r0 + x].toInt() and 0xFF) * w0 +
                        (temp[r1 + x].toInt() and 0xFF) * w1 +
                        (temp[r2 + x].toInt() and 0xFF) * w2 +
                        (temp[r3 + x].toInt() and 0xFF) * w3 +
                        (temp[r4 + x].toInt() and 0xFF) * w4 +
                        (temp[r5 + x].toInt() and 0xFF) * w5
                val v = (acc + 512) shr 10
                dst[dstRow + x] = (if (v < 0) 0 else if (v > 255) 255 else v).toByte()
            }
        }
        return dst
    }

    /**
     * Tecnologia 2: In-place crop autocontrast using a 256-bin histogram. Finds the low and high
     * percentile luma bounds (default 1.5% and 98.5%), and when high - low >= 16 stretches the
     * luma array in-place via a 256-byte LUT so faint or blurry lettering turns crisp black on
     * pure white.
     */
    internal fun applyCropAutocontrast(luma: ByteArray, cutoffPercent: Float = 0.015f) {
        val n = luma.size
        if (n <= 0) return

        val safeCutoff = cutoffPercent.coerceIn(0f, 0.25f)
        val histogram = IntArray(256)
        for (i in 0 until n) {
            histogram[luma[i].toInt() and 0xFF]++
        }

        val lowThreshold = (n * safeCutoff).toInt()
        val highThreshold = (n * (1f - safeCutoff)).toInt().coerceAtLeast(lowThreshold + 1)

        var cumulative = 0
        var low = 0
        for (i in 0..255) {
            cumulative += histogram[i]
            if (cumulative > lowThreshold) {
                low = i
                break
            }
        }

        cumulative = 0
        var high = 255
        for (i in 0..255) {
            cumulative += histogram[i]
            if (cumulative >= highThreshold) {
                high = i
                break
            }
        }

        if (high - low < 16 || (low == 0 && high == 255)) return

        val lut = ByteArray(256) { idx ->
            stretchContrastLuma(idx, low, high).toByte()
        }
        for (i in 0 until n) {
            luma[i] = lut[luma[i].toInt() and 0xFF]
        }
    }

    /**
     * Tecnologia 2: Pads a 1-byte grayscale luma image with a pure white (255) border of padPx
     * pixels on all sides, rounding output width and height up to even dimensions for NV21
     * compatibility and copying srcLuma at (padPx, padPx).
     */
    internal fun padLumaWithWhiteBorder(
        srcLuma: ByteArray,
        srcW: Int,
        srcH: Int,
        padPx: Int
    ): Triple<ByteArray, Int, Int> {
        val safeW = srcW.coerceAtLeast(0)
        val safeH = srcH.coerceAtLeast(0)
        val safePad = padPx.coerceAtLeast(0)
        if (safeW == 0 || safeH == 0 || srcLuma.size < safeW * safeH) {
            return Triple(ByteArray(0), 0, 0)
        }

        val paddedW = (safeW + safePad * 2 + 1) and 1.inv()
        val paddedH = (safeH + safePad * 2 + 1) and 1.inv()
        val padded = ByteArray(paddedW * paddedH)
        padded.fill(255.toByte())

        for (y in 0 until safeH) {
            System.arraycopy(
                srcLuma,
                y * safeW,
                padded,
                (y + safePad) * paddedW + safePad,
                safeW
            )
        }
        return Triple(padded, paddedW, paddedH)
    }

    data class PaddedNv21Buffer(
        val nv21: ByteArray,
        val width: Int,
        val height: Int,
        val scaleX: Float,
        val scaleY: Float,
        val padLeft: Int,
        val padTop: Int
    ) {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PaddedNv21Buffer) return false
            return width == other.width &&
                height == other.height &&
                scaleX == other.scaleX &&
                scaleY == other.scaleY &&
                padLeft == other.padLeft &&
                padTop == other.padTop &&
                nv21.contentEquals(other.nv21)
        }

        override fun hashCode(): Int {
            var result = nv21.contentHashCode()
            result = 31 * result + width
            result = 31 * result + height
            result = 31 * result + scaleX.hashCode()
            result = 31 * result + scaleY.hashCode()
            result = 31 * result + padLeft
            result = 31 * result + padTop
            return result
        }
    }

    /**
     * Tecnologia 2: Builds a ready-to-use NV21 OCR buffer with zero extra Bitmap allocations:
     * extracts 1-byte luma via bulk chunk getPixels, upscales with separable fixed-point Lanczos-3
     * to even dimensions, applies crop autocontrast (if enabled), sharpens the Y plane (if
     * sharpenAmountPercent > 0), adds a pure white quiet-zone margin via padLumaWithWhiteBorder,
     * and appends neutral UV = 128 chroma bytes.
     */
    fun buildLanczos3Nv21WithWhitePadding(
        bitmap: Bitmap,
        scale: Float,
        padPx: Int = 24,
        sharpenAmountPercent: Int = 75,
        applyAutocontrast: Boolean = true
    ): PaddedNv21Buffer {
        val srcW = bitmap.width
        val srcH = bitmap.height
        if (srcW <= 0 || srcH <= 0) {
            return PaddedNv21Buffer(
                nv21 = ByteArray(0),
                width = 0,
                height = 0,
                scaleX = 1f,
                scaleY = 1f,
                padLeft = 0,
                padTop = 0
            )
        }

        val srcLuma = ByteArray(srcW * srcH)
        val chunkRows = min(64, srcH)
        val chunkPixels = IntArray(srcW * chunkRows)
        var y = 0
        while (y < srcH) {
            val rowsToRead = min(chunkRows, srcH - y)
            bitmap.getPixels(chunkPixels, 0, srcW, 0, y, srcW, rowsToRead)
            val count = srcW * rowsToRead
            val dstOffset = y * srcW
            for (i in 0 until count) {
                val px = chunkPixels[i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                srcLuma[dstOffset + i] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
            }
            y += rowsToRead
        }

        val safeScale = scale.coerceAtLeast(1.0f)
        val rawDstW = (srcW * safeScale).roundToInt().coerceAtLeast(srcW)
        val rawDstH = (srcH * safeScale).roundToInt().coerceAtLeast(srcH)
        val dstW = ((rawDstW + 1) and 1.inv()).coerceAtLeast(2)
        val dstH = ((rawDstH + 1) and 1.inv()).coerceAtLeast(2)
        val scaleX = dstW.toFloat() / srcW.toFloat()
        val scaleY = dstH.toFloat() / srcH.toFloat()

        val upscaled = if (dstW == srcW && dstH == srcH) {
            srcLuma
        } else {
            upscaleGrayscaleLanczos3(srcLuma, srcW, srcH, dstW, dstH)
        }

        if (applyAutocontrast) {
            applyCropAutocontrast(upscaled)
        }

        if (sharpenAmountPercent > 0) {
            sharpenNv21YPlane(upscaled, dstW, dstH, sharpenAmountPercent)
        }

        val safePad = padPx.coerceAtLeast(0)
        val (paddedLuma, paddedW, paddedH) = padLumaWithWhiteBorder(upscaled, dstW, dstH, safePad)
        val ySize = paddedW * paddedH
        val uvSize = ((paddedW + 1) / 2) * 2 * ((paddedH + 1) / 2)
        val nv21 = ByteArray(ySize + uvSize)
        System.arraycopy(paddedLuma, 0, nv21, 0, ySize)
        nv21.fill(128.toByte(), ySize, nv21.size)

        return PaddedNv21Buffer(
            nv21 = nv21,
            width = paddedW,
            height = paddedH,
            scaleX = scaleX,
            scaleY = scaleY,
            padLeft = safePad,
            padTop = safePad
        )
    }

    /**
     * Wraps src inside a neutral quiet-zone border of padPx pixels on all four sides so ML Kit
     * OCR never drops glyphs touching the left, right, top, or bottom edge of a comic sector or
     * focused crop. Samples border pixels of src to pick a matching fill color (pure white for
     * bright borders, dark charcoal for dark borders).
     */
    fun padBitmapWithNeutralBorder(src: Bitmap, padPx: Int = 20): Bitmap {
        val srcW = src.width
        val srcH = src.height
        val safePad = padPx.coerceAtLeast(0)
        if (srcW <= 0 || srcH <= 0 || safePad == 0) return src

        val steps = 8
        var lumaSum = 0L
        var sampleCount = 0
        val maxX = srcW - 1
        val maxY = srcH - 1
        for (i in 0 until steps) {
            val sx = if (steps <= 1) 0 else ((i * maxX) / (steps - 1)).coerceIn(0, maxX)
            val sy = if (steps <= 1) 0 else ((i * maxY) / (steps - 1)).coerceIn(0, maxY)
            lumaSum += luminance(src.getPixel(sx, 0))
            lumaSum += luminance(src.getPixel(sx, maxY))
            lumaSum += luminance(src.getPixel(0, sy))
            lumaSum += luminance(src.getPixel(maxX, sy))
            sampleCount += 4
        }
        val borderMeanLuma = if (sampleCount > 0) (lumaSum / sampleCount).toInt() else 255
        val fillColor = if (borderMeanLuma >= 128) Color.WHITE else Color.rgb(22, 22, 26)

        val padded = Bitmap.createBitmap(
            srcW + safePad * 2,
            srcH + safePad * 2,
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(padded)
        canvas.drawColor(fillColor)
        canvas.drawBitmap(src, safePad.toFloat(), safePad.toFloat(), null)
        return padded
    }

    /**
     * Pure JVM-testable in-place luma inversion replacing every byte v with (255 - (v and 0xFF)).
     * Turns white, yellow, or bright colored text on dark manhwa panels into crisp dark ink on white.
     */
    internal fun invertLumaInPlace(luma: ByteArray) {
        for (i in luma.indices) {
            luma[i] = (255 - (luma[i].toInt() and 0xFF)).toByte()
        }
    }

    /**
     * Pure JVM-testable mean luminance (0..255) over a 1-byte grayscale luma buffer.
     */
    internal fun computeMeanLuma(luma: ByteArray): Int {
        if (luma.isEmpty()) return 0
        var sum = 0L
        for (v in luma) {
            sum += (v.toInt() and 0xFF)
        }
        return (sum / luma.size).toInt().coerceIn(0, 255)
    }

    /**
     * Computes fast sampled mean luminance (0..255) of a Bitmap over a 16x16 grid using bulk row reads
     * so focused OCR can detect dark manhwa panels (meanLuma < 120) with minimal overhead.
     */
    fun computeBitmapMeanLuma(bitmap: Bitmap): Int {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return 128

        val grid = 16
        val rowPixels = IntArray(width)
        val samples = ByteArray(grid * grid)
        var outIdx = 0
        for (gy in 0 until grid) {
            val sy = (((gy * 2 + 1) * height) / (grid * 2)).coerceIn(0, height - 1)
            bitmap.getPixels(rowPixels, 0, width, 0, sy, width, 1)
            for (gx in 0 until grid) {
                val sx = (((gx * 2 + 1) * width) / (grid * 2)).coerceIn(0, width - 1)
                samples[outIdx++] = luminance(rowPixels[sx]).toByte()
            }
        }
        return computeMeanLuma(samples)
    }

    /**
     * Builds an inverted Lanczos-3 upscaled NV21 buffer with autocontrast, sharpening, and white
     * quiet-zone padding for white, yellow, or colored text over dark manhwa/manga panels.
     * Combines luma and max RGB channel brightness before inversion so saturated red/blue/yellow
     * glyphs on dark backgrounds become high-contrast black ink on white paper.
     */
    fun buildInvertedLanczosNv21(
        bitmap: Bitmap,
        scale: Float,
        padPx: Int = 24,
        sharpenAmountPercent: Int = 75
    ): PaddedNv21Buffer {
        val srcW = bitmap.width
        val srcH = bitmap.height
        if (srcW <= 0 || srcH <= 0) {
            return PaddedNv21Buffer(
                nv21 = ByteArray(0),
                width = 0,
                height = 0,
                scaleX = 1f,
                scaleY = 1f,
                padLeft = 0,
                padTop = 0
            )
        }

        val srcLuma = ByteArray(srcW * srcH)
        val chunkRows = min(64, srcH)
        val chunkPixels = IntArray(srcW * chunkRows)
        var y = 0
        while (y < srcH) {
            val rowsToRead = min(chunkRows, srcH - y)
            bitmap.getPixels(chunkPixels, 0, srcW, 0, y, srcW, rowsToRead)
            val count = srcW * rowsToRead
            val dstOffset = y * srcW
            for (i in 0 until count) {
                val px = chunkPixels[i]
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val baseLuma = (r * 77 + g * 150 + b * 29) shr 8
                val maxC = max(r, max(g, b))
                val boosted = max(baseLuma, (maxC * 2 + baseLuma) / 3)
                srcLuma[dstOffset + i] = boosted.coerceIn(0, 255).toByte()
            }
            y += rowsToRead
        }

        invertLumaInPlace(srcLuma)

        val safeScale = scale.coerceAtLeast(1.0f)
        val rawDstW = (srcW * safeScale).roundToInt().coerceAtLeast(srcW)
        val rawDstH = (srcH * safeScale).roundToInt().coerceAtLeast(srcH)
        val dstW = ((rawDstW + 1) and 1.inv()).coerceAtLeast(2)
        val dstH = ((rawDstH + 1) and 1.inv()).coerceAtLeast(2)
        val scaleX = dstW.toFloat() / srcW.toFloat()
        val scaleY = dstH.toFloat() / srcH.toFloat()

        val upscaled = if (dstW == srcW && dstH == srcH) {
            srcLuma
        } else {
            upscaleGrayscaleLanczos3(srcLuma, srcW, srcH, dstW, dstH)
        }

        applyCropAutocontrast(upscaled)

        if (sharpenAmountPercent > 0) {
            sharpenNv21YPlane(upscaled, dstW, dstH, sharpenAmountPercent)
        }

        val safePad = padPx.coerceAtLeast(0)
        val (paddedLuma, paddedW, paddedH) = padLumaWithWhiteBorder(upscaled, dstW, dstH, safePad)
        val ySize = paddedW * paddedH
        val uvSize = ((paddedW + 1) / 2) * 2 * ((paddedH + 1) / 2)
        val nv21 = ByteArray(ySize + uvSize)
        System.arraycopy(paddedLuma, 0, nv21, 0, ySize)
        nv21.fill(128.toByte(), ySize, nv21.size)

        return PaddedNv21Buffer(
            nv21 = nv21,
            width = paddedW,
            height = paddedH,
            scaleX = scaleX,
            scaleY = scaleY,
            padLeft = safePad,
            padTop = safePad
        )
    }

    private fun isUniformGutterRow(
        luma: ByteArray,
        width: Int,
        y: Int,
        xStart: Int,
        xEnd: Int
    ): Boolean {
        val count = xEnd - xStart
        if (count <= 0) return false
        var brightCount = 0
        var darkCount = 0
        var sum = 0L
        var sumSq = 0L
        val rowOffset = y * width
        for (x in xStart until xEnd) {
            val v = luma[rowOffset + x].toInt() and 0xFF
            if (v >= 205) brightCount++
            if (v <= 45) darkCount++
            sum += v
            sumSq += (v * v).toLong()
        }
        val majorityBright = brightCount * 100 >= count * 85
        val majorityDark = darkCount * 100 >= count * 85
        if (!majorityBright && !majorityDark) return false

        val mean = sum.toDouble() / count.toDouble()
        val variance = (sumSq.toDouble() / count.toDouble()) - (mean * mean)
        val spread = if (variance > 0.0) sqrt(variance).toFloat() else 0f
        return spread <= 22f
    }

    private fun isUniformGutterCol(
        luma: ByteArray,
        width: Int,
        x: Int,
        yStart: Int,
        yEnd: Int
    ): Boolean {
        val count = yEnd - yStart
        if (count <= 0) return false
        var brightCount = 0
        var darkCount = 0
        var sum = 0L
        var sumSq = 0L
        for (y in yStart until yEnd) {
            val v = luma[y * width + x].toInt() and 0xFF
            if (v >= 205) brightCount++
            if (v <= 45) darkCount++
            sum += v
            sumSq += (v * v).toLong()
        }
        val majorityBright = brightCount * 100 >= count * 85
        val majorityDark = darkCount * 100 >= count * 85
        if (!majorityBright && !majorityDark) return false

        val mean = sum.toDouble() / count.toDouble()
        val variance = (sumSq.toDouble() / count.toDouble()) - (mean * mean)
        val spread = if (variance > 0.0) sqrt(variance).toFloat() else 0f
        return spread <= 22f
    }

    private fun subdivideVerticalPanel(
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        subCount: Int,
        overlapFrac: Float = 0.10f
    ): List<IntArray> {
        val safeCount = subCount.coerceAtLeast(1)
        val panelH = (bottom - top).coerceAtLeast(1)
        if (safeCount == 1 || panelH < 4) {
            return listOf(intArrayOf(left, top, right, bottom))
        }
        val baseH = panelH.toFloat() / safeCount.toFloat()
        val padY = ceil(baseH * overlapFrac * 0.5f).toInt().coerceAtLeast(1)
        val out = ArrayList<IntArray>(safeCount)
        for (s in 0 until safeCount) {
            val rawTop = if (s == 0) top else top + (s * baseH).toInt() - padY
            val rawBottom = if (s == safeCount - 1) bottom else top + ((s + 1) * baseH).toInt() + padY
            val clampedTop = rawTop.coerceIn(top, bottom - 1)
            val clampedBottom = rawBottom.coerceIn(clampedTop + 1, bottom)
            out.add(intArrayOf(left, clampedTop, right, clampedBottom))
        }
        return out
    }

    /**
     * Fast gutter-projection comic panel and sector detector operating directly on a compact
     * 1-byte grayscale luma grid (pure JVM-testable, zero Bitmap/Rect allocations).
     * 1) Detects bright (luma >= 205) or dark (luma <= 45) uniform horizontal gutter runs
     *    (>= 85% coverage, spread <= 22, >= 2px thick, skipping outer 4% margins) to split into bands.
     * 2) Detects vertical gutter runs inside each band to split into individual comic panels.
     * 3) Subdivides borderless pages or tall/huge panels cleanly into 2-3 overlapping vertical
     *    sub-sectors (10% overlap) so borderless Webtoons and splash pages scan fast.
     * 4) Filters tiny empty slivers, clamps total sectors to maxSectors by merging smallest
     *    adjacent pairs, and sorts into natural comic reading order (MANGA_RTL right-to-left
     *    per band, WESTERN_LTR left-to-right per band).
     */
    internal fun detectPanelsOrSectorsFromLuma(
        luma: ByteArray,
        width: Int,
        height: Int,
        mode: DetectedComicMode,
        maxSectors: Int = 6
    ): List<IntArray> {
        if (width <= 0 || height <= 0) return emptyList()
        val totalPixels = width * height
        if (totalPixels <= 0 || luma.size < totalPixels) return emptyList()
        val safeMaxSectors = maxSectors.coerceAtLeast(1)
        if (width < 16 || height < 16) {
            return listOf(intArrayOf(0, 0, width, height))
        }

        val minPanelW = (width * 0.14f).toInt().coerceAtLeast(1)
        val minPanelH = (height * 0.08f).toInt().coerceAtLeast(1)

        val marginY = (height * 0.04f).toInt().coerceIn(0, height / 4)
        val marginX = (width * 0.04f).toInt().coerceIn(0, width / 4)
        val rowSampleStartX = if (width >= 25) marginX else 0
        val rowSampleEndX = if (width >= 25) width - marginX else width

        // Step 1: Detect uniform horizontal gutter runs (>= 2px thick) skipping outer 4% margins
        val hGutterStarts = ArrayList<Int>()
        val hGutterEnds = ArrayList<Int>()
        var runStart = -1
        for (y in marginY until (height - marginY)) {
            if (isUniformGutterRow(luma, width, y, rowSampleStartX, rowSampleEndX)) {
                if (runStart < 0) runStart = y
            } else if (runStart >= 0) {
                if (y - runStart >= 2) {
                    hGutterStarts.add(runStart)
                    hGutterEnds.add(y)
                }
                runStart = -1
            }
        }
        if (runStart >= 0 && (height - marginY) - runStart >= 2) {
            hGutterStarts.add(runStart)
            hGutterEnds.add(height - marginY)
        }

        val bandTops = ArrayList<Int>()
        val bandBottoms = ArrayList<Int>()
        var currTop = 0
        for (i in hGutterStarts.indices) {
            val gStart = hGutterStarts[i]
            val gEnd = hGutterEnds[i]
            if (gStart - currTop >= minPanelH) {
                bandTops.add(currTop)
                bandBottoms.add(gStart)
            } else if (bandBottoms.isNotEmpty() && gStart > currTop) {
                // Absorb narrow interior sliver into the preceding band so zero text is dropped
                bandBottoms[bandBottoms.lastIndex] = gStart
            }
            currTop = gEnd
        }
        if (height - currTop >= minPanelH) {
            bandTops.add(currTop)
            bandBottoms.add(height)
        } else if (bandBottoms.isNotEmpty()) {
            // Absorb narrow bottom sliver or margin so bottom edge always reaches height
            bandBottoms[bandBottoms.lastIndex] = height
        }
        if (bandTops.isEmpty()) {
            bandTops.add(0)
            bandBottoms.add(height)
        } else {
            // Always cover outer top and bottom edges (0..height)
            bandTops[0] = 0
            bandBottoms[bandBottoms.lastIndex] = height
        }

        // Step 2: Detect uniform vertical gutter runs (>= 2px wide) inside each horizontal band
        val rawPanels = ArrayList<IntArray>()
        for (b in bandTops.indices) {
            val bTop = bandTops[b]
            val bBottom = bandBottoms[b]
            val bandH = bBottom - bTop
            val colSampleStartY = if (bandH >= 25) bTop + (bandH * 0.04f).toInt() else bTop
            val colSampleEndY = if (bandH >= 25) bBottom - (bandH * 0.04f).toInt() else bBottom

            val vGutterStarts = ArrayList<Int>()
            val vGutterEnds = ArrayList<Int>()
            var colRunStart = -1
            for (x in marginX until (width - marginX)) {
                if (isUniformGutterCol(luma, width, x, colSampleStartY, colSampleEndY)) {
                    if (colRunStart < 0) colRunStart = x
                } else if (colRunStart >= 0) {
                    if (x - colRunStart >= 2) {
                        vGutterStarts.add(colRunStart)
                        vGutterEnds.add(x)
                    }
                    colRunStart = -1
                }
            }
            if (colRunStart >= 0 && (width - marginX) - colRunStart >= 2) {
                vGutterStarts.add(colRunStart)
                vGutterEnds.add(width - marginX)
            }

            val bandPanels = ArrayList<IntArray>()
            var currLeft = 0
            for (i in vGutterStarts.indices) {
                val gStart = vGutterStarts[i]
                val gEnd = vGutterEnds[i]
                if (gStart - currLeft >= minPanelW && bandH >= minPanelH) {
                    bandPanels.add(intArrayOf(currLeft, bTop, gStart, bBottom))
                } else if (bandPanels.isNotEmpty() && gStart > currLeft) {
                    // Absorb narrow interior vertical sliver into preceding panel
                    bandPanels[bandPanels.lastIndex][2] = gStart
                }
                currLeft = gEnd
            }
            if (width - currLeft >= minPanelW && bandH >= minPanelH) {
                bandPanels.add(intArrayOf(currLeft, bTop, width, bBottom))
            } else if (bandPanels.isNotEmpty()) {
                // Absorb narrow right sliver or margin so right edge always reaches width
                bandPanels[bandPanels.lastIndex][2] = width
            }
            if (bandPanels.isEmpty()) {
                bandPanels.add(intArrayOf(0, bTop, width, bBottom))
            } else {
                // Always cover outer left and right edges (0..width) for every band
                bandPanels[0][0] = 0
                bandPanels[bandPanels.lastIndex][2] = width
            }
            rawPanels.addAll(bandPanels)
        }

        if (rawPanels.isEmpty()) {
            rawPanels.add(intArrayOf(0, 0, width, height))
        }

        // Step 3: Borderless / huge-panel fallback — subdivide unsplit pages or tall panels into
        // 2-3 overlapping vertical sub-sectors (10% overlap) while keeping crisp 2x2 grids intact.
        val sectors = ArrayList<IntArray>(rawPanels.size + 2)
        val noSplit = rawPanels.size == 1
        for (panel in rawPanels) {
            val pLeft = panel[0]
            val pTop = panel[1]
            val pRight = panel[2]
            val pBottom = panel[3]
            val panelW = pRight - pLeft
            val panelH = pBottom - pTop
            val isHugePanel = panelH > height * 0.52f ||
                (panelH > height * 0.48f && panelW > width * 0.65f)

            if (noSplit || isHugePanel) {
                val desiredSubs = when {
                    panelH > height * 0.72f -> 3
                    panelH > height * 0.35f -> 2
                    else -> 1
                }
                val subCount = if (noSplit) min(desiredSubs, safeMaxSectors) else desiredSubs
                sectors.addAll(
                    subdivideVerticalPanel(
                        left = pLeft,
                        top = pTop,
                        right = pRight,
                        bottom = pBottom,
                        subCount = subCount,
                        overlapFrac = 0.10f
                    )
                )
            } else {
                sectors.add(panel)
            }
        }

        // Keep full-sized sectors and absorb any tiny sliver into its nearest kept sector (zero dropped area)
        val filtered = ArrayList<IntArray>(sectors.size)
        val droppedSlivers = ArrayList<IntArray>()
        for (s in sectors) {
            if ((s[2] - s[0]) >= minPanelW && (s[3] - s[1]) >= minPanelH) {
                filtered.add(s)
            } else {
                droppedSlivers.add(s)
            }
        }
        if (filtered.isEmpty()) {
            filtered.add(intArrayOf(0, 0, width, height))
        } else {
            for (sliver in droppedSlivers) {
                var bestIdx = 0
                var bestUnionArea = Long.MAX_VALUE
                for (i in filtered.indices) {
                    val other = filtered[i]
                    val uL = min(sliver[0], other[0])
                    val uT = min(sliver[1], other[1])
                    val uR = max(sliver[2], other[2])
                    val uB = max(sliver[3], other[3])
                    val uArea = (uR - uL).toLong() * (uB - uT).toLong()
                    if (uArea < bestUnionArea) {
                        bestUnionArea = uArea
                        bestIdx = i
                    }
                }
                val target = filtered[bestIdx]
                target[0] = min(target[0], sliver[0])
                target[1] = min(target[1], sliver[1])
                target[2] = max(target[2], sliver[2])
                target[3] = max(target[3], sliver[3])
            }
        }

        // Clamp total sectors to maxSectors by merging smallest adjacent pair (zero dropped area)
        while (filtered.size > safeMaxSectors) {
            var smallestIdx = 0
            var smallestArea = Long.MAX_VALUE
            for (i in filtered.indices) {
                val s = filtered[i]
                val area = (s[2] - s[0]).toLong() * (s[3] - s[1]).toLong()
                if (area < smallestArea) {
                    smallestArea = area
                    smallestIdx = i
                }
            }
            val target = filtered[smallestIdx]
            var bestNeighbor = -1
            var bestUnionArea = Long.MAX_VALUE
            for (j in filtered.indices) {
                if (j == smallestIdx) continue
                val other = filtered[j]
                val uL = min(target[0], other[0])
                val uT = min(target[1], other[1])
                val uR = max(target[2], other[2])
                val uB = max(target[3], other[3])
                val uArea = (uR - uL).toLong() * (uB - uT).toLong()
                if (uArea < bestUnionArea) {
                    bestUnionArea = uArea
                    bestNeighbor = j
                }
            }
            if (bestNeighbor < 0) break
            val other = filtered[bestNeighbor]
            val merged = intArrayOf(
                min(target[0], other[0]),
                min(target[1], other[1]),
                max(target[2], other[2]),
                max(target[3], other[3])
            )
            val firstIdx = min(smallestIdx, bestNeighbor)
            val secondIdx = max(smallestIdx, bestNeighbor)
            filtered[firstIdx] = merged
            filtered.removeAt(secondIdx)
        }

        // Guarantee 100% outer edge coverage: expand every outer-edge sector to 0 / width / height
        val snapshot = Array(filtered.size) { idx -> filtered[idx].copyOf() }
        for (i in filtered.indices) {
            val s = snapshot[i]
            var hasLeftNeighbor = false
            var hasRightNeighbor = false
            var hasTopNeighbor = false
            var hasBottomNeighbor = false
            for (j in snapshot.indices) {
                if (i == j) continue
                val o = snapshot[j]
                val vertOverlap = min(s[3], o[3]) > max(s[1], o[1])
                if (vertOverlap) {
                    if (o[0] < s[0]) hasLeftNeighbor = true
                    if (o[2] > s[2]) hasRightNeighbor = true
                }
                val horizOverlap = min(s[2], o[2]) > max(s[0], o[0])
                if (horizOverlap) {
                    if (o[1] < s[1]) hasTopNeighbor = true
                    if (o[3] > s[3]) hasBottomNeighbor = true
                }
            }
            val dst = filtered[i]
            if (!hasLeftNeighbor && dst[0] > 0) dst[0] = 0
            if (!hasRightNeighbor && dst[2] < width) dst[2] = width
            if (!hasTopNeighbor && dst[1] > 0) dst[1] = 0
            if (!hasBottomNeighbor && dst[3] < height) dst[3] = height
        }

        // Step 4: Reading-order sector sorting (top-to-bottom bands, RTL for Manga, LTR for HQ)
        if (filtered.size <= 1) return filtered
        val sortedByTop = filtered.sortedBy { it[1] }
        val readingBands = mutableListOf<MutableList<IntArray>>()
        for (box in sortedByTop) {
            val boxTop = box[1]
            val boxBottom = box[3]
            val boxH = (boxBottom - boxTop).coerceAtLeast(1)
            val boxCenterY = (boxTop + boxBottom) / 2
            val targetBand = readingBands.lastOrNull()?.let { band ->
                val bandTop = band.minOf { it[1] }
                val bandBottom = band.maxOf { it[3] }
                val bandH = (bandBottom - bandTop).coerceAtLeast(1)
                val overlap = min(bandBottom, boxBottom) - max(bandTop, boxTop)
                val sameRow = overlap > min(boxH, bandH) * 0.35f ||
                    abs(boxCenterY - (bandTop + bandBottom) / 2) < bandH * 0.45f
                if (sameRow) band else null
            }
            if (targetBand != null) {
                targetBand.add(box)
            } else {
                readingBands.add(mutableListOf(box))
            }
        }

        return readingBands.flatMap { band ->
            when (mode) {
                DetectedComicMode.MANGA_RTL -> band.sortedByDescending { (it[0] + it[2]) / 2 }
                DetectedComicMode.WESTERN_LTR -> band.sortedBy { (it[0] + it[2]) / 2 }
            }
        }
    }

    /**
     * Fast Bitmap wrapper for detectPanelsOrSectorsFromLuma: downsamples bitmap by 4x
     * (or 2x if width < 480) into a compact 1-byte luma buffer using bulk row getPixels,
     * detects comic panels or borderless sectors in natural reading order, maps rects back
     * to bitmap coordinates with +12px clamped overlap padding on interior borders, and falls
     * back to 1x3 horizontal strips if detection returns empty.
     */
    fun detectComicPanelsOrSectors(
        bitmap: Bitmap,
        mode: DetectedComicMode,
        maxSectors: Int = 6
    ): List<Rect> {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0) return emptyList()

        val safeMaxSectors = maxSectors.coerceAtLeast(1)
        val step = if (width < 480) 2 else 4
        val dsW = width / step
        val dsH = height / step

        val boxes = if (dsW >= 16 && dsH >= 16) {
            val luma = ByteArray(dsW * dsH)
            val rowPixels = IntArray(width)
            val halfStep = step / 2
            for (dy in 0 until dsH) {
                val srcY = (dy * step + halfStep).coerceIn(0, height - 1)
                bitmap.getPixels(rowPixels, 0, width, 0, srcY, width, 1)
                val dstRowOffset = dy * dsW
                for (dx in 0 until dsW) {
                    val srcX = (dx * step + halfStep).coerceIn(0, width - 1)
                    val px = rowPixels[srcX]
                    val r = (px shr 16) and 0xFF
                    val g = (px shr 8) and 0xFF
                    val b = px and 0xFF
                    luma[dstRowOffset + dx] = ((r * 77 + g * 150 + b * 29) shr 8).toByte()
                }
            }
            detectPanelsOrSectorsFromLuma(
                luma = luma,
                width = dsW,
                height = dsH,
                mode = mode,
                maxSectors = safeMaxSectors
            )
        } else {
            emptyList()
        }

        if (boxes.isEmpty()) {
            val fallbackRows = min(3, safeMaxSectors)
            return buildOverlappingTiles(
                width = width,
                height = height,
                cols = 1,
                rows = fallbackRows,
                overlapFrac = 0.12f
            ).map { tile -> Rect(tile[0], tile[1], tile[2], tile[3]) }
        }

        val pad = 12
        val result = ArrayList<Rect>(boxes.size)
        for (b in boxes) {
            val rawLeft = if (b[0] <= 0) 0 else b[0] * step - pad
            val rawTop = if (b[1] <= 0) 0 else b[1] * step - pad
            val rawRight = if (b[2] >= dsW) width else b[2] * step + pad
            val rawBottom = if (b[3] >= dsH) height else b[3] * step + pad
            val left = rawLeft.coerceIn(0, width - 1)
            val top = rawTop.coerceIn(0, height - 1)
            val right = rawRight.coerceIn(left + 1, width)
            val bottom = rawBottom.coerceIn(top + 1, height)
            result.add(Rect(left, top, right, bottom))
        }
        return result
    }

    internal fun luminance(color: Int): Int {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (r * 77 + g * 150 + b * 29) shr 8
    }
}
