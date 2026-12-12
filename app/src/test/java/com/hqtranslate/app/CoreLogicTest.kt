package com.hqtranslate.app

import android.graphics.Rect
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ImageAnalysis
import com.hqtranslate.app.core.SfxFilter
import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.translation.FastOfflineTranslator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertTrue(SfxFilter.isLikelySfx("BOOM!"))
        assertTrue(SfxFilter.isLikelySfx("WHOOOOSH!!"))
        assertTrue(SfxFilter.isLikelySfx("CRACK"))
        assertTrue(SfxFilter.isLikelySfx("12"))
        assertFalse(SfxFilter.isLikelySfx("We need to get out of here now!"))
        assertFalse(SfxFilter.isLikelySfx("Wait for me!"))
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
}
