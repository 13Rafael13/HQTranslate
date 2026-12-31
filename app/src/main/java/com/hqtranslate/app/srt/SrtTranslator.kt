package com.hqtranslate.app.srt

import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.memory.RamManager
import com.hqtranslate.app.overlay.ScreenTranslatorService
import com.hqtranslate.app.translation.FastOfflineTranslator
import com.hqtranslate.app.translation.LlmEngineStatus
import com.hqtranslate.app.translation.MiniLlmRevisor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class SrtTranslationPhase(val labelPt: String) {
    IDLE("Aguardando"),
    DOWNLOADING_MODEL("Verificando modelo offline..."),
    STAGE1("Estágio 1/2 — Tradução rápida (ML Kit)"),
    STAGE2("Estágio 2/2 — Revisão de contexto (Mini-LLM / Leve)"),
    DONE("Concluído"),
    ERROR("Erro")
}

data class SrtProgress(
    val phase: SrtTranslationPhase = SrtTranslationPhase.IDLE,
    val done: Int = 0,
    val total: Int = 0,
    val stitchedPairsCount: Int = 0,
    val llmInvokedCount: Int = 0,
    val llmRevisedCount: Int = 0,
    val stage1FailedCount: Int = 0,
    val statusNote: String = ""
)

data class SrtBatchResult(
    val cues: List<SrtCue>,
    val stitchedPairsCount: Int,
    val llmInvokedCount: Int,
    val llmRevisedCount: Int,
    val stage1FailedCount: Int,
    val llmStatus: LlmEngineStatus
)

/**
 * 2-stage sequential SRT translator tuned for 4 GB RAM Android phones:
 *  - Stage 1: Google ML Kit offline translate with sentence stitching + checkpoints every 25 cues.
 *             Releases ML Kit translator before Stage 2 (only if overlay service is not running).
 *  - Stage 2: Optional MediaPipe Mini-LLM (0.5B-1B) guarded by physical free RAM, using a
 *             (prev EN/PT, current EN/draft, next EN, glossary) window + line balancing.
 *             Always unloads Mini-LLM in finally.
 */
