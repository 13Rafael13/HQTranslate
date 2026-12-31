package com.hqtranslate.app.translation

import android.app.ActivityManager
import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

enum class LlmEngineStatus(val labelPt: String) {
    UNLOADED("Descarregada (0 MB RAM)"),
    HEURISTIC_ONLY("Revisor Leve Ativo (~0 MB RAM)"),
    LOADED("Revisor Contexto Ativo"),
    SKIPPED_LOW_RAM("Pulada: RAM livre insuficiente"),
    ERROR("Erro no revisor")
}

/**
 * Stage 2: Lightweight Context & Glossary Revisor ("ajustadora") with optional on-demand
 * MediaPipe Mini-LLM inference (0.5B-1B .task/.bin) for SRT subtitles.
 * Designed for 4GB RAM phones where swap/RAM Plus does not accelerate LLMs:
 *  - Guards native MediaPipe generateResponse() and close() with inferenceLock to prevent SIGSEGV.
 *  - Checks physical free RAM dynamically against requiredRamMbForModel(fileSizeBytes).
 *  - Preserves multi-line dialogues and speaker dashes ("- ") in prompts, heuristics, and sanitization.
 */
class MiniLlmRevisor(private val appContext: Context? = null) {

    private val inferenceLock = Any()

    @Volatile
    private var llmInference: LlmInference? = null

    @Volatile
    private var loadedModelPath: String = ""

    @Volatile
    var status: LlmEngineStatus = LlmEngineStatus.HEURISTIC_ONLY
        private set

    fun isModelLoaded(): Boolean = synchronized(inferenceLock) { llmInference != null }

    fun availablePhysicalRamMb(): Long {
        val ctx = appContext ?: return 0L
        return runCatching {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.availMem / (1024L * 1024L)
        }.getOrDefault(0L)
    }

    /**
     * Loads a local MediaPipe .task/.bin model only if physical free RAM meets the dynamic requirement.
     * Returns true if the model is ready for inference.
     */
    fun loadModel(modelPath: String): Boolean {
        val cleanPath = modelPath.trim()
        if (cleanPath.isEmpty()) {
            status = LlmEngineStatus.HEURISTIC_ONLY
            return false
        }
        val file = File(cleanPath)
        if (!file.exists() || !file.isFile || file.length() <= 0L) {
            status = LlmEngineStatus.ERROR
            return false
        }

        val requiredMb = requiredRamMbForModel(file.length())
        val availMb = availablePhysicalRamMb()
        if (appContext != null && availMb > 0L && availMb < requiredMb) {
            status = LlmEngineStatus.SKIPPED_LOW_RAM
            return false
        }

        synchronized(inferenceLock) {
            if (llmInference != null && loadedModelPath == cleanPath) {
                status = LlmEngineStatus.LOADED
                return true
            }
            closeLocked()
            return try {
                val options = LlmInference.LlmInferenceOptions.builder()
                    .setModelPath(cleanPath)
                    .setMaxTokens(512)
                    .build()
                llmInference = LlmInference.createFromOptions(appContext, options)
                loadedModelPath = cleanPath
                status = LlmEngineStatus.LOADED
                true
            } catch (_: Throwable) {
                llmInference = null
                loadedModelPath = ""
                status = LlmEngineStatus.ERROR
                false
            }
        }
    }

    fun shouldRevise(originalEn: String, draftPt: String): Boolean {
        if (draftPt.isBlank()) return false
        val words = originalEn.trim().split(WHITESPACE_REGEX).filter { it.isNotBlank() }
        if (words.size <= 2 && originalEn.length <= 12) return false
        return true
    }

    suspend fun reviseBubble(
        originalEn: String,
        draftPt: String,
        recentContext: List<BubbleHistoryItem>,
        glossary: List<GlossaryEntry>,
        maxCharsHint: Int
    ): Pair<String, Boolean> = withContext(Dispatchers.Default) {
        if (draftPt.isBlank()) {
            return@withContext draftPt to false
        }

        status = LlmEngineStatus.LOADED
        val polished = applyComicHeuristicPolish(
            originalEn = originalEn,
            draftPt = draftPt,
            recentContext = recentContext,
            glossary = glossary,
            maxCharsHint = maxCharsHint
        )
        return@withContext polished to (polished != draftPt)
    }

