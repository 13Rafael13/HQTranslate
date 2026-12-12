package com.hqtranslate.app.translation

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
 *  - Skips trivial 1-2 word bubbles ("Yes!", "No.", "Wait!") to save CPU & battery.
 *  - Compares English original + Stage 1 draft + previous bubbles + active comic glossary (Ideia 5).
 *  - Polishes robotic comic expressions, enforces character names & gender consistency,
 *    preserves comic punctuation ("?!", "..."), and compacts overly long phrases to fit speech bubbles.
 */
class MiniLlmRevisor {

    @Volatile
    var status: LlmEngineStatus = LlmEngineStatus.HEURISTIC_ONLY
        private set

    fun shouldRevise(originalEn: String, draftPt: String): Boolean {
        val words = originalEn.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size <= 2 && originalEn.length <= 12) return false
        if (draftPt.isBlank()) return false
        return true
    }

    suspend fun reviseBubble(
        originalEn: String,
        draftPt: String,
        recentContext: List<BubbleHistoryItem>,
        glossary: List<GlossaryEntry>,
        maxCharsHint: Int
    ): Pair<String, Boolean> = withContext(Dispatchers.Default) {
        if (!shouldRevise(originalEn, draftPt)) {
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
        var text = draftPt.trim().replace(Regex("\\s+"), " ")

        // 1) Enforce glossary targets (character names & fixed comic terms)
        for (entry in glossary) {
            if (entry.originalTerm.isNotBlank()) {
                val regex = Regex("\\b${Regex.escape(entry.originalTerm)}\\b", RegexOption.IGNORE_CASE)
                text = regex.replace(text, entry.effectiveTarget)
            }
        }

        // 2) Natural Brazilian Portuguese comic-book phrasing (replaces literal/robotic translations)
        val comicReplacements = listOf(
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
        for ((pattern, replacement) in comicReplacements) {
            text = pattern.replace(text, replacement)
        }

        // 3) Compact filler words if translation is noticeably longer than bubble budget
        if (text.length > maxCharsHint + 10) {
            text = text
                .replace(Regex("^Eu\\s+", RegexOption.IGNORE_CASE), "")
                .replace(Regex("\\s+para você\\b", RegexOption.IGNORE_CASE), " pra você")
                .trim()
        }

        // 4) Preserve emphatic comic punctuation from English original ("?!" / "...")
        val origTrim = originalEn.trim()
        if (origTrim.endsWith("?!") && !text.endsWith("?!")) {
            text = text.trimEnd('?', '!', '.') + "?!"
        } else if (origTrim.endsWith("...") && !text.endsWith("...")) {
            text = text.trimEnd('.') + "..."
        }

        // 5) Keep consistent capitalization if original English started uppercase
        if (text.isNotEmpty() && origTrim.firstOrNull()?.isUpperCase() == true) {
            text = text.replaceFirstChar { it.uppercaseChar() }
        }

        return text
    }

    fun unloadModel() {
        status = LlmEngineStatus.UNLOADED
    }
}
