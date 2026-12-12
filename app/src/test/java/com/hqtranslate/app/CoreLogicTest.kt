package com.hqtranslate.app

import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ImageAnalysis
import com.hqtranslate.app.core.ScanZone
import com.hqtranslate.app.core.SfxFilter
import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.data.PhraseCacheRepository
import com.hqtranslate.app.translation.FastOfflineTranslator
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
        assertTrue(SfxFilter.isLikelySfx("あ"))
        // Real dialogue in EN / ES / JA / KO must be preserved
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
}

