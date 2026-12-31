package com.hqtranslate.app

import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.srt.SrtCheckpoint
import com.hqtranslate.app.srt.SrtCheckpointStore
import com.hqtranslate.app.srt.SrtCue
import com.hqtranslate.app.srt.SrtParser
import com.hqtranslate.app.translation.MiniLlmRevisor
import com.hqtranslate.app.translation.PortugueseOrthography
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files

class PortugueseOrthographyAndLargeSrtTest {

    @Test
    fun fixesAcordoOrtograficoTyposPunctuationAndPreservesNumbers() {
        assertEquals(
            "Tive uma ideia tranquila e frequente!",
            PortugueseOrthography.normalizeLine("tive uma idéia tranqüila e freqüente !!", "I had a calm idea!")
        )
        assertEquals(
            "Por isso, de repente, com certeza vamos vencer...",
            PortugueseOrthography.normalizeLine("porisso , derepente , comcerteza vamos vencer.", "So suddenly...")
        )
        assertEquals(
            "Sim. Vamos às 12:30 com 3.5 litros!",
            PortugueseOrthography.normalizeLine("sim.Vamos às 12:30 com 3.5 litros !!", "Yes. Let's go!")
        )
        assertEquals(
            "O quê?!",
            PortugueseOrthography.normalizeLine("o quê !?", "What?!")
        )
        assertEquals(
            "Não acredito...",
            PortugueseOrthography.normalizeLine("nao acredito....", "I don't believe it...")
        )
        assertEquals(
            "Você e vocês têm razão: ninguém viu.",
            PortugueseOrthography.normalizeLine("voce e voces têm razão:ninguem viu.", "You are right:")
        )
        // English word "ate" must NOT be mangled to "até"
        assertEquals(
            "She ate it",
            PortugueseOrthography.normalizeLine("She ate it", "She ate it")
        )
        // Pre-2009 verbs & nouns
        assertEquals(
            "Eles creem no voo heroico e leem a sequência.",
            PortugueseOrthography.normalizeLine("eles crêem no vôo heróico e lêem a seqüência.", "They believe.")
        )
        // Unspaced hyphen/dash words
        assertEquals(
            "Você pode fazê-lo, mas é uma exceção.",
            PortugueseOrthography.normalizeLine("você pode faze-lo, mas é uma excessão.", "You can do it.")
        )
        // Lowercase domains must stay intact
        assertEquals(
            "Acesse google.com agora!",
            PortugueseOrthography.normalizeLine("acesse google.com agora!", "Visit google.com now!")
        )
    }

    @Test
    fun preservesItalicTagsAndNormalizesSpeakerDashes() {
        val revisor = MiniLlmRevisor()
        val glossary = listOf(
            GlossaryEntry(id = "g1", originalTerm = "Hiroki", translatedTerm = "Hiroki", genderHint = GenderHint.MASCULINO),
            GlossaryEntry(id = "g2", originalTerm = "Elena", translatedTerm = "Elena", genderHint = GenderHint.FEMININO)
        )

        val polishedItalicDash = revisor.applySubtitleHeuristicPolish(
            originalText = "<i>- Wait?!</i>\n<i>- Hiroki left!</i>",
            draftPt = "<i>—espere !?</i>\n<i>-A Hiroki saiu !!</i>",
            glossary = glossary
        )
        assertEquals(
            "<i>- Espere?!</i>\n<i>- O Hiroki saiu!</i>",
            polishedItalicDash
        )

        val polishedGender = revisor.applySubtitleHeuristicPolish(
            originalText = "- Did you see Elena?\n- Yeah, she had a great idea!",
            draftPt = "-Você viu o Elena ?\n- Sim,ela teve uma idéia tranqüila!!",
            glossary = glossary
        )
        assertEquals(
            "- Você viu a Elena?\n- Sim, ela teve uma ideia tranquila!",
            polishedGender
        )
    }

