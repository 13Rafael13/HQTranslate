package com.hqtranslate.app

import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.srt.SrtCue
import com.hqtranslate.app.srt.SrtParser
import com.hqtranslate.app.translation.MiniLlmRevisor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class SrtAndLlmTest {

    @Test
    fun decodesStrictUtf8AndFallsBackToWindows1252() {
        val utf8Text = "Não é possível, atenção!"
        assertEquals(utf8Text, SrtParser.decodeSubtitleBytes(utf8Text.toByteArray(Charsets.UTF_8)))

        val win1252Text = "Coração, você já viu?"
        val win1252Bytes = win1252Text.toByteArray(Charset.forName("windows-1252"))
        assertEquals(win1252Text, SrtParser.decodeSubtitleBytes(win1252Bytes))
    }

    @Test
    fun parsesBomCrlfItalicsAndMultiLine() {
        val raw = "\uFEFF1\r\n00:00:01,000 --> 00:00:03,000\r\n<i>Hello there!</i>\r\n\r\n" +
            "2\r\n00:00:03,200 --> 00:00:05,500\r\n- Who is there?\r\n- It's me!\r\n"
        val cues = SrtParser.parse(raw)
        assertEquals(2, cues.size)
        assertEquals("<i>Hello there!</i>", cues[0].text)
        assertEquals("- Who is there?\n- It's me!", cues[1].text)

        val (pre, plain, suf) = SrtParser.stripOuterTags(cues[0].text)
        assertEquals("<i>", pre)
        assertEquals("Hello there!", plain)
        assertEquals("</i>", suf)

        val serialized = SrtParser.serialize(cues)
        assertTrue(serialized.contains("00:00:01,000 --> 00:00:03,000\n<i>Hello there!</i>"))
        assertTrue(serialized.contains("- Who is there?\n- It's me!"))
    }

    @Test
    fun stitchingAndTimecodeParsing() {
        val t = SrtParser.parseTimecodeStartEndMs("00:01:02,345 --> 00:01:05,678")
        assertNotNull(t)
        assertEquals(62_345L, t!!.first)
        assertEquals(65_678L, t.second)

        val a = SrtCue(1, "00:00:01,000 --> 00:00:02,000", "I really think that")
        val b = SrtCue(2, "00:00:02,500 --> 00:00:04,000", "we should leave now.")
        assertTrue(SrtParser.shouldStitchWithNext(a, b))

        // Speaker dash prevents stitching
        val c = SrtCue(3, "00:00:02,500 --> 00:00:04,000", "- Wait a second.")
        assertFalse(SrtParser.shouldStitchWithNext(a, c))

        // Terminal punctuation prevents stitching
        val d = SrtCue(1, "00:00:01,000 --> 00:00:02,000", "I know.")
        assertFalse(SrtParser.shouldStitchWithNext(d, b))

        // Gap > 1500ms prevents stitching
        val far = SrtCue(2, "00:00:04,000 --> 00:00:05,000", "we should leave now.")
        assertFalse(SrtParser.shouldStitchWithNext(a, far))
    }

    @Test
    fun balancesLongSingleLineButKeepsMultiLineIntact() {
        val longLine = "Eu realmente acho que precisamos sair desta cidade agora mesmo"
        val balanced = SrtParser.balanceSubtitleLines(longLine, maxCharsPerLine = 42)
        val lines = balanced.split("\n")
        assertEquals(2, lines.size)
        assertTrue(lines[0].length <= 42 && lines[1].length <= 42)

        val dialogue = "- Você vem?\n- Estou indo agora!"
        assertEquals(dialogue, SrtParser.balanceSubtitleLines(dialogue, maxCharsPerLine = 42))
    }

    @Test
    fun extractsRecurringMidSentenceNamesExcludingStopwords() {
        val cues = listOf(
            SrtCue(1, "00:00:01,000 --> 00:00:02,000", "I saw Marcus near the gate."),
            SrtCue(2, "00:00:03,000 --> 00:00:04,000", "Tell Marcus to wait for The captain."),
            SrtCue(3, "00:00:05,000 --> 00:00:06,000", "Why did Marcus leave The room?"),
            SrtCue(4, "00:00:07,000 --> 00:00:08,000", "And The door stayed shut.")
        )
        val names = SrtParser.extractRecurringNames(cues, minOccurrences = 3)
        assertEquals(listOf("Marcus"), names)
    }

    @Test
    fun smartSelectorPromptSanitizationAndHeuristics() {
        // Skip trivial / non-linguistic
        assertFalse(MiniLlmRevisor.shouldCallLlmForSubtitle("[music]", "[música]"))
        assertFalse(MiniLlmRevisor.shouldCallLlmForSubtitle("...", "..."))
        assertFalse(MiniLlmRevisor.shouldCallLlmForSubtitle("OK", "OK"))

        // Always send pronouns even punctuated
        assertTrue(MiniLlmRevisor.shouldCallLlmForSubtitle("She!", "Ela!"))
        assertTrue(MiniLlmRevisor.shouldCallLlmForSubtitle("Him?", "Ele?"))
        assertTrue(MiniLlmRevisor.shouldCallLlmForSubtitle("- Wait!\n- Run!", "- Espera!\n- Corre!"))

        // Dynamic RAM guard
        assertEquals(850L, MiniLlmRevisor.requiredRamMbForModel(200L * 1024L * 1024L))
        assertEquals(950L, MiniLlmRevisor.requiredRamMbForModel(600L * 1024L * 1024L))

        val glossary = listOf(
            GlossaryEntry(id = "g1", originalTerm = "Hiroki", translatedTerm = "Hiroki", genderHint = GenderHint.MASCULINO)
        )
        val prompt = MiniLlmRevisor.buildSubtitleRevisionPrompt(
            prevOriginal = "Where is he?",
            prevPt = "Onde ele está?",
            currentOriginal = "- Wait!\n- Hiroki left!",
            currentDraftPt = "- Espere!\n- A Hiroki saiu!",
            nextOriginal = "Let's follow him.",
            glossary = glossary
        )
        assertTrue(prompt.contains("Anterior (EN): Where is he?"))
        assertTrue(prompt.contains("Anterior (PT): Onde ele está?"))
        assertTrue(prompt.contains("Próxima (EN): Let's follow him."))
        assertTrue(prompt.contains("Hiroki => Hiroki (masc.)"))

        val sanitized = MiniLlmRevisor.sanitizeLlmOutput("Legenda revisada: \"- Espera!\n- O Hiroki saiu!\"", maxLines = 2)
        assertEquals("- Espera!\n- O Hiroki saiu!", sanitized)

        val revisor = MiniLlmRevisor()
        val polished = revisor.applySubtitleHeuristicPolish(
            originalText = "- Wait!\n- Hiroki left!",
            draftPt = "- Espere!\n- A Hiroki saiu!",
            glossary = glossary
        )
        assertEquals("- Espere!\n- O Hiroki saiu!", polished)
    }
}