    /**
     * Revises a single SRT subtitle cue using an optional loaded Mini-LLM and multi-line-safe
     * heuristics. Returns Pair(finalText, wasRevisedByLlm).
     */
    suspend fun reviseSubtitleCue(
        prevOriginal: String?,
        prevPt: String?,
        currentOriginal: String,
        currentDraftPt: String,
        nextOriginal: String?,
        glossary: List<GlossaryEntry>
    ): Pair<String, Boolean> = withContext(Dispatchers.Default) {
        if (currentDraftPt.isBlank()) return@withContext currentDraftPt to false

        val origLineCount = currentOriginal.lines().count { it.isNotBlank() }.coerceAtLeast(1)
        val maxLines = maxOf(origLineCount, currentDraftPt.lines().count { it.isNotBlank() }).coerceIn(1, 4)

        var usedLlm = false
        var candidate = currentDraftPt

        if (isModelLoaded() && shouldCallLlmForSubtitle(currentOriginal, currentDraftPt)) {
            val prompt = buildSubtitleRevisionPrompt(
                prevOriginal = prevOriginal,
                prevPt = prevPt,
                currentOriginal = currentOriginal,
                currentDraftPt = currentDraftPt,
                nextOriginal = nextOriginal,
                glossary = glossary
            )
            val rawResponse = synchronized(inferenceLock) {
                try {
                    llmInference?.generateResponse(prompt)
                } catch (_: Throwable) {
                    null
                }
            }
            if (!rawResponse.isNullOrBlank()) {
                val sanitized = sanitizeLlmOutput(rawResponse, maxLines = maxLines)
                if (sanitized.isNotBlank()) {
                    candidate = sanitized
                    usedLlm = true
                }
            }
        }

        val polished = applySubtitleHeuristicPolish(
            originalText = currentOriginal,
            draftPt = candidate,
            glossary = glossary
        )
        polished to usedLlm
    }

    @Volatile
    private var lastGlossaryKey: List<GlossaryEntry>? = null
    @Volatile
    private var lastCompiledGlossary: List<Pair<Regex, String>> = emptyList()

    private fun getCompiledGlossary(glossary: List<GlossaryEntry>): List<Pair<Regex, String>> {
        if (glossary.isEmpty()) return emptyList()
        if (glossary === lastGlossaryKey) return lastCompiledGlossary
        val compiled = glossary.mapNotNull { entry ->
            val term = entry.originalTerm
            if (term.isBlank()) return@mapNotNull null
            val hasNonAscii = term.any { it.code >= 128 }
            val pattern = if (hasNonAscii) Regex.escape(term) else "\\b${Regex.escape(term)}\\b"
            Regex(pattern, RegexOption.IGNORE_CASE) to Regex.escapeReplacement(entry.effectiveTarget)
        }
        lastGlossaryKey = glossary
        lastCompiledGlossary = compiled
        return compiled
    }

    internal fun applyComicHeuristicPolish(
        originalEn: String,
        draftPt: String,
        recentContext: List<BubbleHistoryItem> = emptyList(),
        glossary: List<GlossaryEntry> = emptyList(),
        maxCharsHint: Int = 80
    ): String {
        var text = draftPt.trim().replace(WHITESPACE_REGEX, " ")

        // 1) Always enforce glossary targets (character names & fixed comic terms)
        text = applyGlossary(text, glossary)

        // 2) Always enforce gender consistency based on glossary hints + recent context
        text = applyGenderConsistency(text, glossary, recentContext)

        // 2.5) Always fix literal Portuguese mistranslations & stray leading dots via ComicIdiomsDictionary
        text = ComicIdiomsDictionary.fixLiteralPortugueseMistakes(originalEn, text)

        // 3) Natural Brazilian Portuguese comic-book phrasing (skip idiom list on trivial 1-2 word bubbles)
        if (shouldRevise(originalEn, draftPt)) {
            for ((pattern, replacement) in COMIC_REPLACEMENTS) {
                text = pattern.replace(text, replacement)
            }

            // Compact filler words if translation is noticeably longer than bubble budget
            if (text.length > maxCharsHint + 10) {
                text = text
                    .replace(LEADING_EU_REGEX, "")
                    .replace(PARA_VOCE_REGEX, " pra você")
                    .trim()
            }
        }

        // 4) PT-BR orthography, punctuation spacing, emphatic punctuation & capitalization
        text = PortugueseOrthography.normalizeLine(text, originalEn)

        return text
    }

