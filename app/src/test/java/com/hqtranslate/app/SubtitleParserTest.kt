package com.hqtranslate.app

import com.hqtranslate.app.core.SubtitleFormat
import com.hqtranslate.app.core.SubtitleParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubtitleParserTest {

    @Test
    fun parsesAndSerializesSrtWithBomAndMultiline() {
        val raw = "\uFEFF1\r\n00:00:01,000 --> 00:00:03,500\r\nHello world!\r\nSecond line.\r\n\r\n" +
            "2\r\n00:00:04,000 --> 00:00:06,200\r\n<i>Watch out!</i>\r\n"

        val doc = SubtitleParser.parse(raw, "episode01.srt")
        assertEquals(SubtitleFormat.SRT, doc.format)
        assertEquals(2, doc.cues.size)
        assertEquals("00:00:01,000 --> 00:00:03,500", doc.cues[0].timingLine)
        assertEquals("Hello world!\nSecond line.", doc.cues[0].text)

        val (pre, clean, suf) = SubtitleParser.stripTagsForTranslation(doc.cues[1].text)
        assertEquals("<i>", pre)
        assertEquals("Watch out!", clean)
        assertEquals("</i>", suf)

        val translatedDoc = doc.copy(
            cues = listOf(
                doc.cues[0].copy(translatedText = "Olá mundo!\nSegunda linha."),
                doc.cues[1].copy(translatedText = "${pre}Cuidado!${suf}")
            )
        )
        val out = SubtitleParser.serialize(translatedDoc, bilingual = false)
        assertTrue(out.contains("1\n00:00:01,000 --> 00:00:03,500\nOlá mundo!\nSegunda linha."))
        assertTrue(out.contains("2\n00:00:04,000 --> 00:00:06,200\n<i>Cuidado!</i>"))
    }

    @Test
    fun parsesVttIgnoringNotesAndSupportsBilingualMode() {
        val raw = """
            WEBVTT

            NOTE This is a comment

            00:00:02.000 --> 00:00:05.000
            Let's go!
        """.trimIndent()

        val doc = SubtitleParser.parse(raw, "sample.vtt")
        assertEquals(SubtitleFormat.VTT, doc.format)
        assertEquals(1, doc.cues.size)

        val updated = doc.copy(
            cues = listOf(doc.cues[0].copy(translatedText = "Vamos lá!"))
        )
        val out = SubtitleParser.serialize(updated, bilingual = true)
        assertTrue(out.startsWith("WEBVTT\n\n"))
        assertTrue(out.contains("00:00:02.000 --> 00:00:05.000\nLet's go!\nVamos lá!"))
    }

    @Test
    fun buildsCleanOutputFileName() {
        assertEquals("anime.ep1.pt.srt", SubtitleParser.buildOutputFileName("anime.ep1.srt", SubtitleFormat.SRT))
        assertEquals("legenda.pt.vtt", SubtitleParser.buildOutputFileName(null, SubtitleFormat.VTT))
    }
}
