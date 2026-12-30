package com.hqtranslate.app

import com.hqtranslate.app.srt.SrtCheckpoint
import com.hqtranslate.app.srt.SrtCheckpointStore
import com.hqtranslate.app.srt.SrtCue
import com.hqtranslate.app.srt.SrtParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SrtLargeFileStressTest {

    @Test
    fun roundTrips1500CuesThroughParserCheckpointAndSerializer() {
        val count = 1500
        val sb = StringBuilder(count * 80)
        var tMs = 1000L
        for (i in 1..count) {
            val start = formatTime(tMs)
            val end = formatTime(tMs + 1800L)
            tMs += 2100L
            sb.append(i).append("\r\n")
            sb.append(start).append(" --> ").append(end).append("\r\n")
            if (i % 5 == 0) {
                sb.append("- Hey Elena, wait!\r\n- I'm right behind you!\r\n\r\n")
            } else if (i % 3 == 0) {
                sb.append("<i>I saw Elena near the north gate.</i>\r\n\r\n")
            } else {
                sb.append("We really need to find out what happened to Elena before sunrise.\r\n\r\n")
            }
        }

        val decoded = SrtParser.decodeSubtitleBytes(sb.toString().toByteArray(Charsets.UTF_8))
        val cues = SrtParser.parse(decoded)
        assertEquals(count, cues.size)

        val names = SrtParser.extractRecurringNames(cues, minOccurrences = 3)
        assertTrue("Expected Elena in recurring names: $names", names.contains("Elena"))

        val processed = cues.mapIndexed { idx, cue ->
            val translated = if (idx % 5 == 4) {
                "- Ei Elena, espera!\n- Estou logo atrás de você!"
            } else {
                SrtParser.balanceSubtitleLines(
                    "Precisamos mesmo descobrir o que aconteceu com a Elena antes do sol nascer.",
                    maxCharsPerLine = 42
                )
            }
            cue.copy(
                translatedText = translated,
                stage1Done = true,
                stage2Done = idx < 1000,
                revisedByLlm = idx % 2 == 0
            )
        }

        val tmpDir = Files.createTempDirectory("srt_stress_test").toFile()
        try {
            val store = SrtCheckpointStore(File(tmpDir, SrtCheckpointStore.DEFAULT_FILE_NAME))
            val saved = SrtCheckpoint(
                fileName = "episode_full.srt",
                sourceLangCode = "en",
                stitchedPairsCount = 42,
                llmInvokedCount = 600,
                llmRevisedCount = 480,
                stage1FailedCount = 0,
                cues = processed
            )
            store.save(saved)
            assertTrue(store.hasCheckpoint())

            val loaded = store.load()
            assertNotNull(loaded)
            assertEquals("episode_full.srt", loaded!!.fileName)
            assertEquals(42, loaded.stitchedPairsCount)
            assertEquals(600, loaded.llmInvokedCount)
            assertEquals(480, loaded.llmRevisedCount)
            assertEquals(count, loaded.cues.size)
            assertEquals(processed[4].translatedText, loaded.cues[4].translatedText)
            assertEquals(processed[1499].stage1Done, loaded.cues[1499].stage1Done)

            val output = SrtParser.serialize(loaded.cues)
            assertTrue(output.contains("1500\n"))
            assertTrue(output.contains("- Ei Elena, espera!\n- Estou logo atrás de você!"))

            store.clear()
            assertNull(store.load())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun formatTime(ms: Long): String {
        val h = ms / 3_600_000L
        val m = (ms % 3_600_000L) / 60_000L
        val s = (ms % 60_000L) / 1000L
        val rem = ms % 1000L
        return String.format("%02d:%02d:%02d,%03d", h, m, s, rem)
    }
}
