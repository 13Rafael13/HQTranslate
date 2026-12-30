package com.hqtranslate.app.ui

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hqtranslate.app.HQTranslateApp
import com.hqtranslate.app.core.SourceLanguageMode
import com.hqtranslate.app.core.SubtitleDocument
import com.hqtranslate.app.core.SubtitleFormat
import com.hqtranslate.app.core.SubtitleParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SubtitleTranslatorTab(app: HQTranslateApp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by app.preferences.settings.collectAsState()

    var inputFileName by remember { mutableStateOf<String?>(null) }
    var document by remember { mutableStateOf<SubtitleDocument?>(null) }
    var translatedDoc by remember { mutableStateOf<SubtitleDocument?>(null) }
    var sourceLanguageMode by remember { mutableStateOf(settings.sourceLanguageMode) }
    var bilingualMode by remember { mutableStateOf(false) }
    var isTranslating by remember { mutableStateOf(false) }
    var progressDone by remember { mutableIntStateOf(0) }
    var progressTotal by remember { mutableIntStateOf(0) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var activeJob by remember { mutableStateOf<Job?>(null) }

    val openSubtitleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val name = queryDisplayName(context, uri)
                    val text = context.contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        .orEmpty()
                    name to SubtitleParser.parse(text, name)
                }.getOrNull()
            }
            if (loaded == null || loaded.second.cues.isEmpty()) {
                document = null
                translatedDoc = null
                statusMessage = "Não foi possível ler legendas neste arquivo. Use .srt ou .vtt em UTF-8."
            } else {
                inputFileName = loaded.first
                document = loaded.second
                translatedDoc = null
                progressDone = 0
                progressTotal = loaded.second.cues.size
                statusMessage = "Arquivo carregado: ${loaded.second.cues.size} falas (${loaded.second.format.label})."
            }
        }
    }

    val saveSubtitleLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri: Uri? ->
        val outDoc = translatedDoc ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val serialized = SubtitleParser.serialize(outDoc, bilingual = bilingualMode)
                    context.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(serialized.toByteArray(Charsets.UTF_8))
                    }
                    true
                }.getOrDefault(false)
            }
            statusMessage = if (saved) {
                "Legenda traduzida salva com sucesso!"
            } else {
                "Erro ao salvar o arquivo."
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1F33)),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Tradutor de Legendas (.SRT / .VTT)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "Carregue um arquivo de legenda de anime, filme ou série, traduza offline preservando os tempos e salve um novo arquivo.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFFB5BCD2)
                )
                Button(
                    onClick = {
                        openSubtitleLauncher.launch(
                            arrayOf("application/x-subrip", "text/vtt", "text/plain", "*/*")
                        )
                    },
                    enabled = !isTranslating,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        if (inputFileName == null) "Selecionar Arquivo .SRT ou .VTT"
                        else "Trocar Arquivo ($inputFileName)"
                    )
                }

                Text(
                    text = "Idioma da legenda",
                    style = MaterialTheme.typography.labelLarge,
                    color = Color(0xFFDDE2F2)
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    SourceLanguageMode.entries.forEach { mode ->
                        FilterChip(
                            selected = sourceLanguageMode == mode,
                            onClick = { sourceLanguageMode = mode },
                            enabled = !isTranslating,
                            label = { Text(mode.labelPt) }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Modo bilíngue (Original + PT)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White
                        )
                        Text(
                            text = "Mantém a fala original em cima da tradução.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF9EA6C2)
                        )
                    }
                    Switch(
                        checked = bilingualMode,
                        onCheckedChange = { bilingualMode = it }
                    )
                }

                val currentDoc = document
                if (currentDoc != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                if (isTranslating) return@Button
                                isTranslating = true
                                progressDone = 0
                                progressTotal = currentDoc.cues.size
                                statusMessage = "Traduzindo offline..."
                                activeJob = scope.launch {
                                    try {
                                        val glossary = app.glossaryRepository.getEntriesForComic(
                                            settings.activeComicTitle
                                        )
                                        val activeCache = if (!settings.incognitoMode) app.phraseCache else null
                                        val updatedCues = ArrayList<com.hqtranslate.app.core.SubtitleCue>(
                                            currentDoc.cues.size
                                        )
                                        var previousEn: String? = null
                                        var failedCount = 0
                                        val ensuredModels = HashMap<String, Boolean>()

                                        for ((idx, cue) in currentDoc.cues.withIndex()) {
                                            val (prefix, cleanBody, suffix) =
                                                SubtitleParser.stripTagsForTranslation(cue.text)
                                            if (cleanBody.isBlank()) {
                                                updatedCues.add(cue.copy(translatedText = cue.text))
                                            } else {
                                                val lang = app.fastTranslator.detectLanguageCode(
                                                    cleanBody,
                                                    sourceLanguageMode
                                                )
                                                val ready = ensuredModels.getOrPut(lang) {
                                                    statusMessage = "Verificando modelo offline (${lang.uppercase()})..."
                                                    app.fastTranslator.ensureModelDownloaded(lang)
                                                }
                                                if (!ready) {
                                                    failedCount++
                                                    updatedCues.add(cue.copy(translatedText = cue.text))
                                                    progressDone = idx + 1
                                                    continue
                                                }
                                                val outcome = app.fastTranslator.translateWithStatus(
                                                    text = cleanBody,
                                                    glossary = glossary,
                                                    sourceLangCode = lang,
                                                    phraseCache = activeCache,
                                                    allowCacheWrite = !settings.incognitoMode,
                                                    useDeepMultiPass = false,
                                                    previousEnContext = previousEn
                                                )
                                                if (!outcome.translatedOk) failedCount++
                                                if (lang == "en") previousEn = cleanBody
                                                val merged = "$prefix${outcome.text.ifBlank { cleanBody }}$suffix"
                                                updatedCues.add(cue.copy(translatedText = merged))
                                            }
                                            progressDone = idx + 1
                                        }
                                        if (!settings.incognitoMode) {
                                            activeCache?.flush()
                                        }
                                        translatedDoc = currentDoc.copy(cues = updatedCues)
                                        statusMessage = if (failedCount == 0) {
                                            "Concluído! ${updatedCues.size} falas traduzidas."
                                        } else {
                                            "Concluído com $failedCount falas pendentes (baixe o modelo offline do idioma)."
                                        }
                                    } catch (_: CancellationException) {
                                        statusMessage = "Tradução cancelada."
                                    } catch (e: Exception) {
                                        statusMessage = "Erro ao traduzir legenda: ${e.message}"
                                    } finally {
                                        isTranslating = false
                                        activeJob = null
                                    }
                                }
                            },
                            enabled = !isTranslating,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Traduzir Legenda")
                        }

                        if (isTranslating) {
                            OutlinedButton(
                                onClick = { activeJob?.cancel() }
                            ) {
                                Text("Cancelar")
                            }
                        } else if (translatedDoc != null) {
                            OutlinedButton(
                                onClick = {
                                    val fmt = translatedDoc?.format ?: SubtitleFormat.SRT
                                    val suggested = SubtitleParser.buildOutputFileName(inputFileName, fmt)
                                    saveSubtitleLauncher.launch(suggested)
                                }
                            ) {
                                Text("Salvar")
                            }
                        }
                    }
                }

                if (isTranslating && progressTotal > 0) {
                    LinearProgressIndicator(
                        progress = { (progressDone.toFloat() / progressTotal.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        text = "$progressDone / $progressTotal falas",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB5BCD2)
                    )
                }

                statusMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF9EE6B8)
                    )
                }
            }
        }

        val previewDoc = translatedDoc ?: document
        if (previewDoc != null && previewDoc.cues.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF1A1F33)),
                shape = RoundedCornerShape(16.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "Prévia (${minOf(5, previewDoc.cues.size)} de ${previewDoc.cues.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    previewDoc.cues.take(5).forEach { cue ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF111524), RoundedCornerShape(10.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = cue.timingLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF8A95BA),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = SubtitleParser.formatCueText(cue, bilingual = bilingualMode),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.White
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                }
            }
        }
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }.getOrNull()
}
