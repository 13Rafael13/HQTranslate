package com.hqtranslate.app.translation

import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class LlmEngineStatus(val labelPt: String) {
    UNLOADED("Descarregada (0 MB RAM)"),
    HEURISTIC_ONLY("Revisor Leve Ativo (~0 MB RAM)"),
    LOADED("Revisor Contexto Ativo"),
    ERROR("Erro no revisor")
}

/**
 * Stage 2: Lightweight Context & Glossary Revisor ("ajustadora").
 * Designed for 4GB RAM phones without loading 500MB+ heavy native runtimes:
 *  - Always applies glossary enforcement, gender consistency, and comic punctuation even on short/CJK bubbles.
 *  - Skips the longer English-to-PT idiom replacement pass on trivial 1-2 word bubbles to save CPU & battery.
 *  - Compares original + Stage 1 draft + previous bubbles + active comic glossary (Ideia 5).
 */
class MiniLlmRevisor {

    @Volatile
    var status: LlmEngineStatus = LlmEngineStatus.HEURISTIC_ONLY
        private set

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

    internal fun applyComicHeuristicPolish(
        originalEn: String,
        draftPt: String,
        recentContext: List<BubbleHistoryItem> = emptyList(),
        glossary: List<GlossaryEntry> = emptyList(),
        maxCharsHint: Int = 80
    ): String {
        var text = draftPt.trim().replace(WHITESPACE_REGEX, " ")

        // 1) Always enforce glossary targets (character names & fixed comic terms)
        for (entry in glossary) {
            val term = entry.originalTerm
            if (term.isNotBlank()) {
                val hasNonAscii = term.any { it.code >= 128 }
                val pattern = if (hasNonAscii) {
                    Regex.escape(term)
                } else {
                    "\\b${Regex.escape(term)}\\b"
                }
                val regex = Regex(pattern, RegexOption.IGNORE_CASE)
                text = regex.replace(text, Regex.escapeReplacement(entry.effectiveTarget))
            }
        }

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

        // 4) Always preserve emphatic comic punctuation from original ("?!" / "...")
        val origTrim = originalEn.trim()
        if (origTrim.endsWith("?!") && !text.endsWith("?!")) {
            text = text.trimEnd('?', '!', '.') + "?!"
        } else if (origTrim.endsWith("...") && !text.endsWith("...")) {
            text = text.trimEnd('.') + "..."
        }

        // 5) Keep consistent capitalization if original started uppercase (including after leading "...")
        val firstOrigLetter = origTrim.firstOrNull { it.isLetter() }
        if (text.isNotEmpty() && firstOrigLetter?.isUpperCase() == true) {
            val firstTextLetterIdx = text.indexOfFirst { it.isLetter() }
            if (firstTextLetterIdx == 0) {
                text = text.replaceFirstChar { it.uppercaseChar() }
            } else if (firstTextLetterIdx > 0 && text.startsWith("...")) {
                val chars = text.toCharArray()
                chars[firstTextLetterIdx] = chars[firstTextLetterIdx].uppercaseChar()
                text = String(chars)
            }
        }

        return text
    }

    fun unloadModel() {
        status = LlmEngineStatus.UNLOADED
    }

    companion object {
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val LEADING_EU_REGEX = Regex("^Eu\\s+", RegexOption.IGNORE_CASE)
        private val PARA_VOCE_REGEX = Regex("\\s+para você\\b", RegexOption.IGNORE_CASE)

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
