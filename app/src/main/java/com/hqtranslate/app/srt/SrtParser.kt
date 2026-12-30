package com.hqtranslate.app.srt

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

data class SrtCue(
    val index: Int,
    val timingLine: String,
    val text: String,
    val translatedText: String = "",
    val stage1Done: Boolean = false,
    val stage2Done: Boolean = false,
    val revisedByLlm: Boolean = false
)

/**
 * Pure-Kotlin SRT parser, encoding decoder, sentence-stitching helper, line balancer,
 * and recurring proper-name detector (zero Android framework dependencies, JVM-testable).
 */
object SrtParser {

    private val TIMING_REGEX = Regex(
        """^\s*(\d{2}):(\d{2}):(\d{2})[,.](\d{3})\s*-->\s*(\d{2}):(\d{2}):(\d{2})[,.](\d{3}).*$"""
    )
    private val INDEX_ONLY_REGEX = Regex("""^\s*\d+\s*$""")
    private val LEADING_TAGS_REGEX = Regex("""^(?:\s*<(?:i|b|u|font[^>]*|c\.[^>]*)>)+""", RegexOption.IGNORE_CASE)
    private val TRAILING_TAGS_REGEX = Regex("""(?:</(?:i|b|u|font|c)>\s*)+$""", RegexOption.IGNORE_CASE)
    private val ANY_TAG_REGEX = Regex("""</?[a-zA-Z][^>]*>""")
    private val SPEAKER_DASH_REGEX = Regex("""(?m)^\s*[-–—]\s+""")
    private val ENDS_SENTENCE_REGEX = Regex("""[.!?…:;]["'”’\)\]]*\s*$""")
    private val MID_SENTENCE_CAP_REGEX = Regex("""(?<=[a-z,;:—–-]\s)([A-Z][a-z]{2,20})\b""")

    private val STOPWORDS = setOf(
        "The", "And", "But", "For", "Nor", "Yet", "Not", "Yes", "You", "Your", "Yours",
        "She", "Her", "Hers", "His", "Him", "They", "Them", "Their", "Our", "Ours",
        "This", "That", "These", "Those", "What", "When", "Where", "Which", "Who", "Whom",
        "Why", "How", "Here", "There", "Then", "Than", "Now", "Just", "Only", "Also",
        "Very", "More", "Most", "Some", "Any", "All", "Both", "Each", "Few", "Many",
        "Will", "Would", "Can", "Could", "May", "Might", "Must", "Shall", "Should",
        "Did", "Does", "Done", "Was", "Were", "Are", "Has", "Have", "Had", "Been",
        "Being", "Into", "Onto", "From", "With", "Without", "About", "After", "Before",
        "Again", "Never", "Ever", "Still", "Even", "Well", "Good", "Great", "Back",
        "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday",
        "January", "February", "March", "April", "June", "July", "August", "September",
        "October", "November", "December", "God", "Lord", "Sir", "Miss", "Lady",
        "Não", "Sim", "Mas", "Por", "Para", "Com", "Sem", "Uma", "Uns", "Umas",
        "Que", "Quem", "Qual", "Onde", "Quando", "Como", "Isso", "Isto", "Aquilo",
        "Ele", "Ela", "Eles", "Elas", "Você", "Vocês", "Nos", "Nós", "Meu", "Minha",
        "Seu", "Sua", "Esse", "Essa", "Este", "Esta", "Aqui", "Ali", "Agora", "Depois"
    )