    /**
     * Multi-line-safe heuristic polish for SRT subtitles.
     * Preserves outer simple HTML tags (<i>...</i>), line breaks ("\n"), speaker dashes ("- "),
     * and applies PT-BR orthography rules line by line.
     */
    internal fun applySubtitleHeuristicPolish(
        originalText: String,
        draftPt: String,
        glossary: List<GlossaryEntry> = emptyList()
    ): String {
        if (draftPt.isBlank()) return draftPt
        val normalized = draftPt.replace("\r\n", "\n").replace("\r", "\n")
        val origLines = originalText.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        val draftLines = normalized.split("\n")
        val compiledGlossary = getCompiledGlossary(glossary)

        return draftLines.mapIndexed { idx, rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) return@mapIndexed ""

            val (preTag, rawBody, sufTag) = com.hqtranslate.app.srt.SrtParser.stripOuterTags(trimmed)
            val origRaw = origLines.getOrElse(idx) { originalText }.trim()
            val (_, origPlain, _) = com.hqtranslate.app.srt.SrtParser.stripOuterTags(origRaw)

            val hasDash = rawBody.startsWith("- ") ||
                rawBody.startsWith("–") ||
                rawBody.startsWith("—") ||
                (rawBody.startsWith("-") && rawBody.length > 1 && rawBody[1].isLetterOrDigit())
            val body = if (hasDash) {
                rawBody.trimStart('-', '–', '—', ' ', '\t')
            } else {
                rawBody
            }
            val origBody = origPlain.trimStart('-', '–', '—', ' ', '\t')

            var line = body.replace(HORIZONTAL_WS_REGEX, " ")
            for ((regex, replacement) in compiledGlossary) {
                line = regex.replace(line, replacement)
            }
            line = applyGenderConsistency(line, glossary)
            line = ComicIdiomsDictionary.fixLiteralPortugueseMistakes(origBody, line)

            for ((pattern, replacement) in COMIC_REPLACEMENTS) {
                line = pattern.replace(line, replacement)
            }

            line = PortugueseOrthography.normalizeLine(line, origBody)
            val dashed = if (hasDash && line.isNotEmpty()) "- $line" else line
            "$preTag$dashed$sufTag"
        }.filter { it.isNotEmpty() }.joinToString("\n")
    }

    private fun applyGlossary(input: String, glossary: List<GlossaryEntry>): String {
        var text = input
        for ((regex, replacement) in getCompiledGlossary(glossary)) {
            text = regex.replace(text, replacement)
        }
        return text
    }

    private fun closeLocked() {
        try {
            llmInference?.close()
        } catch (_: Throwable) {
        }
        llmInference = null
        loadedModelPath = ""
    }

    fun unloadModel() {
        synchronized(inferenceLock) {
            closeLocked()
            status = LlmEngineStatus.UNLOADED
        }
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val HORIZONTAL_WS_REGEX = Regex("[ \\t]+")
        private val LEADING_EU_REGEX = Regex("^Eu\\s+", RegexOption.IGNORE_CASE)
        private val PARA_VOCE_REGEX = Regex("\\s+para você\\b", RegexOption.IGNORE_CASE)
        private val NON_LINGUISTIC_REGEX = Regex("""^[\s\[(\{🎵♪♫✨!?.…,;:\-–—]+[^\p{L}\p{N}]*$""")
        private val SOUND_CUE_ONLY_REGEX = Regex("""^[\[\(][^\]\)]{1,32}[\]\)]$""")
        private val SPEAKER_DASH_REGEX = Regex("""(?m)^\s*[-–—]\s+""")
        private val PRONOUN_GENDER_REGEX = Regex(
            """\b(he|him|his|she|her|hers|they|them|their|ele|ela|eles|elas|dele|dela|you|your|você|senhor|senhora|mr|mrs|ms)\b""",
            RegexOption.IGNORE_CASE
        )

        private val COMIC_REPLACEMENTS: List<Pair<Regex, String>> = listOf(
            Regex("\\bO que diabos\\b", RegexOption.IGNORE_CASE) to "Que diabos",
            Regex("\\bEu não posso acreditar\\b", RegexOption.IGNORE_CASE) to "Não acredito",
            Regex("\\bEu não consigo acreditar\\b", RegexOption.IGNORE_CASE) to "Não consigo acreditar",
            Regex("\\bO que você está fazendo\\b", RegexOption.IGNORE_CASE) to "O que tá fazendo",
            Regex("\\bVocê está brincando comigo\\b", RegexOption.IGNORE_CASE) to "Tá brincando comigo",
            Regex("\\bDe jeito nenhum\\b", RegexOption.IGNORE_CASE) to "Nem pensar",
            Regex("\\bEspere um segundo\\b", RegexOption.IGNORE_CASE) to "Espera aí",
            Regex("\\bCale a boca\\b", RegexOption.IGNORE_CASE) to "Cala a boca",
            Regex("\\bEu vou matar você\\b", RegexOption.IGNORE_CASE) to "Vou te matar",
            Regex("\\bEu vou te pegar\\b", RegexOption.IGNORE_CASE) to "Vou te pegar",
            Regex("\\bNão se preocupe com isso\\b", RegexOption.IGNORE_CASE) to "Relaxa",
            Regex("\\bSaia do meu caminho\\b", RegexOption.IGNORE_CASE) to "Sai da frente"
        )

        private val MASCULINO_ARTICLE_FIXES: List<Pair<String, String>> = listOf(
            "pela" to "pelo",
            "da" to "do",
            "na" to "no",
            "a" to "o"
        )

        private val FEMININO_ARTICLE_FIXES: List<Pair<String, String>> = listOf(
            "pelo" to "pela",
            "do" to "da",
            "no" to "na",
            "o" to "a"
        )

        /**
         * Dynamic free physical RAM required before loading a MediaPipe model.
         * Swap/RAM Plus does not accelerate LLMs, so we always leave headroom above file size.
         */
        fun requiredRamMbForModel(fileSizeBytes: Long): Long {
            val sizeMb = (fileSizeBytes.coerceAtLeast(0L) / (1024L * 1024L))
            return maxOf(850L, sizeMb + 350L)
        }

        /**
         * Smart selector for SRT cues: skips only non-linguistic or trivial single-word cues
         * (e.g. "[music]", "...", "OK") and ALWAYS sends cues containing pronouns/gender
         * (even with punctuation like "She!", "Him?"), 2-speaker dialogues, or suspicious/untranslated drafts.
         */
        fun shouldCallLlmForSubtitle(originalText: String, draftPt: String): Boolean {
            val orig = originalText.trim()
            val draft = draftPt.trim()
            if (orig.isEmpty() || draft.isEmpty()) return false
            if (NON_LINGUISTIC_REGEX.matches(orig) || SOUND_CUE_ONLY_REGEX.matches(orig)) return false

            // Always send cues with pronouns/gender words (even punctuated like "She!" or "Him?")
            if (PRONOUN_GENDER_REGEX.containsMatchIn(orig) || PRONOUN_GENDER_REGEX.containsMatchIn(draft)) {
                return true
            }

            // Always send multi-speaker dialogues
            if (SPEAKER_DASH_REGEX.findAll(orig).count() >= 2) return true

            // Always send suspicious or untranslated drafts
            if (draft.equals(orig, ignoreCase = true) && orig.any { it.isLetter() } && orig.length >= 4) {
                return true
            }
            if (draft.contains("...") && !orig.contains("...")) return true

            // Skip single unambiguous word cues without pronouns/punctuation drama
            val words = orig.split(WHITESPACE_REGEX).filter { it.any(Char::isLetterOrDigit) }
            if (words.size <= 1 && orig.length <= 12) return false

            return true
        }

        /**
         * Builds the context-window revision prompt for an SRT cue.
         */
        fun buildSubtitleRevisionPrompt(
            prevOriginal: String?,
            prevPt: String?,
            currentOriginal: String,
            currentDraftPt: String,
            nextOriginal: String?,
            glossary: List<GlossaryEntry> = emptyList()
        ): String {
            val sb = StringBuilder()
            sb.appendLine("Revise a tradução de legenda abaixo para português do Brasil natural.")
            sb.appendLine("Mantenha exatamente as quebras de linha e os travessões de diálogo (- ) se houver.")
            sb.appendLine("Responda SOMENTE com a legenda revisada, sem explicações ou aspas extras.")
            val trimmedGlossary = glossary.filter { it.originalTerm.isNotBlank() }.take(8)
            if (trimmedGlossary.isNotEmpty()) {
                sb.appendLine("Glossário obrigatório:")
                for (entry in trimmedGlossary) {
                    val genderLabel = when (entry.genderHint) {
                        GenderHint.MASCULINO -> " (masc.)"
                        GenderHint.FEMININO -> " (fem.)"
                        GenderHint.NEUTRO -> ""
                    }
                    sb.appendLine("- ${entry.originalTerm} => ${entry.effectiveTarget}$genderLabel")
                }
            }
            if (!prevOriginal.isNullOrBlank() || !prevPt.isNullOrBlank()) {
                sb.appendLine("Anterior (EN): ${prevOriginal.orEmpty().trim()}")
                sb.appendLine("Anterior (PT): ${prevPt.orEmpty().trim()}")
            }
            sb.appendLine("Atual (EN): ${currentOriginal.trim()}")
            sb.appendLine("Rascunho (PT): ${currentDraftPt.trim()}")
            if (!nextOriginal.isNullOrBlank()) {
                sb.appendLine("Próxima (EN): ${nextOriginal.trim()}")
            }
            sb.append("Legenda revisada:")
            return sb.toString()
        }

        /**
         * Cleans LLM response wrappers/prefixes while preserving multi-line dialogues and speaker dashes.
         */
        fun sanitizeLlmOutput(rawOutput: String, maxLines: Int = 2): String {
            var cleaned = rawOutput
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                .trim()

            // Remove common markdown code fences
            if (cleaned.startsWith("```") && cleaned.endsWith("```")) {
                cleaned = cleaned.lines().drop(1).dropLast(1).joinToString("\n").trim()
            }

            // Strip common conversational prefixes on the first line only
            val firstLinePrefix = Regex(
                """^(?:Legenda\s+revisada|Tradução\s+revisada|Tradução|Resposta|PT|Saída)\s*:\s*""",
                RegexOption.IGNORE_CASE
            )
            cleaned = firstLinePrefix.replace(cleaned, "").trim()

            // Strip outer quotes wrapping the whole output
            if (cleaned.length >= 2 &&
                ((cleaned.startsWith("\"") && cleaned.endsWith("\"")) ||
                    (cleaned.startsWith("“") && cleaned.endsWith("”")))
            ) {
                cleaned = cleaned.substring(1, cleaned.length - 1).trim()
            }

            val safeMaxLines = maxLines.coerceAtLeast(1)
            return cleaned
                .split("\n")
                .map { it.trim().replace(HORIZONTAL_WS_REGEX, " ") }
                .filter { it.isNotEmpty() }
                .take(safeMaxLines)
                .joinToString("\n")
        }

        internal fun applyGenderConsistency(
            text: String,
            glossary: List<GlossaryEntry>,
            recentContext: List<BubbleHistoryItem> = emptyList()
        ): String {
            if (text.isBlank() || glossary.isEmpty()) return text
            var result = text

            val recentBlob = if (recentContext.isEmpty()) {
                ""
            } else {
                recentContext.joinToString(" ") { "${it.originalEn} ${it.finalPt}" }
            }

            val genderedEntries = glossary
                .filter { it.genderHint != GenderHint.NEUTRO && it.effectiveTarget.isNotBlank() }
                .sortedWith(
                    compareByDescending<GlossaryEntry> {
                        recentBlob.isNotEmpty() && recentBlob.contains(it.effectiveTarget, ignoreCase = true)
                    }.thenByDescending { it.effectiveTarget.length }
                )

            for (entry in genderedEntries) {
                val name = entry.effectiveTarget.trim()
                if (name.isEmpty()) continue
                val escapedName = Regex.escape(name)
                val trailingBoundary = if (name.any { it.code >= 128 }) "" else "(?![\\p{L}\\p{N}_])"
                val replacements = when (entry.genderHint) {
                    GenderHint.MASCULINO -> MASCULINO_ARTICLE_FIXES
                    GenderHint.FEMININO -> FEMININO_ARTICLE_FIXES
                    GenderHint.NEUTRO -> continue
                }
                for ((wrongArticle, rightArticle) in replacements) {
                    val pattern = Regex(
                        "(?<![\\p{L}\\p{N}_])($wrongArticle)(\\s+)($escapedName)$trailingBoundary",
                        RegexOption.IGNORE_CASE
                    )
                    result = pattern.replace(result) { match ->
                        val matchedArticle = match.groupValues[1]
                        val spaces = match.groupValues[2]
                        val matchedName = match.groupValues[3]
                        val adjustedArticle = matchCase(matchedArticle, rightArticle)
                        "$adjustedArticle$spaces$matchedName"
                    }
                }
            }
            return result
        }

        private fun matchCase(template: String, replacement: String): String {
            return when {
                template.length > 1 && template.all { it.isUpperCase() } -> replacement.uppercase()
                template.firstOrNull()?.isUpperCase() == true -> replacement.replaceFirstChar { it.uppercaseChar() }
                else -> replacement
            }
        }
    }
}
