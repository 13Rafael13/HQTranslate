package com.hqtranslate.app.translation

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import com.hqtranslate.app.data.GlossaryEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

enum class LlmEngineStatus(val labelPt: String) {
    UNLOADED("Descarregada (0 MB RAM)"),
    HEURISTIC_ONLY("Modo Revisor Leve (sem arquivo .task)"),
    LOADED("Mini-LLM carregada na RAM"),
    ERROR("Erro ao carregar modelo")
}

/**
 * Stage 2: Mini-LLM Revisor ("ajustadora").
 * Looks at:
 *  - Original English text
 *  - Stage 1 fast Portuguese draft
 *  - Previous bubbles context (coherence/gender/tone)
 *  - Active comic glossary (Ideia 5)
 * Only revises bubbles that actually benefit from adjustment (skips trivial exclamations),
 * and can be unloaded automatically after idle timeout to protect 4GB RAM devices (Ideia 6).
 */
class MiniLlmRevisor(private val appContext: Context) {

    @Volatile
    private var llmInference: LlmInference? = null

    @Volatile
    private var loadedModelPath: String = ""

    @Volatile
    var status: LlmEngineStatus = LlmEngineStatus.HEURISTIC_ONLY
        private set

    /**
     * Skips trivial 1-2 word bubbles ("Yes!", "No.", "Wait!") to save CPU & battery.
     */
    fun shouldRevise(originalEn: String, draftPt: String): Boolean {
        val words = originalEn.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size <= 2 && originalEn.length <= 12) return false
        if (draftPt.isBlank()) return false
        return true
    }

    /**
     * Builds a compact post-editing prompt optimized for tiny 0.5B-1B quantized LLMs.
     */
    fun buildRevisionPrompt(
        originalEn: String,
        draftPt: String,
        recentContext: List<BubbleHistoryItem>,
        glossary: List<GlossaryEntry>,
        maxCharsHint: Int
    ): String = buildString {
        appendLine("Você é um revisor de diálogos de HQ/Mangá em português do Brasil.")
        appendLine("Ajuste a tradução apenas se soar robótica, perder o sentido do inglês ou errar gênero/nomes.")
        appendLine("Mantenha a fala natural, curta (máx. ~$maxCharsHint caracteres) e responda SOMENTE com a frase final.")

        if (glossary.isNotEmpty()) {
            appendLine("\nGlossário da HQ:")
            glossary.take(10).forEach { e ->
                appendLine("- ${e.originalTerm} -> ${e.effectiveTarget} (${e.genderHint.labelPt})")
            }
        }

        if (recentContext.isNotEmpty()) {
            appendLine("\nFalas anteriores (contexto):")
            recentContext.takeLast(5).forEach { item ->
                appendLine("EN: ${item.originalEn} | PT: ${item.finalPt}")
            }
        }

        appendLine("\nFala atual:")
        appendLine("Original (EN): $originalEn")
        appendLine("Rascunho (PT): $draftPt")
        append("Tradução ajustada (PT): ")
    }

    /**
     * Ensures the local MediaPipe GenAI mini-LLM (.task / .bin) is loaded if configured.
     * Falls back cleanly to heuristic comic polishing when no model file is provided.
     */
    suspend fun ensureLoaded(modelPath: String): LlmEngineStatus = withContext(Dispatchers.IO) {
        if (modelPath.isBlank()) {
            unloadModel()
            status = LlmEngineStatus.HEURISTIC_ONLY
            return@withContext status
        }

        val file = File(modelPath)
        if (!file.exists() || !file.canRead()) {
            unloadModel()
            status = LlmEngineStatus.HEURISTIC_ONLY
            return@withContext status
        }

        if (llmInference != null && loadedModelPath == modelPath) {
            status = LlmEngineStatus.LOADED
            return@withContext status
        }

        unloadModel()
        runCatching {
            val options = LlmInference.LlmInferenceOptions.builder()
                .setModelPath(modelPath)
                .setMaxTokens(128)
                .build()
            llmInference = LlmInference.createFromOptions(appContext, options)
            loadedModelPath = modelPath
            status = LlmEngineStatus.LOADED
        }.onFailure {
            llmInference = null
            loadedModelPath = ""
            status = LlmEngineStatus.ERROR
        }
        status
    }

    /**
     * Runs Stage 2 revision for a single bubble.
     * Returns Pair(revisedText, wasChangedByRevisor).
     */
    suspend fun reviseBubble(
        originalEn: String,
        draftPt: String,
        recentContext: List<BubbleHistoryItem>,
        glossary: List<GlossaryEntry>,
        modelPath: String,
        maxCharsHint: Int
    ): Pair<String, Boolean> = withContext(Dispatchers.Default) {
        if (!shouldRevise(originalEn, draftPt)) {
            return@withContext draftPt to false
        }

        // First apply lightweight comic/glossary polish
        val heuristicPolished = applyComicHeuristicPolish(originalEn, draftPt, glossary)

        // If a local Mini-LLM file is configured, run real on-device inference
        if (modelPath.isNotBlank()) {
            val engineState = ensureLoaded(modelPath)
            val engine = llmInference
            if (engineState == LlmEngineStatus.LOADED && engine != null) {
                val prompt = buildRevisionPrompt(
                    originalEn = originalEn,
                    draftPt = heuristicPolished,
                    recentContext = recentContext,
                    glossary = glossary,
                    maxCharsHint = maxCharsHint
                )
                val rawResponse = runCatching { engine.generateResponse(prompt) }.getOrNull()
                val cleaned = sanitizeLlmOutput(rawResponse, fallback = heuristicPolished)
                if (cleaned.isNotBlank() && cleaned != draftPt) {
                    return@withContext cleaned to true
                }
            }
        }

        return@withContext heuristicPolished to (heuristicPolished != draftPt)
    }

    /**
     * Lightweight, zero-RAM comic dialogue polisher that runs even without a 500MB GGUF/.task file.
     * Fixes common comic idioms, glossary term enforcement, spacing, and exclamation punctuation.
     */
    internal fun applyComicHeuristicPolish(
        originalEn: String,
        draftPt: String,
        glossary: List<GlossaryEntry>
    ): String {
        var text = draftPt.trim().replace(Regex("\\s+"), " ")

        // Enforce glossary targets
        for (entry in glossary) {
            if (entry.originalTerm.isNotBlank()) {
                val regex = Regex("\\b${Regex.escape(entry.originalTerm)}\\b", RegexOption.IGNORE_CASE)
                text = regex.replace(text, entry.effectiveTarget)
            }
        }

        // Fix common literal comic-book mistranslations from EN -> PT
        val comicReplacements = listOf(
            Regex("\\bO que diabos\\b", RegexOption.IGNORE_CASE) to "Que diabos",
            Regex("\\bEu não posso acreditar\\b", RegexOption.IGNORE_CASE) to "Não acredito",
            Regex("\\bO que você está fazendo\\b", RegexOption.IGNORE_CASE) to "O que está fazendo",
            Regex("\\bVocê está brincando comigo\\b", RegexOption.IGNORE_CASE) to "Tá brincando comigo",
            Regex("\\bDe jeito nenhum\\b", RegexOption.IGNORE_CASE) to "Nem pensar",
            Regex("\\bEspere um segundo\\b", RegexOption.IGNORE_CASE) to "Espera aí"
        )
        for ((pattern, replacement) in comicReplacements) {
            text = pattern.replace(text, replacement)
        }

        // Preserve emphatic comic punctuation from English original ("?!" / "...")
        if (originalEn.trim().endsWith("?!") && !text.endsWith("?!")) {
            text = text.trimEnd('?', '!', '.') + "?!"
        } else if (originalEn.trim().endsWith("...") && !text.endsWith("...")) {
            text = text.trimEnd('.') + "..."
        }

        return text
    }

    internal fun sanitizeLlmOutput(raw: String?, fallback: String): String {
        if (raw.isNullOrBlank()) return fallback
        val firstLine = raw.lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() }
            ?: return fallback
        val stripped = firstLine
            .removePrefix("\"")
            .removeSuffix("\"")
            .removePrefix("Tradução ajustada (PT):")
            .trim()
        // Reject hallucinated runaway responses much longer than the original bubble
        if (stripped.isBlank() || stripped.length > fallback.length * 2 + 40) {
            return fallback
        }
        return stripped
    }

    /**
     * Ideia 6: Releases the local mini-LLM from RAM when idle or on low memory.
     */
    @Synchronized
    fun unloadModel() {
        runCatching { llmInference?.close() }
        llmInference = null
        loadedModelPath = ""
        status = if (status == LlmEngineStatus.HEURISTIC_ONLY) {
            LlmEngineStatus.HEURISTIC_ONLY
        } else {
            LlmEngineStatus.UNLOADED
        }
    }
}
