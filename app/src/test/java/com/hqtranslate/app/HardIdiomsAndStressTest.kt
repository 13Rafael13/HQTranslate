package com.hqtranslate.app

import com.hqtranslate.app.core.ComicOcrEngine
import com.hqtranslate.app.core.CustomWorkArea
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ImageAnalysis
import com.hqtranslate.app.core.PhraseCacheMode
import com.hqtranslate.app.data.UserSettings
import com.hqtranslate.app.overlay.OverlayMaskView
import com.hqtranslate.app.overlay.ShakeGestureTracker
import com.hqtranslate.app.translation.ComicIdiomsDictionary
import com.hqtranslate.app.translation.FastOfflineTranslator
import com.hqtranslate.app.translation.FrequencyLearner
import com.hqtranslate.app.translation.MiniLlmRevisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardIdiomsAndStressTest {

    @Test
    fun mangaPhotoExactPhrasesProduceNaturalPortugueseWithoutSeriosamente() {
        val revisor = MiniLlmRevisor()
        val photoCases = listOf(
            "...SERIOUSLY, YOU DON'T HAVE TO DO THAT" to "...Sério, você não precisa fazer isso",
            ".SERIOUSLY, YOU DON'T HAVE TO DO THAT" to "Sério, você não precisa fazer isso",
            "THAT WAS" to "Aquilo foi",
            "QUICKLY NOW" to "Rápido agora",
            "GO TAKE A BATH, HIROKI" to "Vai tomar banho, Hiroki",
            "AND THEN" to "E então",
            "AREN'T YOU GOING TO SAY GOODBYE? HIROKI" to "Você não vai dar tchau? Hiroki",
            "...BE CAREFUL OF CARS, OKAY" to "...Toma cuidado com os carros, tá?",
            "YOU'RE TIRED FROM CLUB ACTIVITIES, RIGHT" to "Você tá cansado das atividades do clube, né?"
        )

        for ((rawOcr, expectedPt) in photoCases) {
            val cleaned = ImageAnalysis.cleanComicOcrText(rawOcr)
            val dictMatch = ComicIdiomsDictionary.lookupExactPhrase(cleaned)
            assertNotNull("Expected dictionary match for '$cleaned'", dictMatch)

            val revised = revisor.applyComicHeuristicPolish(
                originalEn = cleaned,
                draftPt = dictMatch!!
            )
            assertEquals("Unexpected PT-BR for '$rawOcr'", expectedPt, revised)
            assertFalse(
                "Literal blunder 'Seriosamente' must never appear in '$revised'",
                revised.contains("Seriosamente", ignoreCase = true)
            )
        }

        // Even if ML Kit ever leaked ".Seriosamente, você não tem que fazer isso", Stage 2 revisor cleans it
        val fixedFallback = revisor.applyComicHeuristicPolish(
            originalEn = "...SERIOUSLY, YOU DON'T HAVE TO DO THAT",
            draftPt = "...Seriosamente, você não tem que fazer isso"
        )
        assertFalse(fixedFallback.contains("Seriosamente", ignoreCase = true))
        assertEquals("...Sério, você não precisa fazer isso", fixedFallback)

        // Stray single leading dot OCR noise is stripped while preserving "..."
        assertEquals("SERIOUSLY", ImageAnalysis.cleanComicOcrText(".SERIOUSLY"))
        assertEquals("...SERIOUSLY", ImageAnalysis.cleanComicOcrText("...SERIOUSLY"))
    }

    @Test
    fun hardIdiomsAndEverydayPhrasesMatchAndFixLiteralMistranslations() {
        assertTrue(
            "Dictionary must pack at least 250 expressions, got ${ComicIdiomsDictionary.phraseCount}",
            ComicIdiomsDictionary.phraseCount >= 250
        )

        val exactCases = listOf(
            "How are you?" to "Como você vai?",
            "I'm working right now" to "Tô trabalhando agora",
            "Break a leg!" to "Boa sorte!",
            "It's a piece of cake" to "É moleza",
            "Give me a break" to "Me dá um tempo",
            "My bad" to "Foi mal",
            "I'm beat" to "Tô exausto",
            "Cut it out!" to "Para com isso!",
            "Never mind" to "Deixa pra lá",
            "Are you kidding me?" to "Tá brincando comigo?",
            "No way!" to "Nem pensar!",
            "That was close..." to "Essa foi por pouco..."
        )

        for ((en, expectedPt) in exactCases) {
            val result = ComicIdiomsDictionary.lookupExactPhrase(en)
            assertEquals("Idiom lookup failed for '$en'", expectedPt, result)
        }

        // Layer 2: Literal ML Kit Portuguese mistranslation fixer
        assertEquals(
            "Boa sorte!",
            ComicIdiomsDictionary.fixLiteralPortugueseMistakes("Break a leg!", "Quebrar uma perna!")
        )
        assertEquals(
            "Moleza",
            ComicIdiomsDictionary.fixLiteralPortugueseMistakes("Piece of cake", "Pedaço de bolo")
        )
        assertEquals(
            "É moleza!",
            ComicIdiomsDictionary.fixLiteralPortugueseMistakes("It's a piece of cake!", "É um pedaço de bolo!")
        )
        assertEquals(
            "Sério, me dá um tempo!",
            ComicIdiomsDictionary.fixLiteralPortugueseMistakes(
                "Seriously, give me a break!",
                ".Seriosamente, me dê uma pausa!"
            )
        )
        assertEquals(
            "Deixa pra lá, foi mal.",
            ComicIdiomsDictionary.fixLiteralPortugueseMistakes("Never mind, my bad.", "Nunca se importe, meu mau.")
        )
        assertEquals(
            "Tô exausto.",
            ComicIdiomsDictionary.fixLiteralPortugueseMistakes("I'm beat.", "Eu sou batido.")
        )
        assertEquals(
            "Rápido agora!",
            ComicIdiomsDictionary.fixLiteralPortugueseMistakes("Quickly now!", "Rapidamente agora!")
        )
        assertEquals(
            "Sei lá",
            ComicIdiomsDictionary.fixLiteralPortugueseMistakes("Beats me", "Isso me bate")
        )
        assertEquals(
            "Vai entender",
            ComicIdiomsDictionary.fixLiteralPortugueseMistakes("Go figure", "Vá descobrir")
        )
    }

    @Test
    fun frequencyLearnerEnforces1000LruCapCacheModesNgramsAndAutoDetectsHiroki() {
        val learner = FrequencyLearner(context = null)
        val comic = "Hiroki Slice of Life"

        // 1) Repeated phrase & n-gram promotion + PhraseCacheMode behavior
        val firstObs = learner.recordObservation(comic, "en", "Open the secret gate now")
        assertEquals(1, firstObs.phraseCount)
        assertFalse(firstObs.isRepeatedPhrase)
        assertFalse(firstObs.hasRepeatedNgram)
        assertFalse(learner.shouldSaveToCache(PhraseCacheMode.OFF, firstObs))
        assertFalse(learner.shouldSaveToCache(PhraseCacheMode.SMART_REPEATED, firstObs))
        assertTrue(learner.shouldSaveToCache(PhraseCacheMode.SAVE_ALL, firstObs))

        // Different phrase sharing the 2-word/3-word n-gram "secret gate" promotes via hasRepeatedNgram
        val ngramObs = learner.recordObservation(comic, "en", "Close the secret gate immediately")
        assertEquals(1, ngramObs.phraseCount)
        assertFalse(ngramObs.isRepeatedPhrase)
        assertTrue(ngramObs.hasRepeatedNgram)
        assertFalse(learner.shouldSaveToCache(PhraseCacheMode.OFF, ngramObs))
        assertTrue(learner.shouldSaveToCache(PhraseCacheMode.SMART_REPEATED, ngramObs))
        assertTrue(learner.shouldSaveToCache(PhraseCacheMode.SAVE_ALL, ngramObs))

        // Exact repeated phrase promotes via isRepeatedPhrase
        val repeatObs = learner.recordObservation(comic, "en", "  open   the secret gate now ")
        assertEquals(2, repeatObs.phraseCount)
        assertTrue(repeatObs.isRepeatedPhrase)
        assertTrue(learner.shouldSaveToCache(PhraseCacheMode.SMART_REPEATED, repeatObs))
        assertEquals(1, learner.repeatedPhrasesCount.value)

        // 2) Auto-detection of repeated character name "Hiroki" from ALL CAPS manga bubbles
        val hiroki1 = learner.recordObservation(comic, "en", "GO TAKE A BATH, HIROKI")
        assertTrue("Name should not promote on 1st sighting", hiroki1.detectedNames.isEmpty())
        assertTrue(learner.getAutoDetectedNames(comic).isEmpty())

        val hiroki2 = learner.recordObservation(comic, "en", "AREN'T YOU GOING TO SAY GOODBYE? HIROKI")
        assertTrue("Hiroki should auto-detect on 2nd bubble", hiroki2.detectedNames.contains("Hiroki"))
        val autoNames = learner.getAutoDetectedNames(comic)
        assertEquals(1, autoNames.size)
        assertEquals("Hiroki", autoNames.first().originalTerm)
        assertEquals("Hiroki", autoNames.first().translatedTerm)
        assertTrue(autoNames.first().keepOriginal)
        assertEquals(1, learner.autoDetectedNamesCount.value)

        // 3) 1,000-item LRU cap
        val lruComic = "Long Running Series"
        for (i in 1..1150) {
            learner.recordObservation(lruComic, "en", "Unique comic line number $i")
        }
        assertEquals(FrequencyLearner.MAX_TRACKED_PHRASES, learner.trackedPhrasesCount.value)
        assertEquals(1000, learner.trackedPhrasesCount.value)

        // Oldest line (#1) was evicted by LRU -> re-observing starts at count 1
        val evictedReobs = learner.recordObservation(lruComic, "en", "Unique comic line number 1")
        assertEquals(1, evictedReobs.phraseCount)
        assertFalse(evictedReobs.isRepeatedPhrase)
        assertEquals(1000, learner.trackedPhrasesCount.value)

        // Recent line (#1150) is still tracked -> re-observing increments to count 2
        val recentReobs = learner.recordObservation(lruComic, "en", "Unique comic line number 1150")
        assertEquals(2, recentReobs.phraseCount)
        assertTrue(recentReobs.isRepeatedPhrase)

        // 4) Clear wipes all tracked state & flows
        learner.clear()
        assertEquals(0, learner.trackedPhrasesCount.value)
        assertEquals(0, learner.repeatedPhrasesCount.value)
        assertEquals(0, learner.autoDetectedNamesCount.value)
        assertTrue(learner.getAutoDetectedNames(comic).isEmpty())
    }

    @Test
    fun isUniformBubbleBackgroundAcceptsWhiteBubbleWithDarkBorderInkAndRejectsTexturedArt() {
        // White speech bubble with 30% dark border ink (11 dark ink samples + 25 white interior samples)
        val whiteBubble30PctInk = IntArray(36) { idx ->
            if (idx < 11) 18 + (idx % 12) else 238 + (idx % 14)
        }
        assertTrue(
            "White speech bubble with 30% dark border ink must remain uniform (NOT floating on art)",
            ImageAnalysis.isUniformBubbleBackground(whiteBubble30PctInk)
        )
        // High raw luma spread proves the old spread > 34f rule would have misfired on this bubble
        assertTrue(ImageAnalysis.computeLumaSpread(whiteBubble30PctInk) > 90f)

        // Solid dark dramatic speech bubble (75% dark interior + 25% bright edge)
        val darkDramaticBubble = IntArray(36) { idx ->
            if (idx < 27) 20 + (idx % 10) else 225 + (idx % 15)
        }
        assertTrue(
            "Solid dark bubble must remain uniform",
            ImageAnalysis.isUniformBubbleBackground(darkDramaticBubble)
        )

        // Noisy textured comic artwork (uniformly scattered across 10..245 with no dominant plateau)
        val noisyArtwork = IntArray(36) { idx -> 10 + idx * 6 }
        assertFalse(
            "Noisy textured artwork must return false (floating on art)",
            ImageAnalysis.isUniformBubbleBackground(noisyArtwork)
        )

        // 50/50 high-contrast screentone/hatching has no single dominant bubble background
        val bimodalScreentone = IntArray(36) { idx ->
            if (idx < 18) 25 else 230
        }
        assertFalse(
            "50/50 bimodal hatching must return false",
            ImageAnalysis.isUniformBubbleBackground(bimodalScreentone)
        )
    }

    @Test
    fun applyUnsharpPixelSharpensContrastAndClampsCleanly() {
        // Uniform region stays unchanged
        assertEquals(180, ImageAnalysis.applyUnsharpPixel(center = 180, avgNeighbor = 180, amountPercent = 65))

        // Darker ink stroke surrounded by bright paper gets darker (higher contrast)
        val sharpenedInk = ImageAnalysis.applyUnsharpPixel(center = 90, avgNeighbor = 200, amountPercent = 65)
        assertEquals(19, sharpenedInk) // 90 + ((90 - 200) * 65) / 100 = 90 - 71 = 19

        // Bright highlight surrounded by darker ink gets brighter
        val sharpenedPaper = ImageAnalysis.applyUnsharpPixel(center = 200, avgNeighbor = 120, amountPercent = 65)
        assertEquals(252, sharpenedPaper) // 200 + ((200 - 120) * 65) / 100 = 252

        // Extreme contrasts clamp strictly inside 0..255
        assertEquals(0, ImageAnalysis.applyUnsharpPixel(center = 10, avgNeighbor = 240, amountPercent = 75))
        assertEquals(255, ImageAnalysis.applyUnsharpPixel(center = 240, avgNeighbor = 10, amountPercent = 75))
        assertEquals(0, ImageAnalysis.applyUnsharpPixel(center = -20, avgNeighbor = 100, amountPercent = 65))
        assertEquals(255, ImageAnalysis.applyUnsharpPixel(center = 300, avgNeighbor = 100, amountPercent = 65))

        // Full NV21 Y-plane sharpening boosts center ink contrast and leaves UV plane untouched
        val w = 5
        val h = 5
        val ySize = w * h
        val uvSize = ((w + 1) / 2) * 2 * ((h + 1) / 2)
        val nv21 = ByteArray(ySize + uvSize) { idx ->
            if (idx < ySize) 220.toByte() else 128.toByte()
        }
        // Place a blurry dark pixel at center (2, 2)
        nv21[2 * w + 2] = 100.toByte()
        ImageAnalysis.sharpenNv21YPlane(nv21, w, h, amountPercent = 75)

        val sharpenedCenter = nv21[2 * w + 2].toInt() and 0xFF
        assertTrue("Expected sharpened ink pixel < 100, got $sharpenedCenter", sharpenedCenter < 100)
        // UV plane remains neutral 128
        for (i in ySize until nv21.size) {
            assertEquals(128, nv21[i].toInt() and 0xFF)
        }

        // Sub-zoom cells cover the full strip in 2x2 overlapping grid
        val cells = ImageAnalysis.buildSubZoomCells(width = 1080, height = 800)
        assertEquals(4, cells.size)
        assertEquals(0, cells.minOf { it[0] })
        assertEquals(1080, cells.maxOf { it[2] })
        assertEquals(0, cells.minOf { it[1] })
        assertEquals(800, cells.maxOf { it[3] })
    }

    @Test
    fun computeExpandedBoxBoundsExpandsTinyBoxesWithoutClippingAndClampsInsideScreen() {
        // Tiny box in the middle of a 1080x2400 screen expands symmetrically to fit requiredW & requiredH
        val centered = OverlayMaskView.computeExpandedBoxBounds(
            left = 500f,
            top = 1000f,
            right = 560f,
            bottom = 1030f,
            requiredW = 140f,
            requiredH = 60f,
            minX = 0f,
            minY = 0f,
            maxX = 1080f,
            maxY = 2400f
        )
        assertEquals(460f, centered[0], 0.01f)
        assertEquals(985f, centered[1], 0.01f)
        assertEquals(600f, centered[2], 0.01f)
        assertEquals(1045f, centered[3], 0.01f)
        assertEquals(140f, centered[2] - centered[0], 0.01f)
        assertEquals(60f, centered[3] - centered[1], 0.01f)

        // Tiny box near top-left edge shifts right/down so it stays inside [minX..maxX, minY..maxY]
        val topLeft = OverlayMaskView.computeExpandedBoxBounds(
            left = 4f,
            top = 6f,
            right = 44f,
            bottom = 26f,
            requiredW = 150f,
            requiredH = 50f,
            minX = 0f,
            minY = 0f,
            maxX = 1080f,
            maxY = 2400f
        )
        assertEquals(0f, topLeft[0], 0.01f)
        assertEquals(0f, topLeft[1], 0.01f)
        assertEquals(150f, topLeft[2], 0.01f)
        assertEquals(50f, topLeft[3], 0.01f)

        // Tiny box near bottom-right edge shifts left/up so nothing clips off-screen
        val bottomRight = OverlayMaskView.computeExpandedBoxBounds(
            left = 1030f,
            top = 2360f,
            right = 1075f,
            bottom = 2395f,
            requiredW = 160f,
            requiredH = 70f,
            minX = 0f,
            minY = 0f,
            maxX = 1080f,
            maxY = 2400f
        )
        assertEquals(920f, bottomRight[0], 0.01f)
        assertEquals(2330f, bottomRight[1], 0.01f)
        assertEquals(1080f, bottomRight[2], 0.01f)
        assertEquals(2400f, bottomRight[3], 0.01f)

        // Already large enough box is not shrunk
        val alreadyFits = OverlayMaskView.computeExpandedBoxBounds(
            left = 100f,
            top = 200f,
            right = 400f,
            bottom = 350f,
            requiredW = 120f,
            requiredH = 50f,
            minX = 0f,
            minY = 0f,
            maxX = 1080f,
            maxY = 2400f
        )
        assertEquals(100f, alreadyFits[0], 0.01f)
        assertEquals(200f, alreadyFits[1], 0.01f)
        assertEquals(400f, alreadyFits[2], 0.01f)
        assertEquals(350f, alreadyFits[3], 0.01f)
    }

    @Test
    fun selectBestTranslationCandidateRejectsUntranslatedEnglishAndPrefersPortugueseConsensus() {
        // Rejects untranslated English fallback ("THAT WAS") and prefers natural PT consensus ("Aquilo foi")
        val bestThatWas = FastOfflineTranslator.selectBestTranslationCandidate(
            originalEn = "THAT WAS",
            candidates = listOf("THAT WAS", "Aquilo foi", "Aquilo foi")
        )
        assertEquals("Aquilo foi", bestThatWas)

        // Rejects untranslated English even when it appears first, and rejects framing prefix leak
        val bestAndThen = FastOfflineTranslator.selectBestTranslationCandidate(
            originalEn = "AND THEN",
            candidates = listOf("AND THEN", "Ela disse: E então", "E então")
        )
        assertEquals("E então", bestAndThen)

        // Fixes literal mistranslation inside candidate ranking and beats English verbatim fallback
        val bestSeriously = FastOfflineTranslator.selectBestTranslationCandidate(
            originalEn = "Seriously, you don't have to do that",
            candidates = listOf(
                "Seriously, you don't have to do that",
                "Seriosamente, você não tem que fazer isso",
                "Sério, você não precisa fazer isso"
            )
        )
        assertEquals("Sério, você não precisa fazer isso", bestSeriously)

        // Framing prefix helper strips "Ela disse:" cleanly
        assertEquals(
            "Aquilo foi",
            FastOfflineTranslator.stripFramingPrefix("Ela disse: \"Aquilo foi.\"", stripTrailingPeriod = true)
        )
    }

    @Test
    fun upscaleGrayscaleLanczos3PreservesDimensionsFlatWhiteClampingAndCrisp6PxStroke() {
        // 1) Exact dimensions & bit-exact flat-white / flat-black / flat-gray preservation
        val srcW = 12
        val srcH = 6
        val dstW = srcW * 3 // 36
        val dstH = srcH * 3 // 18

        val flatWhite = ByteArray(srcW * srcH) { 255.toByte() }
        val upscaledWhite = ImageAnalysis.upscaleGrayscaleLanczos3(flatWhite, srcW, srcH, dstW, dstH)
        assertEquals(dstW * dstH, upscaledWhite.size)
        for (px in upscaledWhite) {
            assertEquals(255, px.toInt() and 0xFF)
        }

        val flatBlack = ByteArray(srcW * srcH) { 0.toByte() }
        val upscaledBlack = ImageAnalysis.upscaleGrayscaleLanczos3(flatBlack, srcW, srcH, dstW, dstH)
        assertEquals(dstW * dstH, upscaledBlack.size)
        for (px in upscaledBlack) {
            assertEquals(0, px.toInt() and 0xFF)
        }

        // 2) Synthetic tiny 6px-tall black letter "H" stroke on pure white background upscaled 3x
        val letterSrc = ByteArray(srcW * srcH) { 255.toByte() }
        for (y in 1..4) {
            letterSrc[y * srcW + 4] = 0.toByte()
            letterSrc[y * srcW + 7] = 0.toByte()
        }
        for (x in 4..7) {
            letterSrc[2 * srcW + x] = 0.toByte()
        }

        val upscaledLetter = ImageAnalysis.upscaleGrayscaleLanczos3(letterSrc, srcW, srcH, dstW, dstH)
        assertEquals(dstW * dstH, upscaledLetter.size)

        // Every pixel must stay clamped within 0..255 with zero unsigned wraparound
        var minVal = 255
        var maxVal = 0
        for (px in upscaledLetter) {
            val v = px.toInt() and 0xFF
            assertTrue(v in 0..255)
            if (v < minVal) minVal = v
            if (v > maxVal) maxVal = v
        }
        assertEquals(0, minVal)
        assertEquals(255, maxVal)

        // At 3x upscale, dst pixel (3*k + 1) aligns exactly with src pixel k:
        // Left vertical stroke at src x=4, y=2 -> dst x=13, y=7 must stay crisp black
        val strokeCenter = upscaledLetter[7 * dstW + 13].toInt() and 0xFF
        assertTrue("Expected crisp black stroke center <= 10, got $strokeCenter", strokeCenter <= 10)

        // Adjacent white background at src x=3, y=2 -> dst x=10, y=7 must stay pure white (no wraparound)
        val paperOutside = upscaledLetter[7 * dstW + 10].toInt() and 0xFF
        assertTrue("Expected crisp white paper >= 245, got $paperOutside", paperOutside >= 245)

        // Sharp step-edge transition between dst x=10 (white) and dst x=13 (black)
        val edgeLeft = upscaledLetter[7 * dstW + 11].toInt() and 0xFF
        val edgeRight = upscaledLetter[7 * dstW + 12].toInt() and 0xFF
        assertTrue(
            "Expected sharp Lanczos-3 step edge (edgeLeft=$edgeLeft, edgeRight=$edgeRight)",
            edgeLeft > edgeRight && (paperOutside - strokeCenter) >= 240
        )

        // Far background corner remains bright white (proving ringing does not overflow/wrap)
        val cornerVal = upscaledLetter[1 * dstW + 1].toInt() and 0xFF
        assertTrue("Expected corner white >= 245, got $cornerVal", cornerVal >= 245)
    }

    @Test
    fun padLumaWithWhiteBorderProducesEvenDimsPureWhiteBorderAndExactCenterCopy() {
        // Odd source dims (13x9) with 24px padding -> must round up to even dims (62x58)
        val srcW = 13
        val srcH = 9
        val padPx = 24
        val src = ByteArray(srcW * srcH) { idx -> ((idx * 17) % 240).toByte() }

        val (padded, paddedW, paddedH) = ImageAnalysis.padLumaWithWhiteBorder(src, srcW, srcH, padPx)
        assertEquals(0, paddedW % 2)
        assertEquals(0, paddedH % 2)
        assertEquals(62, paddedW)
        assertEquals(58, paddedH)
        assertEquals(paddedW * paddedH, padded.size)

        for (y in 0 until paddedH) {
            for (x in 0 until paddedW) {
                val actual = padded[y * paddedW + x].toInt() and 0xFF
                val inSrc = x in padPx until (padPx + srcW) && y in padPx until (padPx + srcH)
                if (inSrc) {
                    val expected = src[(y - padPx) * srcW + (x - padPx)].toInt() and 0xFF
                    assertEquals("Mismatch at center copy ($x,$y)", expected, actual)
                } else {
                    assertEquals("Expected pure white border (255) at ($x,$y)", 255, actual)
                }
            }
        }

        // Even source dims (10x8) with 24px padding -> exact 58x56
        val evenSrc = ByteArray(10 * 8) { 42.toByte() }
        val (_, evenW, evenH) = ImageAnalysis.padLumaWithWhiteBorder(evenSrc, 10, 8, 24)
        assertEquals(58, evenW)
        assertEquals(56, evenH)
    }

    @Test
    fun applyCropAutocontrastStretchesFaintGrayTextOnOffWhiteToCrispBlackOnWhite() {
        val w = 40
        val h = 20
        val luma = ByteArray(w * h) { 195.toByte() } // dim off-white paper
        // Paint ~15% faint gray lettering strokes (luma = 125)
        for (y in 4..15) {
            for (x in 6..33) {
                if ((x + y) % 3 == 0) {
                    luma[y * w + x] = 125.toByte()
                }
            }
        }

        ImageAnalysis.applyCropAutocontrast(luma)

        val stretchedBg = luma[0].toInt() and 0xFF
        val stretchedInk = luma[5 * w + 7].toInt() and 0xFF // (5 + 7) % 3 == 0 -> was 125
        assertEquals("Off-white paper should stretch to pure white 255", 255, stretchedBg)
        assertEquals("Faint gray ink should stretch to pure black 0", 0, stretchedInk)

        // Near-flat patch (dynamic range < 16) must NOT be stretched into noise
        val flatPatch = ByteArray(100) { idx -> (210 + (idx % 6)).toByte() }
        val before = flatPatch.copyOf()
        ImageAnalysis.applyCropAutocontrast(flatPatch)
        assertTrue(before.contentEquals(flatPatch))
    }

    @Test
    fun findWhiteBubbleRegionsFromLumaDetectsBubblesWithInkAndRejectsEmptyWhiteRectangles() {
        val w = 120
        val h = 100
        // Dark manga panel background (luma = 30)
        val luma = ByteArray(w * h) { 30.toByte() }

        // 1) White oval speech bubble centered at (34, 34), rx=20, ry=14, with dark text strokes inside
        val cx = 34
        val cy = 34
        val rx = 20
        val ry = 14
        for (y in (cy - ry)..(cy + ry)) {
            for (x in (cx - rx)..(cx + rx)) {
                val dx = (x - cx).toDouble() / rx
                val dy = (y - cy).toDouble() / ry
                if (dx * dx + dy * dy <= 1.0) {
                    luma[y * w + x] = 245.toByte()
                }
            }
        }
        // Paint crisp dark text strokes inside the oval (two horizontal letter lines)
        for (x in 22..46) {
            if (x % 3 != 0) {
                luma[31 * w + x] = 20.toByte()
                luma[32 * w + x] = 20.toByte()
                luma[36 * w + x] = 20.toByte()
                luma[37 * w + x] = 20.toByte()
            }
        }

        // 2) White rectangular narration box at x=72..106, y=56..82 with dark text strokes inside
        for (y in 56..82) {
            for (x in 72..106) {
                luma[y * w + x] = 240.toByte()
            }
        }
        for (x in 77..101) {
            if (x % 2 == 0) {
                luma[64 * w + x] = 25.toByte()
                luma[65 * w + x] = 25.toByte()
                luma[72 * w + x] = 25.toByte()
                luma[73 * w + x] = 25.toByte()
            }
        }

        // 3) EMPTY white rectangle at x=72..106, y=12..36 with ZERO ink inside -> MUST be rejected!
        for (y in 12..36) {
            for (x in 72..106) {
                luma[y * w + x] = 250.toByte()
            }
        }

        // 4) White outer-margin corner touching 2 image borders (left=0 & top=0) -> MUST be rejected!
        for (y in 0..18) {
            for (x in 0..18) {
                luma[y * w + x] = 250.toByte()
            }
        }
        for (x in 4..14) {
            luma[9 * w + x] = 20.toByte()
            luma[10 * w + x] = 20.toByte()
        }

        val regions = ImageAnalysis.findWhiteBubbleRegionsFromLuma(luma, w, h)
        assertEquals("Expected exactly 2 real text bubbles (oval + narration box)", 2, regions.size)

        // Sorted top-to-bottom: oval speech bubble first, narration box second
        val oval = regions[0]
        assertTrue("Oval left=${oval[0]} expected ~14", oval[0] in 12..16)
        assertTrue("Oval top=${oval[1]} expected ~20", oval[1] in 18..22)
        assertTrue("Oval right=${oval[2]} expected ~55", oval[2] in 52..57)
        assertTrue("Oval bottom=${oval[3]} expected ~49", oval[3] in 46..51)

        val narration = regions[1]
        assertEquals(72, narration[0])
        assertEquals(56, narration[1])
        assertEquals(107, narration[2])
        assertEquals(83, narration[3])
    }

    @Test
    fun computeTargetUpscaleForCharHeightScalesTinyLettersAndRespectsMaxOutputDim() {
        // 6px tiny text -> 22/6 = 3.666 clamped to 3.5f
        assertEquals(
            3.5f,
            ImageAnalysis.computeTargetUpscaleForCharHeight(
                estimatedCharHeightPx = 6f,
                srcW = 120,
                srcH = 80
            ),
            0.01f
        )

        // 11px small text -> 22/11 = 2.0f
        assertEquals(
            2.0f,
            ImageAnalysis.computeTargetUpscaleForCharHeight(
                estimatedCharHeightPx = 11f,
                srcW = 120,
                srcH = 80
            ),
            0.01f
        )

        // 22px already crisp text -> 1.0f
        assertEquals(
            1.0f,
            ImageAnalysis.computeTargetUpscaleForCharHeight(
                estimatedCharHeightPx = 22f,
                srcW = 120,
                srcH = 80
            ),
            0.01f
        )

        // Unknown non-positive char height -> default 2.5f
        assertEquals(
            2.5f,
            ImageAnalysis.computeTargetUpscaleForCharHeight(
                estimatedCharHeightPx = 0f,
                srcW = 120,
                srcH = 80
            ),
            0.01f
        )

        // Respects maxOutputDim cap (600 * 3.5 would exceed 1200 -> capped at 2.0f)
        assertEquals(
            2.0f,
            ImageAnalysis.computeTargetUpscaleForCharHeight(
                estimatedCharHeightPx = 6f,
                srcW = 600,
                srcH = 200,
                targetCharHeightPx = 22f,
                maxOutputDim = 1200
            ),
            0.01f
        )

        // Already at or above maxOutputDim -> returns 1.0f
        assertEquals(
            1.0f,
            ImageAnalysis.computeTargetUpscaleForCharHeight(
                estimatedCharHeightPx = 6f,
                srcW = 1400,
                srcH = 400,
                targetCharHeightPx = 22f,
                maxOutputDim = 1280
            ),
            0.01f
        )
    }

    @Test
    fun confidenceRetryAcceptanceAndWhiteBubbleRescueScaleBehaveDeterministically() {
        // Tecnologia 3: accepts higher confidence retry (+>0.03f)
        assertTrue(
            ComicOcrEngine.shouldAcceptConfidenceRetry(
                oldText = "QUICKIY NOW",
                oldConfidence = 0.62f,
                minLineHeightPx = 14f,
                newText = "QUICKLY NOW",
                newConfidence = 0.91f
            )
        )
        // Tecnologia 3: accepts tiny-letter recovery (<13px) when retry recovers longer clean text
        assertTrue(
            ComicOcrEngine.shouldAcceptConfidenceRetry(
                oldText = "QUICK",
                oldConfidence = 0.75f,
                minLineHeightPx = 8f,
                newText = "QUICKLY NOW",
                newConfidence = 0.74f
            )
        )
        // Rejects blank or lower-confidence non-tiny regressions
        assertFalse(
            ComicOcrEngine.shouldAcceptConfidenceRetry(
                oldText = "THAT WAS",
                oldConfidence = 0.72f,
                minLineHeightPx = 15f,
                newText = "   ",
                newConfidence = 0.95f
            )
        )
        assertFalse(
            ComicOcrEngine.shouldAcceptConfidenceRetry(
                oldText = "THAT WAS",
                oldConfidence = 0.74f,
                minLineHeightPx = 15f,
                newText = "THAT WAS",
                newConfidence = 0.75f
            )
        )

        // Pass-1.5 white bubble rescue scale: 3.0x for tiny (<=220px), 2.5x otherwise, capped at 1100px
        assertEquals(3.0f, ComicOcrEngine.computeWhiteBubbleRescueScale(150, 80), 0.01f)
        assertEquals(2.5f, ComicOcrEngine.computeWhiteBubbleRescueScale(300, 140), 0.01f)
        assertEquals(2.0f, ComicOcrEngine.computeWhiteBubbleRescueScale(550, 200), 0.01f)
    }

    @Test
    fun detectPanelsOrSectorsFromLuma2x2PageRespectsMangaRtlAndWesternLtrOrder() {
        val w = 200
        val h = 240
        // Fill page with high-variance textured comic art (luma 40..199, never a uniform gutter)
        val luma = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                luma[y * w + x] = (40 + ((x * 37 + y * 53) % 160)).toByte()
            }
        }
        // Horizontal white gutter across y = 116..123
        for (y in 116..123) {
            for (x in 0 until w) {
                luma[y * w + x] = 250.toByte()
            }
        }
        // Vertical white gutter across x = 96..103
        for (y in 0 until h) {
            for (x in 96..103) {
                luma[y * w + x] = 250.toByte()
            }
        }

        // MANGA_RTL: Top-Right -> Top-Left -> Bottom-Right -> Bottom-Left
        val rtl = ImageAnalysis.detectPanelsOrSectorsFromLuma(
            luma = luma,
            width = w,
            height = h,
            mode = DetectedComicMode.MANGA_RTL
        )
        assertEquals("Expected 4 panels for 2x2 MANGA_RTL page", 4, rtl.size)
        // Panel 0: Top-Right
        assertEquals(104, rtl[0][0])
        assertEquals(0, rtl[0][1])
        assertEquals(200, rtl[0][2])
        assertEquals(116, rtl[0][3])
        // Panel 1: Top-Left
        assertEquals(0, rtl[1][0])
        assertEquals(0, rtl[1][1])
        assertEquals(96, rtl[1][2])
        assertEquals(116, rtl[1][3])
        // Panel 2: Bottom-Right
        assertEquals(104, rtl[2][0])
        assertEquals(124, rtl[2][1])
        assertEquals(200, rtl[2][2])
        assertEquals(240, rtl[2][3])
        // Panel 3: Bottom-Left
        assertEquals(0, rtl[3][0])
        assertEquals(124, rtl[3][1])
        assertEquals(96, rtl[3][2])
        assertEquals(240, rtl[3][3])

        // WESTERN_LTR: Top-Left -> Top-Right -> Bottom-Left -> Bottom-Right
        val ltr = ImageAnalysis.detectPanelsOrSectorsFromLuma(
            luma = luma,
            width = w,
            height = h,
            mode = DetectedComicMode.WESTERN_LTR
        )
        assertEquals("Expected 4 panels for 2x2 WESTERN_LTR page", 4, ltr.size)
        // Panel 0: Top-Left
        assertEquals(0, ltr[0][0])
        assertEquals(0, ltr[0][1])
        assertEquals(96, ltr[0][2])
        assertEquals(116, ltr[0][3])
        // Panel 1: Top-Right
        assertEquals(104, ltr[1][0])
        assertEquals(0, ltr[1][1])
        assertEquals(200, ltr[1][2])
        assertEquals(116, ltr[1][3])
        // Panel 2: Bottom-Left
        assertEquals(0, ltr[2][0])
        assertEquals(124, ltr[2][1])
        assertEquals(96, ltr[2][2])
        assertEquals(240, ltr[2][3])
        // Panel 3: Bottom-Right
        assertEquals(104, ltr[3][0])
        assertEquals(124, ltr[3][1])
        assertEquals(200, ltr[3][2])
        assertEquals(240, ltr[3][3])
    }

    @Test
    fun detectPanelsOrSectorsFromLumaBorderlessWebtoonFallbackSubdividesFullHeight() {
        val w = 200
        val h = 360
        // Full textured borderless webtoon art (no clean horizontal or vertical gutters)
        val luma = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                luma[y * w + x] = (((x * 31 + y * 67 + (x xor y) * 13) and 0xFF)).toByte()
            }
        }

        val sectors = ImageAnalysis.detectPanelsOrSectorsFromLuma(
            luma = luma,
            width = w,
            height = h,
            mode = DetectedComicMode.MANGA_RTL,
            maxSectors = 6
        )
        assertTrue("Expected 2..6 fallback sectors, got ${sectors.size}", sectors.size in 2..6)
        assertEquals("First sector must start at top=0", 0, sectors.first()[1])
        assertEquals("Last sector must reach bottom=height", h, sectors.last()[3])

        for (i in sectors.indices) {
            val s = sectors[i]
            assertEquals("Sector $i should cover full width left=0", 0, s[0])
            assertEquals("Sector $i should cover full width right=$w", w, s[2])
            assertTrue("Sector $i must have positive height", s[3] > s[1])
            if (i + 1 < sectors.size) {
                val next = sectors[i + 1]
                assertTrue("Sectors must be strictly ordered top-to-bottom", s[1] < next[1])
                assertTrue(
                    "Adjacent fallback sectors must cover full height without gaps (${s[3]} < ${next[1]})",
                    s[3] >= next[1]
                )
            }
        }
    }

    @Test
    fun shakeGestureTrackerDetectsRapidReversalsAndRejectsSmoothOrSlowDrags() {
        val tracker = ShakeGestureTracker(
            reversalThresholdPx = 40f,
            windowMs = 650L,
            requiredReversals = 3
        )

        // a) 3 rapid horizontal direction reversals within 650ms -> returns true
        assertFalse(tracker.onSample(100f, 0L))
        assertFalse(tracker.onSample(160f, 50L))   // initial move right (+60px)
        assertFalse(tracker.onSample(100f, 120L))  // reversal #1: right -> left (-60px)
        assertFalse(tracker.onSample(165f, 200L))  // reversal #2: left -> right (+65px)
        assertTrue(
            "3rd rapid horizontal reversal within 650ms must trigger shake",
            tracker.onSample(105f, 280L)           // reversal #3: right -> left (-60px)
        )

        // b) Smooth one-way drag (Lupa) -> always returns false (even with tiny jitter < threshold)
        tracker.reset()
        var x = 100f
        var t = 0L
        for (step in 0 until 20) {
            assertFalse("Smooth one-way drag must never trigger shake", tracker.onSample(x, t))
            // Tiny sub-threshold jitter should not count as a reversal
            assertFalse("Sub-threshold jitter must never trigger shake", tracker.onSample(x - 6f, t + 10L))
            x += 25f
            t += 25L
        }

        // c) Slow reversals outside the 650ms window -> returns false
        tracker.reset()
        assertFalse(tracker.onSample(100f, 0L))
        assertFalse(tracker.onSample(160f, 100L))  // move right
        assertFalse(tracker.onSample(100f, 400L))  // reversal #1 at 400ms
        assertFalse(tracker.onSample(160f, 800L))  // reversal #2 at 800ms (#1 still in window)
        assertFalse(
            "Slow 3rd reversal after #1 expired (>650ms) must return false",
            tracker.onSample(100f, 1200L)          // #1 at 400ms expired (800ms > 650ms) -> only 2 in window
        )
        assertFalse(
            "Continued slow oscillation must still return false",
            tracker.onSample(160f, 1600L)          // #2 at 800ms expired -> only 2 in window
        )
    }

    @Test
    fun customWorkAreaIsValidAcceptsValidBoundsAndRejectsTinyOrInvertedAreas() {
        // Valid areas
        assertTrue("Default CustomWorkArea must be valid", CustomWorkArea().isValid)
        assertTrue(CustomWorkArea(0.10f, 0.10f, 0.90f, 0.90f).isValid)
        assertTrue(CustomWorkArea(0.0f, 0.0f, 0.12f, 0.10f).isValid)
        assertTrue(CustomWorkArea(0.88f, 0.90f, 1.0f, 1.0f).isValid)

        // Tiny width (< 0.12f) or tiny height (< 0.10f)
        assertFalse("Tiny width must be invalid", CustomWorkArea(0.40f, 0.20f, 0.45f, 0.80f).isValid)
        assertFalse("Tiny height must be invalid", CustomWorkArea(0.10f, 0.40f, 0.90f, 0.45f).isValid)
        assertFalse("Zero-size area must be invalid", CustomWorkArea(0.50f, 0.50f, 0.50f, 0.50f).isValid)

        // Inverted coordinates
        assertFalse("Inverted X must be invalid", CustomWorkArea(0.80f, 0.10f, 0.20f, 0.90f).isValid)
        assertFalse("Inverted Y must be invalid", CustomWorkArea(0.10f, 0.80f, 0.90f, 0.20f).isValid)

        // Out-of-range coordinates
        assertFalse("Negative left must be invalid", CustomWorkArea(-0.10f, 0.10f, 0.90f, 0.90f).isValid)
        assertFalse("Right > 1f must be invalid", CustomWorkArea(0.10f, 0.10f, 1.05f, 0.90f).isValid)
        assertFalse("Negative top must be invalid", CustomWorkArea(0.10f, -0.05f, 0.90f, 0.90f).isValid)
        assertFalse("Bottom > 1f must be invalid", CustomWorkArea(0.10f, 0.10f, 0.90f, 1.10f).isValid)
    }

    @Test
    fun detectPanelsOrSectorsFromLumaCoversFullEdgesWithOuterMarginsAndEdgeSlivers() {
        // Default UserSettings must never clip top/bottom edges
        assertEquals(0, UserSettings().trimMarginPercent)

        val w = 200
        val h = 240

        // Case A: 2x2 panels surrounded by wide white outer margins on all 4 sides
        val lumaWithMargins = ByteArray(w * h) { 250.toByte() }
        for (y in 20 until 220) {
            if (y in 116..123) continue // horizontal interior gutter
            for (x in 20 until 180) {
                if (x in 96..103) continue // vertical interior gutter
                lumaWithMargins[y * w + x] = (40 + ((x * 37 + y * 53) % 160)).toByte()
            }
        }

        for (mode in listOf(DetectedComicMode.MANGA_RTL, DetectedComicMode.WESTERN_LTR)) {
            val sectors = ImageAnalysis.detectPanelsOrSectorsFromLuma(
                luma = lumaWithMargins,
                width = w,
                height = h,
                mode = mode
            )
            assertTrue("Expected at least 2 sectors with outer margins", sectors.size >= 2)
            assertEquals("Union must reach left=0 ($mode)", 0, sectors.minOf { it[0] })
            assertEquals("Union must reach right=$w ($mode)", w, sectors.maxOf { it[2] })
            assertEquals("Union must reach top=0 ($mode)", 0, sectors.minOf { it[1] })
            assertEquals("Union must reach bottom=$h ($mode)", h, sectors.maxOf { it[3] })
            // Verify every outer rim sector expands all the way to the page boundary
            for (s in sectors) {
                assertTrue("Sector width > 0", s[2] > s[0])
                assertTrue("Sector height > 0", s[3] > s[1])
                assertTrue("Sector within 0..w", s[0] >= 0 && s[2] <= w)
                assertTrue("Sector within 0..h", s[1] >= 0 && s[3] <= h)
            }
        }

        // Case B: Textured narrow edge slivers (< minPanelW/minPanelH) on ALL 4 edges separated by gutters
        val lumaWithEdgeSlivers = ByteArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                lumaWithEdgeSlivers[y * w + x] = (35 + ((x * 29 + y * 61) % 170)).toByte()
            }
        }
        // Horizontal gutters cutting off a 12px top sliver (y=0..11) and 14px bottom sliver (y=226..239)
        for (y in listOf(12, 13, 14, 15, 16, 221, 222, 223, 224, 225)) {
            for (x in 0 until w) lumaWithEdgeSlivers[y * w + x] = 250.toByte()
        }
        // Vertical gutters cutting off a 15px left sliver (x=0..14) and 14px right sliver (x=186..199)
        // plus an interior vertical gutter at x=96..103
        for (y in 0 until h) {
            for (x in listOf(15, 16, 17, 18, 19, 96, 97, 98, 99, 100, 101, 102, 103, 180, 181, 182, 183, 184, 185)) {
                lumaWithEdgeSlivers[y * w + x] = 250.toByte()
            }
        }

        val sliverSectors = ImageAnalysis.detectPanelsOrSectorsFromLuma(
            luma = lumaWithEdgeSlivers,
            width = w,
            height = h,
            mode = DetectedComicMode.MANGA_RTL
        )
        assertTrue("Expected valid sectors after sliver absorption", sliverSectors.isNotEmpty())
        assertEquals("Left edge sliver must not be dropped (left=0)", 0, sliverSectors.minOf { it[0] })
        assertEquals("Right edge sliver must not be dropped (right=$w)", w, sliverSectors.maxOf { it[2] })
        assertEquals("Top edge sliver must not be dropped (top=0)", 0, sliverSectors.minOf { it[1] })
        assertEquals("Bottom edge sliver must not be dropped (bottom=$h)", h, sliverSectors.maxOf { it[3] })

        // Every pixel along the 4 page edges must be covered by at least one sector (except interior gutter gaps)
        assertTrue(
            "Top-left corner (0,0) must be covered",
            sliverSectors.any { 0 in it[0] until it[2] && 0 in it[1] until it[3] }
        )
        assertTrue(
            "Top-right corner (w-1,0) must be covered",
            sliverSectors.any { (w - 1) in it[0] until it[2] && 0 in it[1] until it[3] }
        )
        assertTrue(
            "Bottom-left corner (0,h-1) must be covered",
            sliverSectors.any { 0 in it[0] until it[2] && (h - 1) in it[1] until it[3] }
        )
        assertTrue(
            "Bottom-right corner (w-1,h-1) must be covered",
            sliverSectors.any { (w - 1) in it[0] until it[2] && (h - 1) in it[1] until it[3] }
        )
    }

    @Test
    fun invertLumaInPlaceAndComputeMeanLumaInvertWhiteTextOnBlackPanelCleanly() {
        assertEquals(0, ImageAnalysis.computeMeanLuma(ByteArray(0)))

        // Dark manhwa panel: 80% black background (15) + 20% white text glyphs (240)
        val total = 100
        val luma = ByteArray(total) { idx ->
            if (idx % 5 == 0) 240.toByte() else 15.toByte()
        }
        val originalCopy = luma.copyOf()

        // Mean before inversion: (20 * 240 + 80 * 15) / 100 = 6000 / 100 = 60 (dark < 120)
        val meanBefore = ImageAnalysis.computeMeanLuma(luma)
        assertEquals(60, meanBefore)
        assertTrue("Dark panel must have mean luma < 120", meanBefore < 120)

        ImageAnalysis.invertLumaInPlace(luma)

        // Every white text pixel (240) -> crisp dark ink (15); every black panel pixel (15) -> bright paper (240)
        for (idx in 0 until total) {
            val actual = luma[idx].toInt() and 0xFF
            val expected = if (idx % 5 == 0) 15 else 240
            assertEquals("Mismatch at inverted pixel $idx", expected, actual)
        }

        // Mean after inversion: (20 * 15 + 80 * 240) / 100 = 19500 / 100 = 195 (bright paper)
        val meanAfter = ImageAnalysis.computeMeanLuma(luma)
        assertEquals(195, meanAfter)
        assertEquals(255 - meanBefore, meanAfter)

        // Inverting a second time restores bit-exact original buffer
        ImageAnalysis.invertLumaInPlace(luma)
        assertTrue("Double inversion must be bit-exact", originalCopy.contentEquals(luma))

        // Boundary byte values 0 and 255 invert cleanly without signed overflow
        val extremes = byteArrayOf(0.toByte(), 255.toByte(), 128.toByte())
        ImageAnalysis.invertLumaInPlace(extremes)
        assertEquals(255, extremes[0].toInt() and 0xFF)
        assertEquals(0, extremes[1].toInt() and 0xFF)
        assertEquals(127, extremes[2].toInt() and 0xFF)
    }

    @Test
    fun mergeAndDeduplicateBubblesMergesOverlappingDetectionsAtOrAbove28PercentThreshold() {
        // Empty merge produces empty list
        assertTrue(ComicOcrEngine.mergeAndDeduplicateBubbles(emptyList(), emptyList()).isEmpty())

        // 1) Threshold boundary check: >= 28% overlap deduplicates, < 28% stays separate
        assertTrue(
            "Exact 28% overlap must deduplicate",
            ComicOcrEngine.shouldDeduplicateBubbleBoxes(
                100, 100, 200, 200,
                172, 100, 272, 200
            )
        )
        assertTrue(
            "35% overlap must deduplicate",
            ComicOcrEngine.shouldDeduplicateBubbleBoxes(
                100, 100, 200, 200,
                165, 100, 265, 200
            )
        )
        assertFalse(
            "20% overlap must remain separate",
            ComicOcrEngine.shouldDeduplicateBubbleBoxes(
                100, 100, 200, 200,
                180, 100, 280, 200
            )
        )

        // 2) Overlapping detections (>= 28%) merge into 1 bubble keeping the fuller text
        val existingShort = listOf(intArrayOf(100, 200, 200, 300) to "WAIT")
        val incomingFuller = listOf(intArrayOf(170, 200, 270, 300) to "WAIT FOR ME!") // 30% overlap
        val mergedReplace = ComicOcrEngine.mergeAndDeduplicateBubbleCoords(existingShort, incomingFuller)
        assertEquals("30% overlapping detections must merge into 1 bubble", 1, mergedReplace.size)
        assertEquals("WAIT FOR ME!", mergedReplace[0].second)

        // 3) When existing text is already longer, incoming 30% overlap is dropped (still 1 bubble)
        val existingLong = listOf(intArrayOf(100, 200, 200, 300) to "DON'T MOVE A MUSCLE!")
        val incomingClipped = listOf(intArrayOf(170, 200, 270, 300) to "DON'T MOVE")
        val mergedKeep = ComicOcrEngine.mergeAndDeduplicateBubbleCoords(existingLong, incomingClipped)
        assertEquals("30% overlap must not stack a 2nd mask", 1, mergedKeep.size)
        assertEquals("DON'T MOVE A MUSCLE!", mergedKeep[0].second)

        // 4) Distinct non-overlapping bubbles (and < 28% overlap) remain separate
        val distinct = ComicOcrEngine.mergeAndDeduplicateBubbleCoords(
            existing = listOf(intArrayOf(100, 100, 200, 200) to "FIRST BUBBLE"),
            incoming = listOf(
                intArrayOf(180, 100, 280, 200) to "SLIGHT 20% TOUCH",
                intArrayOf(400, 500, 560, 620) to "FAR BUBBLE"
            )
        )
        assertEquals("Non-overlapping / <28% bubbles must stay distinct", 3, distinct.size)

        // 5) Stacked-line merge predicate combines vertically stacked lines inside one Latin/KO bubble
        assertTrue(
            "Centered stacked lines within 95% line height must merge into 1 bubble",
            ComicOcrEngine.shouldMergeStackedRects(
                aLeft = 100, aTop = 100, aRight = 260, aBottom = 130,
                bLeft = 130, bTop = 152, bRight = 230, bBottom = 182,
                langCode = "en"
            )
        )
        assertFalse(
            "Distant lines separated by large vertical gap must not merge",
            ComicOcrEngine.shouldMergeStackedRects(
                aLeft = 100, aTop = 100, aRight = 260, aBottom = 130,
                bLeft = 100, bTop = 210, bRight = 260, bBottom = 240,
                langCode = "en"
            )
        )
    }

    @Test
    fun userSettingsPrivacyDefaultsAndIncognitoModeOverrides() {
        // 1) Privacy defaults
        val defaults = UserSettings()
        assertFalse("incognitoMode must default to false", defaults.incognitoMode)
        assertTrue("saveTranslationHistory must default to true", defaults.saveTranslationHistory)
        assertTrue("effectiveSaveHistory must default to true", defaults.effectiveSaveHistory)
        assertEquals(PhraseCacheMode.SMART_REPEATED, defaults.effectivePhraseCacheMode)

        // 2) Incognito Mode forces effectiveSaveHistory == false and effectivePhraseCacheMode == OFF
        val incognitoSaveAll = UserSettings(
            incognitoMode = true,
            saveTranslationHistory = true,
            phraseCacheMode = PhraseCacheMode.SAVE_ALL
        )
        assertFalse(
            "Incognito mode must disable effectiveSaveHistory even when saveTranslationHistory is true",
            incognitoSaveAll.effectiveSaveHistory
        )
        assertEquals(
            PhraseCacheMode.OFF,
            incognitoSaveAll.effectivePhraseCacheMode
        )

        val incognitoSmart = UserSettings(
            incognitoMode = true,
            saveTranslationHistory = true,
            phraseCacheMode = PhraseCacheMode.SMART_REPEATED
        )
        assertFalse(incognitoSmart.effectiveSaveHistory)
        assertEquals(PhraseCacheMode.OFF, incognitoSmart.effectivePhraseCacheMode)

        // 3) History disabled outside Incognito Mode disables effectiveSaveHistory while keeping phraseCacheMode
        for (configuredMode in PhraseCacheMode.values()) {
            val noHistory = UserSettings(
                incognitoMode = false,
                saveTranslationHistory = false,
                phraseCacheMode = configuredMode
            )
            assertFalse(
                "effectiveSaveHistory must be false when saveTranslationHistory is false",
                noHistory.effectiveSaveHistory
            )
            assertEquals(
                "effectivePhraseCacheMode must preserve $configuredMode when incognitoMode is false",
                configuredMode,
                noHistory.effectivePhraseCacheMode
            )
        }
    }
}