    /**
     * Decodes subtitle bytes strictly as UTF-8 (REPORT on malformed/unmappable bytes),
     * falling back automatically to Windows-1252 when legacy ANSI SRT files are loaded.
     */
    fun decodeSubtitleBytes(bytes: ByteArray): String {
        val utf8Decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            utf8Decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            String(bytes, Charset.forName("windows-1252"))
        }
    }

    fun parse(content: String): List<SrtCue> {
        val normalized = content
            .removePrefix("\uFEFF")
            .replace("\r\n", "\n")
            .replace("\r", "\n")
        if (normalized.isBlank()) return emptyList()

        val blocks = normalized.split(Regex("""\n{2,}"""))
        val cues = ArrayList<SrtCue>()
        var nextIndex = 1

        for (rawBlock in blocks) {
            val trimmed = rawBlock.trim()
            if (trimmed.isEmpty()) continue
            val lines = trimmed.split('\n')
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
                SrtCue(
                    index = parsedIndex,
                    timingLine = timingLine,
                    text = textLines
                )
            )
            nextIndex = parsedIndex + 1
        }
        return cues
    }

    fun serialize(cues: List<SrtCue>): String {
        if (cues.isEmpty()) return ""
        val sb = StringBuilder(cues.size * 64)
        for ((idx, cue) in cues.withIndex()) {
            sb.append(cue.index).append('\n')
            sb.append(cue.timingLine).append('\n')
            sb.append(cue.translatedText.ifBlank { cue.text })
            if (idx < cues.lastIndex) {
                sb.append("\n\n")
            } else {
                sb.append('\n')
            }
        }
        return sb.toString()
    }

    /**
     * Parses start and end timestamps in milliseconds from an SRT timing line.
     */
    fun parseTimecodeStartEndMs(timingLine: String): Pair<Long, Long>? {
        val m = TIMING_REGEX.matchEntire(timingLine.trim()) ?: return null
        val startMs = m.groupValues[1].toLong() * 3_600_000L +
            m.groupValues[2].toLong() * 60_000L +
            m.groupValues[3].toLong() * 1_000L +
            m.groupValues[4].toLong()
        val endMs = m.groupValues[5].toLong() * 3_600_000L +
            m.groupValues[6].toLong() * 60_000L +
            m.groupValues[7].toLong() * 1_000L +
            m.groupValues[8].toLong()
        return startMs to endMs
    }

    /**
     * Returns true when curr and next are likely a single sentence split across two cues
     * (no terminal punctuation at end of curr, no speaker dash starting next, gap <= maxGapMs).
     */
    fun shouldStitchWithNext(curr: SrtCue, next: SrtCue, maxGapMs: Long = 1500L): Boolean {
        val currTimes = parseTimecodeStartEndMs(curr.timingLine) ?: return false
        val nextTimes = parseTimecodeStartEndMs(next.timingLine) ?: return false
        val gap = nextTimes.first - currTimes.second
        if (gap < 0L || gap > maxGapMs) return false

        val (_, currPlain, _) = stripOuterTags(curr.text)
        val (_, nextPlain, _) = stripOuterTags(next.text)
        if (currPlain.isBlank() || nextPlain.isBlank()) return false
        if (ENDS_SENTENCE_REGEX.containsMatchIn(currPlain)) return false
        if (SPEAKER_DASH_REGEX.containsMatchIn(nextPlain) || nextPlain.startsWith("-")) return false
        if (currPlain.startsWith("[") || currPlain.startsWith("(")) return false
        if (nextPlain.startsWith("[") || nextPlain.startsWith("(")) return false
        return true
    }

    /**
     * Extracts outer simple formatting tags (e.g. <i>...</i>) and removes inline tags.
     */
    fun stripOuterTags(text: String): Triple<String, String, String> {
        val prefix = LEADING_TAGS_REGEX.find(text)?.value.orEmpty()
        val withoutPrefix = text.removePrefix(prefix)
        val suffix = TRAILING_TAGS_REGEX.find(withoutPrefix)?.value.orEmpty()
        val body = withoutPrefix.removeSuffix(suffix)
        val cleanBody = body.replace(ANY_TAG_REGEX, "").trim()
        return Triple(prefix, cleanBody, suffix)
    }

    /**
     * Balances a single long subtitle line into 2 lines near the middle (<= maxCharsPerLine when possible).
     * Leaves existing multi-line dialogues untouched.
     */
    fun balanceSubtitleLines(text: String, maxCharsPerLine: Int = 42): String {
        val normalized = text.replace("\r\n", "\n").replace("\r", "\n").trim()
        if (normalized.isEmpty() || normalized.contains('\n')) return normalized
        if (normalized.length <= maxCharsPerLine) return normalized

        val mid = normalized.length / 2
        var bestSpace = -1
        var bestDist = Int.MAX_VALUE
        for (i in normalized.indices) {
            if (normalized[i] == ' ') {
                val dist = kotlin.math.abs(i - mid)
                if (dist < bestDist) {
                    bestDist = dist
                    bestSpace = i
                }
            }
        }
        if (bestSpace <= 0 || bestSpace >= normalized.lastIndex) return normalized
        return normalized.substring(0, bestSpace).trimEnd() + "\n" +
            normalized.substring(bestSpace + 1).trimStart()
    }

    /**
     * Detects recurring capitalized proper names appearing mid-sentence (excluding stopwords),
     * so the user can pin them to the Glossary with one tap.
     */
    fun extractRecurringNames(cues: List<SrtCue>, minOccurrences: Int = 3): List<String> {
        val counts = HashMap<String, Int>()
        for (cue in cues) {
            val (_, plain, _) = stripOuterTags(cue.text)
            val singleLine = plain.replace('\n', ' ')
            for (match in MID_SENTENCE_CAP_REGEX.findAll(singleLine)) {
                val word = match.groupValues[1]
                if (word in STOPWORDS) continue
                counts[word] = (counts[word] ?: 0) + 1
            }
        }
        return counts.entries
            .filter { it.value >= minOccurrences }
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key }
    }
}
