package com.hqtranslate.app.srt

import com.hqtranslate.app.HQTranslateApp
import com.hqtranslate.app.core.SourceLanguageMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class SrtSessionState(
    val fileName: String? = null,
    val cues: List<SrtCue> = emptyList(),
    val suggestedNames: List<String> = emptyList(),
    val sourceLanguageMode: SourceLanguageMode = SourceLanguageMode.EN,
    val balanceLines: Boolean = true,
    val isTranslating: Boolean = false,
    val hasCompletedTranslation: Boolean = false,
    val progress: SrtProgress = SrtProgress(),
    val checkpointAvailable: SrtCheckpoint? = null,
    val statusMessage: String? = null
)

/**
 * Application-scoped SRT session manager so switching tabs or rotating the screen
 * never cancels an active batch translation or loses loaded/translated cues.
 */
class SrtSessionManager(private val app: HQTranslateApp) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val checkpointStore = SrtCheckpointStore(app.cacheDir)
    private val translator = SrtTranslator(
        fastTranslator = app.fastTranslator,
        revisor = app.miniLlmRevisor,
        ramManager = app.ramManager,
        checkpointStore = checkpointStore
    )

    private var activeJob: Job? = null

    private val _state = MutableStateFlow(
        SrtSessionState(checkpointAvailable = checkpointStore.load())
    )
    val state: StateFlow<SrtSessionState> = _state.asStateFlow()

    fun loadBytes(fileName: String, bytes: ByteArray) {
        val text = SrtParser.decodeSubtitleBytes(bytes)
        val parsed = SrtParser.parse(text)
        if (parsed.isEmpty()) {
            _state.update {
                it.copy(statusMessage = "Nenhuma fala válida encontrada neste arquivo .srt.")
            }
            return
        }
        val names = SrtParser.extractRecurringNames(parsed, minOccurrences = 3)
        _state.update {
            it.copy(
                fileName = fileName,
                cues = parsed,
                suggestedNames = names,
                hasCompletedTranslation = false,
                progress = SrtProgress(total = parsed.size),
                statusMessage = "Arquivo carregado: ${parsed.size} falas."
            )
        }
    }

    fun setSourceLanguage(mode: SourceLanguageMode) {
        _state.update { it.copy(sourceLanguageMode = mode) }
    }

    fun setBalanceLines(enabled: Boolean) {
        _state.update { it.copy(balanceLines = enabled) }
    }

    fun setStatusMessage(message: String) {
        _state.update { it.copy(statusMessage = message) }
    }

    fun dismissSuggestedName(name: String) {
        _state.update { it.copy(suggestedNames = it.suggestedNames.filterNot { n -> n == name }) }
    }

    fun discardCheckpoint() {
        checkpointStore.clear()
        _state.update {
            it.copy(
                checkpointAvailable = null,
                statusMessage = "Checkpoint descartado."
            )
        }
    }

    fun resumeCheckpoint() {
        val cp = _state.value.checkpointAvailable ?: checkpointStore.load() ?: return
        val langMode = when (cp.sourceLangCode) {
            "es" -> SourceLanguageMode.ES
            "ja" -> SourceLanguageMode.JA
            "ko" -> SourceLanguageMode.KO
            else -> SourceLanguageMode.EN
        }
        _state.update {
            it.copy(
                fileName = cp.fileName,
                cues = cp.cues,
                suggestedNames = SrtParser.extractRecurringNames(cp.cues, minOccurrences = 3),
                sourceLanguageMode = langMode,
                checkpointAvailable = null,
                statusMessage = "Retomando ${cp.fileName} (${cp.cues.count { c -> c.stage1Done }}/${cp.cues.size} falas no Estágio 1)..."
            )
        }
        startTranslationInternal(
            fileName = cp.fileName,
            cues = cp.cues,
            sourceLangCode = cp.sourceLangCode,
            initialStitchedPairs = cp.stitchedPairsCount,
            initialLlmInvoked = cp.llmInvokedCount,
            initialLlmRevised = cp.llmRevisedCount,
            initialStage1Failed = cp.stage1FailedCount
        )
    }

    fun startTranslation() {
        val snap = _state.value
        if (snap.isTranslating || snap.cues.isEmpty()) return
        val fileName = snap.fileName ?: "legenda.srt"
        val sourceLangCode = when (snap.sourceLanguageMode) {
            SourceLanguageMode.ES -> "es"
            SourceLanguageMode.JA -> "ja"
            SourceLanguageMode.KO -> "ko"
            else -> "en"
        }
        startTranslationInternal(
            fileName = fileName,
            cues = snap.cues,
            sourceLangCode = sourceLangCode
        )
    }

    private fun startTranslationInternal(
        fileName: String,
        cues: List<SrtCue>,
        sourceLangCode: String,
        initialStitchedPairs: Int = 0,
        initialLlmInvoked: Int = 0,
        initialLlmRevised: Int = 0,
        initialStage1Failed: Int = 0
    ) {
        val settings = app.preferences.settings.value
        val glossary = app.glossaryRepository.getEntriesForComic(settings.activeComicTitle)
        val balanceLines = _state.value.balanceLines

        _state.update {
            it.copy(
                isTranslating = true,
                hasCompletedTranslation = false,
                checkpointAvailable = null,
                statusMessage = "Iniciando tradução em 2 estágios..."
            )
        }

        activeJob = scope.launch {
            try {
                val result = translator.translateAll(
                    fileName = fileName,
                    initialCues = cues,
                    sourceLangCode = sourceLangCode,
                    glossary = glossary,
                    useMiniLlm = settings.useMiniLlmForSrt,
                    miniLlmModelPath = settings.miniLlmModelPath,
                    balanceLines = balanceLines,
                    initialStitchedPairs = initialStitchedPairs,
                    initialLlmInvoked = initialLlmInvoked,
                    initialLlmRevised = initialLlmRevised,
                    initialStage1Failed = initialStage1Failed,
                    incognitoMode = settings.incognitoMode,
                    onProgress = { progress ->
                        _state.update { it.copy(progress = progress) }
                    }
                )
                _state.update {
                    it.copy(
                        cues = result.cues,
                        isTranslating = false,
                        hasCompletedTranslation = true,
                        checkpointAvailable = null,
                        statusMessage = "Concluído! ${result.cues.size} falas traduzidas."
                    )
                }
            } catch (_: CancellationException) {
                val saved = checkpointStore.load()
                _state.update {
                    it.copy(
                        isTranslating = false,
                        checkpointAvailable = saved,
                        statusMessage = "Tradução pausada. Você pode retomar pelo checkpoint."
                    )
                }
            } catch (e: Exception) {
                val saved = checkpointStore.load()
                _state.update {
                    it.copy(
                        isTranslating = false,
                        checkpointAvailable = saved,
                        progress = it.progress.copy(phase = SrtTranslationPhase.ERROR),
                        statusMessage = e.message ?: "Erro ao traduzir legenda."
                    )
                }
            } finally {
                activeJob = null
            }
        }
    }

    fun cancelTranslation() {
        activeJob?.cancel()
    }

    suspend fun exportSrtContent(): String = withContext(Dispatchers.Default) {
        SrtParser.serialize(_state.value.cues)
    }

    fun buildOutputFileName(): String {
        val raw = _state.value.fileName?.takeIf { it.isNotBlank() } ?: "legenda.srt"
        val base = raw.replace(Regex("""\.srt$""", RegexOption.IGNORE_CASE), "")
        return "${base}_pt.srt"
    }
}
