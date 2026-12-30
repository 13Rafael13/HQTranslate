package com.hqtranslate.app.core

enum class SubtitleFormat(val extension: String, val mimeType: String, val label: String) {
    SRT("srt", "application/x-subrip", "SRT"),
    VTT("vtt", "text/vtt", "VTT")
}

data class SubtitleCue(
    val index: Int,
    val timingLine: String,
    val text: String,
    val translatedText: String = ""
)

data class SubtitleDocument(
    val format: SubtitleFormat,
    val header: String = "",
    val cues: List<SubtitleCue>
)

/**
 * Pure-logic parser and serializer for .srt (SubRip) and .vtt (WebVTT) subtitle files.
 * - Handles UTF-8 BOM, CRLF/CR/LF line endings, multi-line cues, and VTT headers/NOTE blocks.
 * - Preserves exact timestamp lines and optional simple formatting tags (<i>, <b>, <u>) when
 *   stripping tags for offline translation.
 */
object SubtitleParser {

    private val TIMING_REGEX = Regex(
        """^\s*\d{1,2}:\d{2}(?::\d{2})?[,.]\d{3}\s*-->\s*\d{1,2}:\d{2}(?::\d{2})?[,.]\d{3}.*$"""
    )
    private val INDEX_ONLY_REGEX = Regex("""^\s*\d+\s*$""")
    private val LEADING_TAGS_REGEX = Regex("""^(?:\s*<(?:i|b|u|font[^>]*|c\.[^>]*)>)+""", RegexOption.IGNORE_CASE)
    private val TRAILING_TAGS_REGEX = Regex("""(?:</(?:i|b|u|font|c)>\s*)+$""", RegexOption.IGNORE_CASE)
    private val ANY_TAG_REGEX = Regex("""</?[a-zA-Z][^>]*>""")

    fun detectFormat(fileName: String?, content: String): SubtitleFormat {
        val ext = fileName?.substringAfterLast('.', "")?.lowercase().orEmpty()
        if (ext == "vtt") return SubtitleFormat.VTT
        if (ext == "srt") return SubtitleFormat.SRT
        val clean = content.removePrefix("\uFEFF").trimStart()
        return if (clean.startsWith("WEBVTT", ignoreCase = true)) {
            SubtitleFormat.VTT
        } else {
            SubtitleFormat.SRT
        }
    }

    fun parse(content: String, fileName: String? = null): SubtitleDocument {
        val format = detectFormat(fileName, content)
        val normalized = content
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")

        val blocks = normalized.split(Regex("""\n{2,}"""))
        val cues = ArrayList<SubtitleCue>()
        var header = ""
        var nextIndex = 1

        for ((blockIdx, rawBlock) in blocks.withIndex()) {
            val trimmed = rawBlock.trim()
            if (trimmed.isEmpty()) continue
            val lines = trimmed.split('\n')

            if (format == SubtitleFormat.VTT && blockIdx == 0 &&
                lines.first().trim().startsWith("WEBVTT", ignoreCase = true)
            ) {
                header = lines.joinToString("\n")
                continue
            }
            if (format == SubtitleFormat.VTT && lines.first().trim().startsWith("NOTE")) {
                continue
            }

            val timingPos = lines.indexOfFirst { TIMING_REGEX.matches(it) }
            if (timingPos < 0) continue

            val parsedIndex = if (timingPos > 0 && INDEX_ONLY_REGEX.matches(lines[timingPos - 1])) {
                lines[timingPos - 1].trim().toIntOrNull() ?: nextIndex
            } else {
                nextIndex
            }
            val timingLine = lines[timingPos].trim()
            val textLines = lines.drop(timingPos + 1).joinToString("\n").trim()
            if (textLines.isEmpty()) continue

            cues.add(
                SubtitleCue(
                    index = parsedIndex,
                    timingLine = timingLine,
                    text = textLines
                )
            )
            nextIndex = parsedIndex + 1
        }

        if (format == SubtitleFormat.VTT && header.isEmpty()) {
            header = "WEBVTT"
        }

        return SubtitleDocument(format = format, header = header, cues = cues)
    }

    /**
     * Extracts outer formatting tags (e.g. <i>...</i>) and removes inline tags so the offline
     * translator receives clean dialogue text.
     */
    fun stripTagsForTranslation(text: String): Triple<String, String, String> {
        val prefix = LEADING_TAGS_REGEX.find(text)?.value.orEmpty()
        val withoutPrefix = text.removePrefix(prefix)
        val suffix = TRAILING_TAGS_REGEX.find(withoutPrefix)?.value.orEmpty()
        val body = withoutPrefix.removeSuffix(suffix)
        val cleanBody = body.replace(ANY_TAG_REGEX, "").trim()
        return Triple(prefix, cleanBody, suffix)
    }

    fun formatCueText(cue: SubtitleCue, bilingual: Boolean): String {
        val translated = cue.translatedText.ifBlank { cue.text }
        return if (bilingual && cue.translatedText.isNotBlank() &&
            !cue.translatedText.equals(cue.text, ignoreCase = true)
        ) {
            "${cue.text}\n$translated"
        } else {
            translated
        }
    }

    fun serialize(doc: SubtitleDocument, bilingual: Boolean = false): String {
        val sb = StringBuilder()
        if (doc.format == SubtitleFormat.VTT) {
            sb.append(doc.header.ifBlank { "WEBVTT" }).append("\n\n")
        }
        for ((idx, cue) in doc.cues.withIndex()) {
            if (doc.format == SubtitleFormat.SRT) {
                sb.append(cue.index).append('\n')
            }
            sb.append(cue.timingLine).append('\n')
            sb.append(formatCueText(cue, bilingual))
            if (idx < doc.cues.lastIndex) {
                sb.append("\n\n")
            } else {
                sb.append('\n')
            }
        }
        return sb.toString()
    }

    fun buildOutputFileName(inputName: String?, format: SubtitleFormat, targetLang: String = "pt"): String {
        val base = inputName
            ?.substringBeforeLast('.')
            ?.takeIf { it.isNotBlank() }
            ?: "legenda"
        return "${base}.${targetLang}.${format.extension}"
    }
}
