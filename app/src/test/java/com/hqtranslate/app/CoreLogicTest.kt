package com.hqtranslate.app

import android.content.ComponentCallbacks2
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ImageAnalysis
import com.hqtranslate.app.core.ScanZone
import com.hqtranslate.app.core.SfxFilter
import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.data.PhraseCacheRepository
import com.hqtranslate.app.memory.RamManager
import com.hqtranslate.app.translation.FastOfflineTranslator
import com.hqtranslate.app.translation.MiniLlmRevisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicTest {

    @Test
    fun dHashDetectsIdenticalAndDifferentGrids() {
        val gridA = IntArray(72) { idx -> (idx * 3) % 255 }
        val gridB = gridA.copyOf()
        val gridDifferent = IntArray(72) { idx -> 255 - ((idx * 7) % 255) }

        val hashA = ImageAnalysis.computeDHashFromGrid(gridA)
        val hashB = ImageAnalysis.computeDHashFromGrid(gridB)
        val hashDiff = ImageAnalysis.computeDHashFromGrid(gridDifferent)

        assertTrue(ImageAnalysis.areScreensSame(hashA, hashB))
        assertFalse(ImageAnalysis.areScreensSame(hashA, hashDiff))
    }

    @Test
    fun colorRatioClassifiesMangaVsWesternHq() {
        assertEquals(DetectedComicMode.MANGA_RTL, ImageAnalysis.classifyColorRatio(0.02f))
        assertEquals(DetectedComicMode.WESTERN_LTR, ImageAnalysis.classifyColorRatio(0.35f))
    }

    @Test
    fun sfxFilterCatchesSoundEffectsAndPreservesDialogue() {
        // English SFX & noise
        assertTrue(SfxFilter.isLikelySfx("BOOM!"))
        assertTrue(SfxFilter.isLikelySfx("WHOOOOSH!!"))
        assertTrue(SfxFilter.isLikelySfx("CRACK"))
        assertTrue(SfxFilter.isLikelySfx("12"))
        // Spanish, Japanese & Korean standalone SFX / noise (Ideia 8)
        assertTrue(SfxFilter.isLikelySfx("¡BAM!"))
        assertTrue(SfxFilter.isLikelySfx("¡BOOM!"))
        assertTrue(SfxFilter.isLikelySfx("¡PUM!"))
        assertTrue(SfxFilter.isLikelySfx("ゴゴゴ"))
        assertTrue(SfxFilter.isLikelySfx("ドン！"))
        assertTrue(SfxFilter.isLikelySfx("쾅!"))
        assertTrue(SfxFilter.isLikelySfx("두근두근"))
        assertTrue(SfxFilter.isLikelySfx("。"))
        assertTrue(SfxFilter.isLikelySfx("a"))
        // Real dialogue in EN / ES / JA / KO must be preserved (including 1-char CJK/Hangul)
        assertFalse(SfxFilter.isLikelySfx("あ"))
        assertFalse(SfxFilter.isLikelySfx("何？"))
        assertFalse(SfxFilter.isLikelySfx("왜?"))
        assertFalse(SfxFilter.isLikelySfx("DROP"))
        assertFalse(SfxFilter.isLikelySfx("STEP"))
        assertFalse(SfxFilter.isLikelySfx("We need to get out of here now!"))
        assertFalse(SfxFilter.isLikelySfx("Wait for me!"))
        assertFalse(SfxFilter.isLikelySfx("¡Tenemos que salir de aquí ahora!"))
        assertFalse(SfxFilter.isLikelySfx("ここから逃げないと！"))
        assertFalse(SfxFilter.isLikelySfx("여기서 빨리 나가야 해!"))
    }

    @Test
    fun glossaryProtectsAndRestoresCharacterNames() {
        val translator = FastOfflineTranslator()
        val glossary = listOf(
            GlossaryEntry("1", "Quirk", "Individualidade", GenderHint.FEMININO, keepOriginal = false),
            GlossaryEntry("2", "Luffy", "Luffy", GenderHint.MASCULINO, keepOriginal = true)
        )
        val (protectedText, map) = translator.protectGlossaryTerms(
            "Luffy used his Quirk to save them!",
            glossary
        )
        assertFalse(protectedText.contains("Quirk"))
        assertFalse(protectedText.contains("Luffy"))
        val restored = translator.restoreGlossaryTerms(protectedText, map)
        assertTrue(restored.contains("Luffy"))
        assertTrue(restored.contains("Individualidade"))
    }

    @Test
    fun scanCropBoundsTrimsMarginsAndSplitsTopBottom() {
        val full = ImageAnalysis.computeScanCropBounds(540, 1200, ScanZone.FULL, trimMarginPercent = 10)
        assertEquals(0, full[0])
        assertEquals(120, full[1])
        assertEquals(540, full[2])
        assertEquals(1080, full[3])

        val topHalf = ImageAnalysis.computeScanCropBounds(540, 1200, ScanZone.TOP_HALF, trimMarginPercent = 10)
        val bottomHalf = ImageAnalysis.computeScanCropBounds(540, 1200, ScanZone.BOTTOM_HALF, trimMarginPercent = 10)

        assertEquals(120, topHalf[1])
        assertTrue(topHalf[3] < 700)
        assertTrue(bottomHalf[1] > 500)
        assertEquals(1080, bottomHalf[3])
    }

    @Test
    fun lumaSpreadDistinguishesSolidBubbleFromBusyArtwork() {
        // Empty and single-sample edge cases
        assertEquals(0f, ImageAnalysis.computeLumaSpread(intArrayOf()), 0.001f)
        assertEquals(0f, ImageAnalysis.computeLumaSpread(intArrayOf(240)), 0.001f)

        // Uniform white speech bubble border -> zero spread
        val uniformWhite = IntArray(36) { 248 }
        assertEquals(0f, ImageAnalysis.computeLumaSpread(uniformWhite), 0.001f)

        // Slight halftone/compression noise inside a solid bubble -> well below floating-on-art threshold (34f)
        val slightlyNoisyBubble = IntArray(36) { idx -> if (idx % 2 == 0) 238 else 246 }
        val quietSpread = ImageAnalysis.computeLumaSpread(slightlyNoisyBubble)
        assertTrue("Expected low spread for solid bubble, got $quietSpread", quietSpread < 10f)

        // Busy comic artwork behind floating text (alternating dark ink lines and bright highlights) -> > 34f
        val busyArtwork = IntArray(36) { idx -> if (idx % 2 == 0) 25 else 225 }
        val busySpread = ImageAnalysis.computeLumaSpread(busyArtwork)
        assertTrue("Expected high spread (> 34f) for busy artwork, got $busySpread", busySpread > 34f)
        assertEquals(100f, busySpread, 0.01f)
    }

    @Test
    fun stretchContrastLumaMapsRangeAndClampsSafely() {
        // Maps [minLuma..maxLuma] linearly into [0..255]
        assertEquals(0, ImageAnalysis.stretchContrastLuma(40, minLuma = 40, maxLuma = 200))
        assertEquals(255, ImageAnalysis.stretchContrastLuma(200, minLuma = 40, maxLuma = 200))
        assertEquals(127, ImageAnalysis.stretchContrastLuma(120, minLuma = 40, maxLuma = 200))

        // Values outside [minLuma..maxLuma] clamp cleanly to [0..255]
        assertEquals(0, ImageAnalysis.stretchContrastLuma(10, minLuma = 40, maxLuma = 200))
        assertEquals(255, ImageAnalysis.stretchContrastLuma(245, minLuma = 40, maxLuma = 200))
        assertEquals(0, ImageAnalysis.stretchContrastLuma(-50, minLuma = 40, maxLuma = 200))
        assertEquals(255, ImageAnalysis.stretchContrastLuma(300, minLuma = 40, maxLuma = 200))

        // Degenerate or inverted range falls back to clamped input luma without dividing by zero
        assertEquals(128, ImageAnalysis.stretchContrastLuma(128, minLuma = 128, maxLuma = 128))
        assertEquals(90, ImageAnalysis.stretchContrastLuma(90, minLuma = 200, maxLuma = 100))
        assertEquals(255, ImageAnalysis.stretchContrastLuma(400, minLuma = 100, maxLuma = 100))
    }

    @Test
    fun targetLupaCropBoundsCentersAndClampsInsideScreen() {
        val width = 540
        val height = 1200
        val expectedW = (width * 0.55f).toInt() // 297
        val expectedH = (height * 0.26f).toInt() // 312

        // Centered drop
        val center = ImageAnalysis.computeTargetLupaCropBounds(width, height, centerX = 270, centerY = 600)
        assertEquals(expectedW, center[2] - center[0])
        assertEquals(expectedH, center[3] - center[1])
        assertEquals(270, (center[0] + center[2]) / 2)
        assertEquals(600, (center[1] + center[3]) / 2)

        // Top-left corner drop clamps to (0, 0) while preserving crop dimensions
        val topLeft = ImageAnalysis.computeTargetLupaCropBounds(width, height, centerX = 10, centerY = 15)
        assertEquals(0, topLeft[0])
        assertEquals(0, topLeft[1])
        assertEquals(expectedW, topLeft[2])
        assertEquals(expectedH, topLeft[3])

        // Bottom-right corner drop clamps to (width, height) while preserving crop dimensions
        val bottomRight = ImageAnalysis.computeTargetLupaCropBounds(width, height, centerX = 535, centerY = 1190)
        assertEquals(width - expectedW, bottomRight[0])
        assertEquals(height - expectedH, bottomRight[1])
        assertEquals(width, bottomRight[2])
        assertEquals(height, bottomRight[3])

        // Negative / out-of-bounds coordinates remain strictly inside [0..width, 0..height]
        val outOfBounds = ImageAnalysis.computeTargetLupaCropBounds(width, height, centerX = -200, centerY = 9999)
        assertEquals(0, outOfBounds[0])
        assertEquals(height - expectedH, outOfBounds[1])
        assertEquals(expectedW, outOfBounds[2])
        assertEquals(height, outOfBounds[3])
    }

    @Test
    fun phraseCacheNormalizesLookupKeysConsistently() {
        val keyA = PhraseCacheRepository.normalizeKey("EN", "  Hold   on,   wait!  ")
        val keyB = PhraseCacheRepository.normalizeKey("en", "hold on, wait!")
        val keyEs = PhraseCacheRepository.normalizeKey("es", "hold on, wait!")

        assertEquals("en|hold on, wait!", keyA)
        assertEquals(keyA, keyB)
        assertFalse(keyA == keyEs)
    }

    @Test
    fun scriptLanguageHeuristicDetectsJapaneseAndKorean() {
        val translator = FastOfflineTranslator()
        assertEquals("ja", translator.detectScriptLanguage("ちょっと待って！"))
        assertEquals("ja", translator.detectScriptLanguage("漢字のテスト"))
        assertEquals("ko", translator.detectScriptLanguage("잠깐만 기다려!"))
        assertNull(translator.detectScriptLanguage("Hold on a second!"))
        assertNull(translator.detectScriptLanguage("¡Espera un segundo!"))
    }

    @Test
    fun cleanComicOcrTextRejoinsHyphenatedLineBreaksAndPreservesCompounds() {
        assertEquals("incredible", ImageAnalysis.cleanComicOcrText("in-\ncredible"))
        assertEquals("something", ImageAnalysis.cleanComicOcrText("some-\n thing"))
        assertEquals("well-known", ImageAnalysis.cleanComicOcrText("well-known"))
        assertEquals("tomorrow", ImageAnalysis.cleanComicOcrText("to\u2010\nmorrow"))

        // Additional comic lettering cases: CRLF, uppercase, Unicode soft/non-breaking/en-dash hyphens, whitespace
        assertEquals("INCREDIBLE", ImageAnalysis.cleanComicOcrText("IN-\r\nCREDIBLE"))
        assertEquals("complete", ImageAnalysis.cleanComicOcrText("com\u00AD\nplete"))
        assertEquals("disappear", ImageAnalysis.cleanComicOcrText("dis\u2013\nappear"))
        assertEquals("re-enter", ImageAnalysis.cleanComicOcrText("re-enter"))
        assertEquals(
            "This is an incredible well-known hero!",
            ImageAnalysis.cleanComicOcrText("  This is an in-\ncredible\n  well-known   hero!  ")
        )
        assertEquals("", ImageAnalysis.cleanComicOcrText("   \n\t  "))
    }

    @Test
    fun buildOverlappingTilesProducesOrderedOverlappingFullCoverage2x3Grid() {
        val width = 1080
        val height = 2400
        val tiles = ImageAnalysis.buildOverlappingTiles(
            width = width,
            height = height,
            cols = 2,
            rows = 3,
            overlapFrac = 0.14f
        )

        // 2x3 = 6 tiles
        assertEquals(6, tiles.size)

        // Every tile is strictly within [0..width, 0..height] with positive dimensions
        for (tile in tiles) {
            assertEquals(4, tile.size)
            assertTrue("left >= 0", tile[0] >= 0)
            assertTrue("top >= 0", tile[1] >= 0)
            assertTrue("right <= width", tile[2] <= width)
            assertTrue("bottom <= height", tile[3] <= height)
            assertTrue("right > left", tile[2] > tile[0])
            assertTrue("bottom > top", tile[3] > tile[1])
        }

        // Top-to-bottom row ordering: rows 0, 1, 2
        val row0 = tiles.subList(0, 2)
        val row1 = tiles.subList(2, 4)
        val row2 = tiles.subList(4, 6)

        assertEquals(row0[0][1], row0[1][1])
        assertEquals(row0[0][3], row0[1][3])
        assertEquals(row1[0][1], row1[1][1])
        assertEquals(row1[0][3], row1[1][3])
        assertEquals(row2[0][1], row2[1][1])
        assertEquals(row2[0][3], row2[1][3])

        assertTrue("row0 top < row1 top", row0[0][1] < row1[0][1])
        assertTrue("row1 top < row2 top", row1[0][1] < row2[0][1])
        assertTrue("row0 bottom < row1 bottom", row0[0][3] < row1[0][3])
        assertTrue("row1 bottom < row2 bottom", row1[0][3] < row2[0][3])

        // Left-to-right column ordering and horizontal overlap between adjacent tiles in each row
        for (row in listOf(row0, row1, row2)) {
            val leftTile = row[0]
            val rightTile = row[1]
            assertEquals(0, leftTile[0])
            assertEquals(width, rightTile[2])
            assertTrue("left tile starts before right tile", leftTile[0] < rightTile[0])
            assertTrue(
                "adjacent columns must overlap horizontally",
                leftTile[2] > rightTile[0]
            )
        }

        // Vertical overlap between adjacent rows
        assertTrue("row0 and row1 must overlap vertically", row0[0][3] > row1[0][1])
        assertTrue("row1 and row2 must overlap vertically", row1[0][3] > row2[0][1])

        // Full width & height coverage
        assertEquals(0, tiles.minOf { it[0] })
        assertEquals(width, tiles.maxOf { it[2] })
        assertEquals(0, tiles.minOf { it[1] })
        assertEquals(height, tiles.maxOf { it[3] })

        // Non-divisible dimensions still cover full width & height cleanly
        val oddTiles = ImageAnalysis.buildOverlappingTiles(width = 1081, height = 2341, cols = 2, rows = 3)
        assertEquals(6, oddTiles.size)
        assertEquals(0, oddTiles.minOf { it[0] })
        assertEquals(1081, oddTiles.maxOf { it[2] })
        assertEquals(0, oddTiles.minOf { it[1] })
        assertEquals(2341, oddTiles.maxOf { it[3] })
    }

    @Test
    fun shouldDeduplicateBoxesDetectsSeamOverlapsAndKeepsDistantBubblesSeparate() {
        // Overlapping seam box (same bubble detected across two overlapping tiles) -> true
        assertTrue(
            ImageAnalysis.shouldDeduplicateBoxes(
                100, 200, 300, 300,
                120, 205, 310, 305
            )
        )

        // Clipped fragment inside a fuller bubble across a tile seam -> true (intersection / minArea == 1.0)
        assertTrue(
            ImageAnalysis.shouldDeduplicateBoxes(
                100, 200, 300, 300,
                100, 200, 180, 290
            )
        )

        // Distant boxes -> false
        assertFalse(
            ImageAnalysis.shouldDeduplicateBoxes(
                50, 50, 200, 150,
                600, 900, 800, 1050
            )
        )

        // Touching edges with zero overlap area -> false
        assertFalse(
            ImageAnalysis.shouldDeduplicateBoxes(
                100, 100, 200, 200,
                200, 100, 300, 200
            )
        )

        // Slight overlap below 0.45 threshold (20x100 = 2000 / 10000 = 0.20) -> false
        assertFalse(
            ImageAnalysis.shouldDeduplicateBoxes(
                100, 100, 200, 200,
                180, 100, 280, 200
            )
        )

        // Exact 0.45 threshold (45x100 = 4500 / 10000 = 0.45) -> true
        assertTrue(
            ImageAnalysis.shouldDeduplicateBoxes(
                100, 100, 200, 200,
                155, 100, 255, 200
            )
        )

        // Degenerate zero-area box -> false
        assertFalse(
            ImageAnalysis.shouldDeduplicateBoxes(
                100, 100, 100, 200,
                100, 100, 200, 200
            )
        )
    }

    @Test
    fun normalizeComicCaseForTranslationConvertsAllCapsAndPreservesPronounsAndPlaceholders() {
        assertEquals(
            "I can't believe you did that! What's next?",
            FastOfflineTranslator.normalizeComicCaseForTranslation(
                "I CAN'T BELIEVE YOU DID THAT! WHAT'S NEXT?"
            )
        )
        assertEquals(
            "I'm going with HQTERM0X! I've got this, I'll win, I'd never quit.",
            FastOfflineTranslator.normalizeComicCaseForTranslation(
                "I'M GOING WITH HQTERM0X! I'VE GOT THIS, I'LL WIN, I'D NEVER QUIT."
            )
        )
        // Normal mixed-case dialogue must remain untouched
        val mixedCase = "Wait for Peter Parker at New York HQ!"
        assertEquals(
            mixedCase,
            FastOfflineTranslator.normalizeComicCaseForTranslation(mixedCase)
        )
        // Tolerant glossary placeholder restoration with injected spaces
        val translator = FastOfflineTranslator()
        assertEquals(
            "O Luffy usou Individualidade!",
            translator.restoreGlossaryTerms(
                "O HQTERM 0 X usou hq term 1 x!",
                mapOf("HQTERM0X" to "Luffy", "HQTERM1X" to "Individualidade")
            )
        )
    }

    @Test
    fun cleanComicOcrTextRejoinsAllCapsHyphenSpaceAndKeepsTightCompounds() {
        assertEquals("IMPOSSIBLE", ImageAnalysis.cleanComicOcrText("IMPOS- SIBLE"))
        assertEquals("UNBELIEVABLE", ImageAnalysis.cleanComicOcrText("UNBELIEV-\tABLE"))
        assertEquals("SPIDER-MAN", ImageAnalysis.cleanComicOcrText("SPIDER-MAN"))
        assertEquals(
            "THAT'S IMPOSSIBLE, SPIDER-MAN!",
            ImageAnalysis.cleanComicOcrText("THAT'S IMPOS- SIBLE, SPIDER-MAN!")
        )
    }

    @Test
    fun sfxFilterKeepsSingleCharCjkHangulAndEnglishImperativesWhileFilteringBoom() {
        // 1-char CJK / Hangul utterances must be preserved
        assertFalse(SfxFilter.isLikelySfx("何？"))
        assertFalse(SfxFilter.isLikelySfx("誰？"))
        assertFalse(SfxFilter.isLikelySfx("왜?"))
        assertFalse(SfxFilter.isLikelySfx("뭐?"))
        assertFalse(SfxFilter.isLikelySfx("응!"))

        // Valid English comic imperatives must be preserved
        assertFalse(SfxFilter.isLikelySfx("DROP"))
        assertFalse(SfxFilter.isLikelySfx("STEP"))
        assertFalse(SfxFilter.isLikelySfx("PUNCH"))
        assertFalse(SfxFilter.isLikelySfx("KICK"))

        // True sound effects must still be filtered
        assertTrue(SfxFilter.isLikelySfx("BOOM!"))
        assertTrue(SfxFilter.isLikelySfx("WHOOOOSH!!"))
    }

    @Test
    fun applyGenderConsistencyFixesArticlesForMasculineAndFeminineGlossaryEntries() {
        val glossary = listOf(
            GlossaryEntry("1", "Naruto", "Naruto", GenderHint.MASCULINO, keepOriginal = true),
            GlossaryEntry("2", "Sakura", "Sakura", GenderHint.FEMININO, keepOriginal = true)
        )

        assertEquals(
            "Eu vi o Naruto treinando com a Sakura!",
            MiniLlmRevisor.applyGenderConsistency(
                "Eu vi a Naruto treinando com o Sakura!",
                glossary
            )
        )
        assertEquals(
            "O golpe do Naruto e a cura da Sakura foram rápidos.",
            MiniLlmRevisor.applyGenderConsistency(
                "O golpe da Naruto e a cura do Sakura foram rápidos.",
                glossary
            )
        )
        assertEquals(
            "Confie no Naruto e na Sakura; tudo foi feito pelo Naruto e pela Sakura.",
            MiniLlmRevisor.applyGenderConsistency(
                "Confie na Naruto e no Sakura; tudo foi feito pela Naruto e pelo Sakura.",
                glossary
            )
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun ramManagerShouldTrimForLevelIgnoresUiHiddenAndTrimsOnRunningLowOrCritical() {
        assertFalse(RamManager.shouldTrimForLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertFalse(RamManager.shouldTrimForLevel(20))
        assertFalse(RamManager.shouldTrimForLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE))

        assertTrue(RamManager.shouldTrimForLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW))
        assertTrue(RamManager.shouldTrimForLevel(10))
        assertTrue(RamManager.shouldTrimForLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL))
        assertTrue(RamManager.shouldTrimForLevel(15))
        assertTrue(RamManager.shouldTrimForLevel(ComponentCallbacks2.TRIM_MEMORY_COMPLETE))
    }

    @Test
    fun buildOverlappingTilesDefaultsToOrdered1x3FullWidthHorizontalStripsWithOverlap() {
        val width = 1080
        val height = 2400
        val strips = ImageAnalysis.buildOverlappingTiles(width = width, height = height)

        // Default 1x3 = 3 full-width horizontal strips
        assertEquals(3, strips.size)

        for (strip in strips) {
            assertEquals(4, strip.size)
            assertEquals(0, strip[0])
            assertEquals(width, strip[2])
            assertTrue("top >= 0", strip[1] >= 0)
            assertTrue("bottom <= height", strip[3] <= height)
            assertTrue("bottom > top", strip[3] > strip[1])
        }

        // Top-to-bottom ordering
        assertEquals(0, strips[0][1])
        assertTrue("strip0 top < strip1 top", strips[0][1] < strips[1][1])
        assertTrue("strip1 top < strip2 top", strips[1][1] < strips[2][1])
        assertTrue("strip0 bottom < strip1 bottom", strips[0][3] < strips[1][3])
        assertTrue("strip1 bottom < strip2 bottom", strips[1][3] < strips[2][3])
        assertEquals(height, strips[2][3])

        // Adjacent strips overlap vertically so bubbles crossing strip boundaries stay whole
        assertTrue("strip0 and strip1 must overlap vertically", strips[0][3] > strips[1][1])
        assertTrue("strip1 and strip2 must overlap vertically", strips[1][3] > strips[2][1])
    }
}
