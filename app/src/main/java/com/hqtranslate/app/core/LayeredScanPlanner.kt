package com.hqtranslate.app.core

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-logic planner for the 4-layer progressive scan (validated by the hard 1080x1920 benchmark):
 * - Layer 1: fast panels/sectors (handled by the service, shown immediately).
 * - Layer 2: halo regions around text already found plus adaptive bright-bubble / dark-box candidates.
 * - Layer 3: remaining small candidates zoomed and packed into ONE mosaic atlas (one extra OCR call).
 * - Layer 4 (last resort): 2x3 grid cells with upscaling (2x3 beat 3x4, 4x4, 5x4, 6x8, 20x20, 40x40).
 * All rectangles are IntArray of left, top, right, bottom so this stays unit-testable on the JVM.
 */
object LayeredScanPlanner {

    const val GRID_COLS = 2
    const val GRID_ROWS = 3
    const val MAX_LAYER2_CANDIDATES = 8
    const val MAX_MOSAIC_CROPS = 12
    const val MOSAIC_MAX_DIM_PX = 1280
    const val MOSAIC_GUTTER_PX = 32

    /** Splits the page into a GRID_COLS x GRID_ROWS grid with proportional overlap so no word is cut. */
    fun gridCells(
        width: Int,
        height: Int,
        cols: Int = GRID_COLS,
        rows: Int = GRID_ROWS,
        overlapRatio: Float = 0.14f
    ): List<IntArray> {
        if (width < 2 || height < 2) return emptyList()
        val cw = width.toFloat() / cols
        val ch = height.toFloat() / rows
        val ovX = max(8, (cw * overlapRatio).toInt())
        val ovY = max(8, (ch * overlapRatio).toInt())
        val out = ArrayList<IntArray>(cols * rows)
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                out.add(
                    intArrayOf(
                        max(0, (c * cw).toInt() - ovX),
                        max(0, (r * ch).toInt() - ovY),
                        min(width, ((c + 1) * cw).toInt() + ovX),
                        min(height, ((r + 1) * ch).toInt() + ovY)
                    )
                )
            }
        }
        return out
    }

    /** Expands every found text box by haloPx (clamped) and merges overlapping halos. */
    fun haloRegions(found: List<IntArray>, width: Int, height: Int, haloPx: Int = 150): List<IntArray> {
        val halos = found.map {
            intArrayOf(
                max(0, it[0] - haloPx),
                max(0, it[1] - haloPx),
                min(width, it[2] + haloPx),
                min(height, it[3] + haloPx)
            )
        }
        return mergeOverlapping(halos, 8)
    }

    fun mergeOverlapping(boxes: List<IntArray>, pad: Int): List<IntArray> {
        var merged = boxes.map { it.copyOf() }.toMutableList()
        var changed = true
        while (changed) {
            changed = false
            val out = ArrayList<IntArray>()
            val used = BooleanArray(merged.size)
            for (i in merged.indices) {
                if (used[i]) continue
                val a = merged[i].copyOf()
                used[i] = true
                for (j in i + 1 until merged.size) {
                    if (used[j]) continue
                    val b = merged[j]
                    if (a[0] - pad <= b[2] && a[2] + pad >= b[0] && a[1] - pad <= b[3] && a[3] + pad >= b[1]) {
                        a[0] = min(a[0], b[0]); a[1] = min(a[1], b[1])
                        a[2] = max(a[2], b[2]); a[3] = max(a[3], b[3])
                        used[j] = true
                        changed = true
                    }
                }
                out.add(a)
            }
            merged = out
        }
        return merged
    }

    fun intersects(a: IntArray, b: IntArray): Boolean =
        a[0] < b[2] && a[2] > b[0] && a[1] < b[3] && a[3] > b[1]

    /** Fraction of box covered by the union-approximation (sum of clipped intersections, capped at 1). */
    fun coveredFraction(box: IntArray, others: List<IntArray>): Float {
        val area = ((box[2] - box[0]).toLong() * (box[3] - box[1])).coerceAtLeast(1L)
        var covered = 0L
        for (o in others) {
            val w = min(box[2], o[2]) - max(box[0], o[0])
            val h = min(box[3], o[3]) - max(box[1], o[1])
            if (w > 0 && h > 0) covered += w.toLong() * h
        }
        return (covered.toFloat() / area).coerceAtMost(1f)
    }

    /**
     * Adaptive bubble finder on a downscaled luma grid (lumaW x lumaH):
     * - bright cells (adaptive threshold from the 90th percentile, works on off-white scans) with ink
     *   strokes and few midtones mark speech-bubble interiors (shaded art has many midtones);
     * - dark cells with bright strokes mark white-on-dark narration boxes.
     * Returns candidates in luma coordinates as left, top, right, bottom, isDark(0/1).
     */
    fun findCandidatesFromLuma(luma: IntArray, lumaW: Int, lumaH: Int, cell: Int = 6): List<IntArray> {
        if (lumaW < cell * 2 || lumaH < cell * 2 || luma.size < lumaW * lumaH) return emptyList()
        val hist = IntArray(256)
        for (i in 0 until lumaW * lumaH) hist[luma[i].coerceIn(0, 255)]++
        var acc = 0
        var p90 = 220
        val target = lumaW * lumaH * 0.90f
        for (v in 0 until 256) {
            acc += hist[v]
            if (acc >= target) { p90 = v; break }
        }
        val brightThr = (p90 - 15).coerceIn(190, 238)

        val gw = lumaW / cell
        val gh = lumaH / cell
        val bright = BooleanArray(gw * gh)
        val dark = BooleanArray(gw * gh)
        val tot = cell * cell
        for (gy in 0 until gh) {
            for (gx in 0 until gw) {
                var b = 0; var d = 0; var m = 0
                for (yy in gy * cell until (gy + 1) * cell) {
                    val row = yy * lumaW
                    for (xx in gx * cell until (gx + 1) * cell) {
                        val v = luma[row + xx]
                        if (v >= brightThr) b++ else if (v <= 70) d++ else m++
                    }
                }
                val idx = gy * gw + gx
                if (b >= tot * 0.38f && d >= 1 && m <= tot * 0.45f) bright[idx] = true
                else if (d >= tot * 0.42f && b >= 2 && m <= tot * 0.40f) dark[idx] = true
            }
        }
        return components(bright, gw, gh, cell, lumaW, lumaH, 0) + components(dark, gw, gh, cell, lumaW, lumaH, 1)
    }

    private fun components(
        mask: BooleanArray, gw: Int, gh: Int, cell: Int, lumaW: Int, lumaH: Int, darkFlag: Int
    ): List<IntArray> {
        val visited = BooleanArray(mask.size)
        val out = ArrayList<IntArray>()
        val stack = IntArray(mask.size)
        for (start in mask.indices) {
            if (!mask[start] || visited[start]) continue
            var sp = 0
            stack[sp++] = start
            visited[start] = true
            var minX = start % gw; var maxX = minX
            var minY = start / gw; var maxY = minY
            while (sp > 0) {
                val cur = stack[--sp]
                val cx = cur % gw
                val cy = cur / gw
                minX = min(minX, cx); maxX = max(maxX, cx)
                minY = min(minY, cy); maxY = max(maxY, cy)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = cx + dx; val ny = cy + dy
                    if (nx in 0 until gw && ny in 0 until gh) {
                        val n = ny * gw + nx
                        if (mask[n] && !visited[n]) { visited[n] = true; stack[sp++] = n }
                    }
                }
            }
            val l = max(0, minX * cell - 2)
            val t = max(0, minY * cell - 2)
            val r = min(lumaW, (maxX + 1) * cell + 2)
            val b = min(lumaH, (maxY + 1) * cell + 2)
            val bw = r - l
            val bh = b - t
            if (bw >= 12 && bh >= 6 && bw <= lumaW * 3 / 4 && bh <= lumaH * 45 / 100) {
                out.add(intArrayOf(l, t, r, b, darkFlag))
            }
        }
        return out
    }

    /** Bitmap wrapper: samples a 360px-wide luma grid and maps candidates back to bitmap coordinates. */
    fun findAdaptiveCandidates(bitmap: Bitmap): List<IntArray> {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 24 || h < 24) return emptyList()
        val sw = min(360, w)
        val scale = w.toFloat() / sw
        val sh = max(12, (h / scale).toInt())
        val small = Bitmap.createScaledBitmap(bitmap, sw, sh, true)
        try {
            val px = IntArray(sw * sh)
            small.getPixels(px, 0, sw, 0, 0, sw, sh)
            val luma = IntArray(px.size)
            for (i in px.indices) {
                val p = px[i]
                luma[i] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
            }
            val pad = (10 * scale).toInt()
            return findCandidatesFromLuma(luma, sw, sh).map {
                intArrayOf(
                    max(0, (it[0] * scale).toInt() - pad),
                    max(0, (it[1] * scale).toInt() - pad),
                    min(w, (it[2] * scale).toInt() + pad),
                    min(h, (it[3] * scale).toInt() + pad),
                    it[4]
                )
            }
        } finally {
            if (small !== bitmap && !small.isRecycled) small.recycle()
        }
    }

    /**
     * Orders candidates: halo hits and dark boxes first (tier 0), page edges next (tier 1), rest last,
     * skipping anything already at least 60% covered by found text.
     */
    fun prioritizeCandidates(
        candidates: List<IntArray>,
        halos: List<IntArray>,
        found: List<IntArray>,
        width: Int,
        height: Int
    ): List<IntArray> {
        val edgeX = max(60, width / 7)
        val edgeY = max(60, height / 16)
        return candidates
            .filter { coveredFraction(it, found) < 0.6f }
            .sortedWith(compareBy({ c ->
                val inHalo = halos.any { intersects(it, c) }
                val isDark = c.size > 4 && c[4] == 1
                val nearEdge = c[0] < edgeX || c[2] > width - edgeX || c[1] < edgeY || c[3] > height - edgeY
                if (inHalo || isDark) 0 else if (nearEdge) 1 else 2
            }, { c -> (c[2] - c[0]).toLong() * (c[3] - c[1]) }))
    }

    /** Zoom factor for a mosaic crop: tiny lines get 3x, small 2.5x, otherwise 1.8x. */
    fun mosaicScaleFor(cropHeight: Int): Float = when {
        cropHeight < 48 -> 3.0f
        cropHeight < 90 -> 2.5f
        else -> 1.8f
    }

    /**
     * Shelf-packs crop sizes (width, height) into an atlas no wider than maxWidth with gutters.
     * Returns placements as x, y per input index (x = -1 when the crop did not fit in maxHeight),
     * plus the final atlas width and height as the last element.
     */
    fun packMosaic(
        sizes: List<IntArray>,
        maxWidth: Int = MOSAIC_MAX_DIM_PX,
        maxHeight: Int = MOSAIC_MAX_DIM_PX,
        gutter: Int = MOSAIC_GUTTER_PX
    ): List<IntArray> {
        val order = sizes.indices.sortedByDescending { sizes[it][1] }
        val placements = Array(sizes.size) { intArrayOf(-1, -1) }
        var x = gutter
        var y = gutter
        var rowH = 0
        var usedW = gutter
        var usedH = gutter
        for (i in order) {
            val w = sizes[i][0]
            val h = sizes[i][1]
            if (w + 2 * gutter > maxWidth) continue
            if (x + w + gutter > maxWidth && x > gutter) {
                x = gutter
                y += rowH + gutter
                rowH = 0
            }
            if (y + h + gutter > maxHeight) continue
            placements[i] = intArrayOf(x, y)
            x += w + gutter
            usedW = max(usedW, x)
            rowH = max(rowH, h)
            usedH = max(usedH, y + h + gutter)
        }
        return placements.toList() + listOf(intArrayOf(usedW.coerceAtLeast(64), usedH.coerceAtLeast(64)))
    }
}
