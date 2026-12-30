package com.hqtranslate.app.srt

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Base64

data class SrtCheckpoint(
    val fileName: String,
    val sourceLangCode: String,
    val stitchedPairsCount: Int = 0,
    val llmInvokedCount: Int = 0,
    val llmRevisedCount: Int = 0,
    val stage1FailedCount: Int = 0,
    val cues: List<SrtCue>
)

/**
 * Atomic, low-RAM streaming checkpoint store using TSV + pure-Kotlin Base64(UTF-8).
 * Writes to .tmp then renames over the target file (zero org.json overhead, JVM-testable).
 */
class SrtCheckpointStore(private val checkpointFile: File) {

    constructor(cacheDir: File, fileName: String = DEFAULT_FILE_NAME) : this(File(cacheDir, fileName))

    fun hasCheckpoint(): Boolean = checkpointFile.exists() && checkpointFile.length() > 0L

    fun save(checkpoint: SrtCheckpoint) {
        val parent = checkpointFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(checkpointFile.parentFile, "${checkpointFile.name}.tmp")
        BufferedWriter(OutputStreamWriter(FileOutputStream(tmpFile), Charsets.UTF_8)).use { w ->
            w.write("META\t")
            w.write(encode(checkpoint.fileName))
            w.write("\t")
            w.write(encode(checkpoint.sourceLangCode))
            w.write("\t")
            w.write(checkpoint.stitchedPairsCount.toString())
            w.write("\t")
            w.write(checkpoint.llmInvokedCount.toString())
            w.write("\t")
            w.write(checkpoint.llmRevisedCount.toString())
            w.write("\t")
            w.write(checkpoint.stage1FailedCount.toString())
            w.newLine()

            for (cue in checkpoint.cues) {
                w.write("CUE\t")
                w.write(cue.index.toString())
                w.write("\t")
                w.write(encode(cue.timingLine))
                w.write("\t")
                w.write(encode(cue.text))
                w.write("\t")
                w.write(encode(cue.translatedText))
                w.write("\t")
                w.write(if (cue.stage1Done) "1" else "0")
                w.write("\t")
                w.write(if (cue.stage2Done) "1" else "0")
                w.write("\t")
                w.write(if (cue.revisedByLlm) "1" else "0")
                w.newLine()
            }
            w.flush()
        }
        if (checkpointFile.exists() && !tmpFile.renameTo(checkpointFile)) {
            checkpointFile.delete()
            if (!tmpFile.renameTo(checkpointFile)) {
                tmpFile.copyTo(checkpointFile, overwrite = true)
                tmpFile.delete()
            }
        } else if (!checkpointFile.exists()) {
            tmpFile.renameTo(checkpointFile)
        }
    }

    fun load(): SrtCheckpoint? {
        if (!hasCheckpoint()) return null
        return runCatching {
            var fileName = ""
            var sourceLangCode = "en"
            var stitchedPairs = 0
            var llmInvoked = 0
            var llmRevised = 0
            var stage1Failed = 0
            val cues = ArrayList<SrtCue>()

            BufferedReader(InputStreamReader(FileInputStream(checkpointFile), Charsets.UTF_8)).use { r ->
                while (true) {
                    val line = r.readLine() ?: break
                    if (line.isEmpty()) continue
                    val parts = line.split('\t')
                    when (parts.getOrNull(0)) {
                        "META" -> {
                            fileName = decode(parts.getOrNull(1).orEmpty())
                            sourceLangCode = decode(parts.getOrNull(2).orEmpty()).ifBlank { "en" }
                            stitchedPairs = parts.getOrNull(3)?.toIntOrNull() ?: 0
                            llmInvoked = parts.getOrNull(4)?.toIntOrNull() ?: 0
                            llmRevised = parts.getOrNull(5)?.toIntOrNull() ?: 0
                            stage1Failed = parts.getOrNull(6)?.toIntOrNull() ?: 0
                        }
                        "CUE" -> {
                            if (parts.size < 8) continue
                            val index = parts[1].toIntOrNull() ?: continue
                            cues.add(
                                SrtCue(
                                    index = index,
                                    timingLine = decode(parts[2]),
                                    text = decode(parts[3]),
                                    translatedText = decode(parts[4]),
                                    stage1Done = parts[5] == "1",
                                    stage2Done = parts[6] == "1",
                                    revisedByLlm = parts[7] == "1"
                                )
                            )
                        }
                    }
                }
            }
            if (cues.isEmpty()) null else SrtCheckpoint(
                fileName = fileName,
                sourceLangCode = sourceLangCode,
                stitchedPairsCount = stitchedPairs,
                llmInvokedCount = llmInvoked,
                llmRevisedCount = llmRevised,
                stage1FailedCount = stage1Failed,
                cues = cues
            )
        }.getOrNull()
    }

    fun clear() {
        runCatching { checkpointFile.delete() }
        runCatching { File(checkpointFile.parentFile, "${checkpointFile.name}.tmp").delete() }
    }

    companion object {
        const val DEFAULT_FILE_NAME = "srt_checkpoint.tsv"

        private fun encode(value: String): String {
            return Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
        }

        private fun decode(encoded: String): String {
            if (encoded.isEmpty()) return ""
            return String(Base64.getDecoder().decode(encoded), Charsets.UTF_8)
        }
    }
}