    @Test
    fun fullEndToEndStressTestWith2000CueLargeSrtFile() {
        val cueCount = 2000
        val sb = StringBuilder(cueCount * 100)
        var tMs = 500L

        // Build a large realistic 2,000-cue SRT with BOM, CRLF, italics, dashes, stitching,
        // long lines, recurring proper names, [music], and pronoun-only cues.
        sb.append('\uFEFF')
        for (i in 1..cueCount) {
            val start = formatTime(tMs)
            val end = formatTime(tMs + 1600L)
            tMs += 1900L // 300ms gap => stitchable when no terminal punctuation

            sb.append(i).append("\r\n")
            sb.append(start).append(" --> ").append(end).append("\r\n")
            when {
                i % 20 == 0 -> sb.append("[music]\r\n\r\n")
                i % 17 == 0 -> sb.append("She!\r\n\r\n")
                i % 10 == 1 -> sb.append("I really think that Hiroki\r\n\r\n")
                i % 10 == 2 -> sb.append("will find Elena before sunrise.\r\n\r\n")
                i % 5 == 0 -> sb.append("<i>- Wait for me, Hiroki?!</i>\r\n<i>- Calm down, Elena!</i>\r\n\r\n")
                else -> sb.append("This is a very long subtitle line about Hiroki and Elena traveling together through the night.\r\n\r\n")
            }
        }

        val tmpDir = Files.createTempDirectory("srt_2000_stress").toFile()
        try {
            val inputFile = File(tmpDir, "filme_grande_teste.srt")
            inputFile.writeBytes(sb.toString().toByteArray(Charsets.UTF_8))
            assertTrue("Generated SRT should be > 100KB", inputFile.length() > 100_000L)

            val t0 = System.nanoTime()
            val decoded = SrtParser.decodeSubtitleBytes(inputFile.readBytes())
            val cues = SrtParser.parse(decoded)
            assertEquals(cueCount, cues.size)

            val names = SrtParser.extractRecurringNames(cues, minOccurrences = 3)
            assertTrue("Expected Hiroki in names: $names", names.contains("Hiroki"))
            assertTrue("Expected Elena in names: $names", names.contains("Elena"))

            val glossary = listOf(
                GlossaryEntry(id = "h", originalTerm = "Hiroki", translatedTerm = "Hiroki", genderHint = GenderHint.MASCULINO),
                GlossaryEntry(id = "e", originalTerm = "Elena", translatedTerm = "Elena", genderHint = GenderHint.FEMININO)
            )
            val revisor = MiniLlmRevisor()

            var stitchedCount = 0
            var llmEligibleCount = 0
            val processed = ArrayList<SrtCue>(cueCount)
            var idx = 0
            while (idx < cues.size) {
                val curr = cues[idx]
                val next = cues.getOrNull(idx + 1)
                if (next != null && SrtParser.shouldStitchWithNext(curr, next)) {
                    stitchedCount++
                    val draftA = "Eu realmente acho que a Hiroki"
                    val draftB = "vai encontrar o Elena antes do amanhecer."
                    processed.add(
                        curr.copy(
                            translatedText = revisor.applySubtitleHeuristicPolish(curr.text, draftA, glossary),
                            stage1Done = true,
                            stage2Done = true
                        )
                    )
                    processed.add(
                        next.copy(
                            translatedText = revisor.applySubtitleHeuristicPolish(next.text, draftB, glossary),
                            stage1Done = true,
                            stage2Done = true
                        )
                    )
                    idx += 2
                    continue
                }

                val simulatedDraft = when {
                    curr.text == "[music]" -> "[música]"
                    curr.text == "She!" -> "Ela!"
                    curr.text.startsWith("<i>- Wait") -> "<i>—espere por mim,a Hiroki !?</i>\n<i>- fica tranqüila ,o Elena !!</i>"
                    else -> "porisso tive uma idéia tranqüila sobre o Elena e a Hiroki viajando juntos até as 12:30."
                }
                if (MiniLlmRevisor.shouldCallLlmForSubtitle(curr.text, simulatedDraft)) {
                    llmEligibleCount++
                }
                val polished = revisor.applySubtitleHeuristicPolish(curr.text, simulatedDraft, glossary)
                val balanced = SrtParser.balanceSubtitleLines(polished, maxCharsPerLine = 42)
                processed.add(
                    curr.copy(
                        translatedText = balanced,
                        stage1Done = true,
                        stage2Done = true
                    )
                )
                idx++
            }

            // Checkpoint round-trip on all 2,000 cues
            val store = SrtCheckpointStore(File(tmpDir, SrtCheckpointStore.DEFAULT_FILE_NAME))
            store.save(
                SrtCheckpoint(
                    fileName = inputFile.name,
                    sourceLangCode = "en",
                    stitchedPairsCount = stitchedCount,
                    llmInvokedCount = llmEligibleCount,
                    llmRevisedCount = llmEligibleCount,
                    stage1FailedCount = 0,
                    cues = processed
                )
            )
            val restored = store.load()
            assertNotNull(restored)
            assertEquals(cueCount, restored!!.cues.size)
            assertEquals(stitchedCount, restored.stitchedPairsCount)

            val outputSrt = SrtParser.serialize(restored.cues)
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000L

            // Sanity & orthography assertions across the ENTIRE 2,000-cue output
            assertTrue("Expected >= 150 stitched pairs, got $stitchedCount", stitchedCount >= 150)
            assertFalse("No old 'idéia' should remain", outputSrt.contains("idéia"))
            assertFalse("No old 'tranqüila' should remain", outputSrt.contains("tranqüila"))
            assertFalse("No fused 'porisso' should remain", outputSrt.contains("porisso"))
            assertFalse("No wrong gender 'a Hiroki' should remain", outputSrt.contains("a Hiroki", ignoreCase = true))
            assertFalse("No wrong gender 'o Elena' should remain", outputSrt.contains("o Elena", ignoreCase = true))
            assertTrue("Italic + dash preserved cleanly", outputSrt.contains("<i>- Espere por mim, o Hiroki?!</i>"))
            assertTrue("Second speaker dash preserved cleanly", outputSrt.contains("<i>- Fica tranquila, a Elena!</i>"))
            assertTrue("Time 12:30 preserved untouched", outputSrt.contains("12:30"))
            assertTrue("2,000-cue test should complete quickly (< 5000ms), took ${elapsedMs}ms", elapsedMs < 5000L)

            println(
                "SRT_STRESS_REPORT cues=$cueCount fileBytes=${inputFile.length()} " +
                    "stitchedPairs=$stitchedCount llmEligible=$llmEligibleCount " +
                    "outputBytes=${outputSrt.toByteArray(Charsets.UTF_8).size} elapsedMs=$elapsedMs"
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun legacyWindows1252LargeSrtDecodesCorrectly() {
        val text = "1\r\n00:00:01,000 --> 00:00:03,000\r\nNão é possível, coração!\r\n"
        val ansiBytes = text.toByteArray(Charset.forName("windows-1252"))
        val decoded = SrtParser.decodeSubtitleBytes(ansiBytes)
        val cues = SrtParser.parse(decoded)
        assertEquals(1, cues.size)
        assertEquals("Não é possível, coração!", cues[0].text)
    }

    private fun formatTime(ms: Long): String {
        val h = ms / 3_600_000L
        val m = (ms % 3_600_000L) / 60_000L
        val s = (ms % 60_000L) / 1000L
        val rem = ms % 1000L
        return String.format("%02d:%02d:%02d,%03d", h, m, s, rem)
    }
}