class SrtTranslator(
    private val fastTranslator: FastOfflineTranslator,
    private val revisor: MiniLlmRevisor,
    private val ramManager: RamManager,
    private val checkpointStore: SrtCheckpointStore
) {

    suspend fun translateAll(
        fileName: String,
        initialCues: List<SrtCue>,
        sourceLangCode: String,
        glossary: List<GlossaryEntry>,
        useMiniLlm: Boolean,
        miniLlmModelPath: String,
        balanceLines: Boolean,
        initialStitchedPairs: Int = 0,
        initialLlmInvoked: Int = 0,
        initialLlmRevised: Int = 0,
        initialStage1Failed: Int = 0,
        incognitoMode: Boolean = false,
        onProgress: (SrtProgress) -> Unit
    ): SrtBatchResult {
        val total = initialCues.size
        val cues = initialCues.toMutableList()
        var stitchedPairs = initialStitchedPairs
        var llmInvoked = initialLlmInvoked
        var llmRevised = initialLlmRevised
        var stage1Failed = initialStage1Failed
        activeIncognitoMode = incognitoMode

        ramManager.beginActiveScan()
        try {
            // ---------- PHASE 1: Stage 1 (ML Kit Translate + sentence stitching) ----------
            onProgress(
                SrtProgress(
                    phase = SrtTranslationPhase.DOWNLOADING_MODEL,
                    done = 0,
                    total = total,
                    statusNote = "Verificando modelo offline (${sourceLangCode.uppercase()} → PT)..."
                )
            )
            val modelReady = fastTranslator.ensureModelDownloaded(sourceLangCode)
            if (!modelReady) {
                throw IllegalStateException(
                    "Modelo offline (${sourceLangCode.uppercase()} → PT) não está disponível. Conecte à internet para baixar."
                )
            }

            var i = 0
            var processedSinceCheckpoint = 0
            while (i < cues.size) {
                currentCoroutineContext().ensureActive()
                val curr = cues[i]
                if (curr.stage1Done) {
                    i++
                    continue
                }

                // Attempt sentence stitching with next cue when it is clearly a continuation
                val next = cues.getOrNull(i + 1)
                if (next != null && !next.stage1Done && SrtParser.shouldStitchWithNext(curr, next)) {
                    val (preA, plainA, sufA) = SrtParser.stripOuterTags(curr.text)
                    val (preB, plainB, sufB) = SrtParser.stripOuterTags(next.text)
                    val combinedOutcome = fastTranslator.translateWithStatus(
                        text = "$plainA\n$plainB",
                        glossary = glossary,
                        sourceLangCode = sourceLangCode,
                        phraseCache = null,
                        allowCacheWrite = false,
                        useDeepMultiPass = false
                    )
                    val splitLines = combinedOutcome.text
                        .replace("\r\n", "\n")
                        .replace("\r", "\n")
                        .split("\n")
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }

                    if (combinedOutcome.translatedOk && splitLines.size == 2) {
                        cues[i] = curr.copy(
                            translatedText = "$preA${splitLines[0]}$sufA",
                            stage1Done = true
                        )
                        cues[i + 1] = next.copy(
                            translatedText = "$preB${splitLines[1]}$sufB",
                            stage1Done = true
                        )
                        stitchedPairs++
                        i += 2
                        processedSinceCheckpoint += 2
                    } else {
                        val outA = fastTranslator.translateWithStatus(
                            text = plainA,
                            glossary = glossary,
                            sourceLangCode = sourceLangCode,
                            phraseCache = null,
                            allowCacheWrite = false
                        )
                        if (!outA.translatedOk) stage1Failed++
                        cues[i] = curr.copy(
                            translatedText = "$preA${outA.text.ifBlank { plainA }}$sufA",
                            stage1Done = true
                        )
                        i++
                        processedSinceCheckpoint++
                    }
                } else {
                    val (pre, plain, suf) = SrtParser.stripOuterTags(curr.text)
                    if (plain.isBlank()) {
                        cues[i] = curr.copy(translatedText = curr.text, stage1Done = true)
                    } else {
                        val out = fastTranslator.translateWithStatus(
                            text = plain,
                            glossary = glossary,
                            sourceLangCode = sourceLangCode,
                            phraseCache = null,
                            allowCacheWrite = false
                        )
                        if (!out.translatedOk) stage1Failed++
                        cues[i] = curr.copy(
                            translatedText = "$pre${out.text.ifBlank { plain }}$suf",
                            stage1Done = true
                        )
                    }
                    i++
                    processedSinceCheckpoint++
                }

                if (processedSinceCheckpoint >= CHECKPOINT_INTERVAL) {
                    saveCheckpoint(fileName, sourceLangCode, stitchedPairs, llmInvoked, llmRevised, stage1Failed, cues)
                    processedSinceCheckpoint = 0
                }
                onProgress(
                    SrtProgress(
                        phase = SrtTranslationPhase.STAGE1,
                        done = i.coerceAtMost(total),
                        total = total,
                        stitchedPairsCount = stitchedPairs,
                        llmInvokedCount = llmInvoked,
                        llmRevisedCount = llmRevised,
                        stage1FailedCount = stage1Failed
                    )
                )
            }
            saveCheckpoint(fileName, sourceLangCode, stitchedPairs, llmInvoked, llmRevised, stage1Failed, cues)

            // Free Stage 1 ML Kit RAM before Stage 2 LLM load (only when floating overlay is idle)
            if (!ScreenTranslatorService.isRunning.value) {
                fastTranslator.release()
            }

            // ---------- PHASE 2: Stage 2 (Mini-LLM 0.5B-1B or lightweight heuristic polish) ----------
            val llmLoaded = if (useMiniLlm && miniLlmModelPath.isNotBlank()) {
                revisor.loadModel(miniLlmModelPath)
            } else {
                false
            }
            val stage2Note = when {
                !useMiniLlm -> "Modo leve (sem Mini-LLM)"
                miniLlmModelPath.isBlank() -> "Nenhum modelo .task/.bin selecionado (modo leve)"
                revisor.status == LlmEngineStatus.SKIPPED_LOW_RAM -> "RAM livre insuficiente — usando modo leve"
                llmLoaded -> "Mini-LLM ativa na memória física"
                else -> "Falha ao carregar Mini-LLM — usando modo leve"
            }

            var stage2Processed = 0
            for (idx in cues.indices) {
                currentCoroutineContext().ensureActive()
                val cue = cues[idx]
                if (cue.stage2Done) continue

                val prevCue = cues.getOrNull(idx - 1)
                val nextCue = cues.getOrNull(idx + 1)
                val willCallLlm = llmLoaded && MiniLlmRevisor.shouldCallLlmForSubtitle(
                    cue.text,
                    cue.translatedText
                )
                if (willCallLlm) llmInvoked++

                val (revised, wasRevisedByLlm) = revisor.reviseSubtitleCue(
                    prevOriginal = prevCue?.text,
                    prevPt = prevCue?.translatedText,
                    currentOriginal = cue.text,
                    currentDraftPt = cue.translatedText,
                    nextOriginal = nextCue?.text,
                    glossary = glossary
                )
                if (wasRevisedByLlm) llmRevised++

                val finalText = if (balanceLines) {
                    SrtParser.balanceSubtitleLines(revised, maxCharsPerLine = 42)
                } else {
                    revised
                }

                cues[idx] = cue.copy(
                    translatedText = finalText,
                    stage2Done = true,
                    revisedByLlm = wasRevisedByLlm
                )

                stage2Processed++
                if (stage2Processed >= CHECKPOINT_INTERVAL) {
                    saveCheckpoint(fileName, sourceLangCode, stitchedPairs, llmInvoked, llmRevised, stage1Failed, cues)
                    stage2Processed = 0
                }
                onProgress(
                    SrtProgress(
                        phase = SrtTranslationPhase.STAGE2,
                        done = idx + 1,
                        total = total,
                        stitchedPairsCount = stitchedPairs,
                        llmInvokedCount = llmInvoked,
                        llmRevisedCount = llmRevised,
                        stage1FailedCount = stage1Failed,
                        statusNote = stage2Note
                    )
                )
            }

            // Clear checkpoint once the entire file completes cleanly
            checkpointStore.clear()
            onProgress(
                SrtProgress(
                    phase = SrtTranslationPhase.DONE,
                    done = total,
                    total = total,
                    stitchedPairsCount = stitchedPairs,
                    llmInvokedCount = llmInvoked,
                    llmRevisedCount = llmRevised,
                    stage1FailedCount = stage1Failed,
                    statusNote = stage2Note
                )
            )
            return SrtBatchResult(
                cues = cues,
                stitchedPairsCount = stitchedPairs,
                llmInvokedCount = llmInvoked,
                llmRevisedCount = llmRevised,
                stage1FailedCount = stage1Failed,
                llmStatus = revisor.status
            )
        } catch (e: CancellationException) {
            saveCheckpoint(fileName, sourceLangCode, stitchedPairs, llmInvoked, llmRevised, stage1Failed, cues)
            throw e
        } finally {
            revisor.unloadModel()
            ramManager.endActiveScan(autoUnloadMinutes = 2)
        }
    }

        private var activeIncognitoMode: Boolean = false

    private fun saveCheckpoint(
        fileName: String,
        sourceLangCode: String,
        stitchedPairs: Int,
        llmInvoked: Int,
        llmRevised: Int,
        stage1Failed: Int,
        cues: List<SrtCue>
    ) {
        if (activeIncognitoMode) return
        checkpointStore.save(
            SrtCheckpoint(
                fileName = fileName,
                sourceLangCode = sourceLangCode,
                stitchedPairsCount = stitchedPairs,
                llmInvokedCount = llmInvoked,
                llmRevisedCount = llmRevised,
                stage1FailedCount = stage1Failed,
                cues = cues
            )
        )
    }

    companion object {
        private const val CHECKPOINT_INTERVAL = 25
    }
}
