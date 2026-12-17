package com.hqtranslate.app

import com.hqtranslate.app.core.LayeredScanPlanner
import com.hqtranslate.app.core.OcrTextRepair
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LayeredScanAndRepairTest {

    @Test
    fun repairFixesTinyTextErrors() {
        assertEquals("AND THEN", OcrTextRepair.repair("= AND THEN"))
        assertEquals("QUICKLY NOW!", OcrTextRepair.repair("QU1CKLY N0W!"))
        assertEquals("SERIOUSLY, YOU DON'T HAVE TO DO THAT", OcrTextRepair.repair(".SER1OUSLY, Y0U DON T HAVE T0 D0 TIIAT"))
        assertEquals("GO TAKE A BATH, HIROKI", OcrTextRepair.repair("G0 TAKE A BATH, HIROKI"))
        assertEquals("YOU'RE LATE", OcrTextRepair.repair("YOU RE LATE"))
        assertEquals("I MEAN IT", OcrTextRepair.repair("I MEAN IT"))
    }

    @Test
    fun repairNeverTouchesRealNumbers() {
        assertEquals("100% IN 24 HOURS", OcrTextRepair.repair("100% IN 24 HOURS"))
        assertEquals("THE 3rd TIME, 2x FASTER", OcrTextRepair.repair("THE 3rd TIME, 2x FASTER"))
    }

    @Test
    fun grid2x3CoversWholePageWithOverlap() {
        val cells = LayeredScanPlanner.gridCells(1080, 1920)
        assertEquals(6, cells.size)
        assertTrue(cells.any { it[0] == 0 && it[1] == 0 })
        assertTrue(cells.any { it[2] == 1080 && it[3] == 1920 })
        // neighbours overlap so words on seams are never cut
        assertTrue(cells[0][2] > cells[1][0])
    }

    @Test
    fun mosaicPackingRespectsLimitsAndGutters() {
        val sizes = List(12) { intArrayOf(300, 90) }
        val packed = LayeredScanPlanner.packMosaic(sizes)
        val dims = packed.last()
        assertTrue(dims[0] <= 1280 && dims[1] <= 1280)
        val placed = packed.dropLast(1).filter { it[0] >= 0 }
        assertEquals(12, placed.size)
        for (i in placed.indices) for (j in i + 1 until placed.size) {
            val a = placed[i]; val b = placed[j]
            val overlap = a[0] < b[0] + 300 && b[0] < a[0] + 300 && a[1] < b[1] + 90 && b[1] < a[1] + 90
            assertTrue(!overlap)
        }
    }

    @Test
    fun haloAndPriorityPutNearbyCandidatesFirst() {
        val found = listOf(intArrayOf(100, 100, 300, 160))
        val halos = LayeredScanPlanner.haloRegions(found, 1080, 1920)
        val nearby = intArrayOf(320, 170, 420, 200, 0)
        val far = intArrayOf(500, 900, 600, 930, 0)
        val covered = intArrayOf(110, 105, 290, 155, 0)
        val ordered = LayeredScanPlanner.prioritizeCandidates(listOf(far, covered, nearby), halos, found, 1080, 1920)
        assertEquals(2, ordered.size)
        assertTrue(ordered[0] === nearby)
    }

    @Test
    fun lumaCandidateFinderSpotsWhiteBubbleOnGreyArt() {
        val w = 120; val h = 120
        val luma = IntArray(w * h) { 128 }
        for (y in 30 until 60) for (x in 30 until 90) {
            luma[y * w + x] = if ((x + y) % 7 == 0) 20 else 250
        }
        val c = LayeredScanPlanner.findCandidatesFromLuma(luma, w, h)
        assertTrue(c.any { it[4] == 0 && it[0] <= 32 && it[2] >= 88 })
    }
}
