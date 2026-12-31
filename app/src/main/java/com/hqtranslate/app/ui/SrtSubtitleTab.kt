package com.hqtranslate.app.ui

import android.content.Context
import android.net.Uri
import android.os.StatFs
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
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
import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.srt.SrtTranslationPhase
import com.hqtranslate.app.translation.MiniLlmRevisor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SrtSubtitleTab(app: HQTranslateApp) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by app.preferences.settings.collectAsState()
    val session by app.srtSession.state.collectAsState()

    var isImportingModel by remember { mutableStateOf(false) }

    val modelFile = remember(settings.miniLlmModelPath) {
        settings.miniLlmModelPath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.exists() }
    }
    val freeRamMb = remember(settings.miniLlmModelPath, session.isTranslating) {
        app.miniLlmRevisor.availablePhysicalRamMb()
    }
    val requiredRamMb = remember(modelFile) {
        MiniLlmRevisor.requiredRamMbForModel(modelFile?.length() ?: 0L)
    }

    val openSrtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    val name = querySubtitleDisplayName(context, uri) ?: "legenda.srt"
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: return@runCatching null
                    name to bytes
                }.getOrNull()
            }
            if (loaded == null) {
                app.srtSession.setStatusMessage("Não foi possível abrir o arquivo .srt.")
            } else {
                app.srtSession.loadBytes(loaded.first, loaded.second)
            }
        }
    }

    val importModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        isImportingModel = true
        app.srtSession.setStatusMessage("Importando modelo local .task/.bin...")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                importModelAtomically(
                    context = context,
                    uri = uri,
                    oldModelPath = settings.miniLlmModelPath
                )
            }
            isImportingModel = false
            result.fold(
                onSuccess = { newFile ->
                    app.preferences.update {
                        it.copy(miniLlmModelPath = newFile.absolutePath, useMiniLlmForSrt = true)
                    }
                    app.srtSession.setStatusMessage("Modelo importado: ${newFile.name}")
                },
                onFailure = { err ->
                    app.srtSession.setStatusMessage(err.message ?: "Erro ao importar modelo.")
                }
            )
        }
    }

    val saveSrtLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/x-subrip")
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val content = app.srtSession.exportSrtContent()
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(content.toByteArray(Charsets.UTF_8))
                    }
                    true
                }.getOrDefault(false)
            }
            app.srtSession.setStatusMessage(
                if (saved) "Legenda salva com sucesso!" else "Falha ao salvar legenda."
            )
        }
    }

    val previewCues = remember(session.cues) { session.cues.take(30) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // ---------- Checkpoint Card ----------
        val cp = session.checkpointAvailable
        if (cp != null && !session.isTranslating) {
            item(key = "checkpoint_card") {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF282240)),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "Checkpoint salvo encontrado",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                        Text(
                            text = "${cp.fileName} • ${cp.cues.count { it.stage1Done }}/${cp.cues.size} falas (Estágio 1)",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFD0C9EE)
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { app.srtSession.resumeCheckpoint() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Retomar")
                            }
                            OutlinedButton(
                                onClick = { app.srtSession.discardCheckpoint() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Descartar")
                            }
                        }
                    }
                }
            }
        }

        // ---------- Main Controls & 2-Stage RAM Card ----------
        item(key = "controls_card") {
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
                        text = "Tradutor de Legendas .SRT (2 Estágios)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Text(
                        text = "Estágio 1: ML Kit offline com sentence stitching. Estágio 2: Mini-LLM 0.5B–1B sob demanda ou modo leve.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB5BCD2)
                    )

                    // Physical free RAM vs minimum recommended
                    val ramOk = freeRamMb == 0L || freeRamMb >= requiredRamMb
                    Text(
                        text = "RAM física livre: ${freeRamMb} MB • Mínimo p/ modelo: ${requiredRamMb} MB" +
                            if (ramOk) " (OK)" else " (Usará modo leve)",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (ramOk) Color(0xFF9EE6B8) else Color(0xFFFFCF86)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                openSrtLauncher.launch(arrayOf("application/x-subrip", "text/plain", "*/*"))
                            },
                            enabled = !session.isTranslating,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Abrir .srt")
                        }
                        OutlinedButton(
                            onClick = {
                                importModelLauncher.launch(arrayOf("application/octet-stream", "*/*"))
                            },
                            enabled = !session.isTranslating && !isImportingModel,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(if (modelFile == null) "Importar .task/.bin" else "Trocar modelo")
                        }
                    }

                    session.fileName?.let { name ->
                        Text(
                            text = "Arquivo: $name (${session.cues.size} falas)",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFDDE2F2),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (modelFile != null) {
                        val sizeMb = modelFile.length() / (1024L * 1024L)
                        Text(
                            text = "Modelo local: ${modelFile.name} (${sizeMb} MB)",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF9EA6C2),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Usar Mini-LLM no Estágio 2",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White
                        )
                        Switch(
                            checked = settings.useMiniLlmForSrt,
                            onCheckedChange = { enabled ->
                                app.preferences.update { it.copy(useMiniLlmForSrt = enabled) }
                            }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "Quebra equilibrada (máx. 42 carac./linha)",
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White,
                            modifier = Modifier.weight(1f)
                        )
                        Switch(
                            checked = session.balanceLines,
                            onCheckedChange = { app.srtSession.setBalanceLines(it) }
                        )
                    }

                    Text(
                        text = "Idioma de origem",
                        style = MaterialTheme.typography.labelLarge,
                        color = Color(0xFFDDE2F2)
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf(
                            SourceLanguageMode.EN,
                            SourceLanguageMode.ES,
                            SourceLanguageMode.JA,
                            SourceLanguageMode.KO
                        ).forEach { mode ->
                            FilterChip(
                                selected = session.sourceLanguageMode == mode,
                                onClick = { app.srtSession.setSourceLanguage(mode) },
                                enabled = !session.isTranslating,
                                label = { Text(mode.labelPt) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (session.isTranslating) {
                            Button(
                                onClick = { app.srtSession.cancelTranslation() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Cancelar")
                            }
                        } else {
                            Button(
                                onClick = { app.srtSession.startTranslation() },
                                enabled = session.cues.isNotEmpty(),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Traduzir")
                            }
                        }
                        if (!session.isTranslating && session.hasCompletedTranslation) {
                            OutlinedButton(
                                onClick = {
                                    saveSrtLauncher.launch(app.srtSession.buildOutputFileName())
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Salvar _pt.srt")
                            }
                        }
                    }

                    val prog = session.progress
                    if (session.isTranslating || prog.phase == SrtTranslationPhase.DONE) {
                        Text(
                            text = prog.phase.labelPt,
                            style = MaterialTheme.typography.labelMedium,
                            color = Color(0xFFDDE2F2)
                        )
                        if (prog.total > 0) {
                            LinearProgressIndicator(
                                progress = { (prog.done.toFloat() / prog.total.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Text(
                                text = "${prog.done}/${prog.total} falas",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFB5BCD2)
                            )
                        }
                        Text(
                            text = "Unidas: ${prog.stitchedPairsCount} • LLM chamadas: ${prog.llmInvokedCount} • " +
                                "Revisadas: ${prog.llmRevisedCount} • Falhas E1: ${prog.stage1FailedCount}",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF9EA6C2)
                        )
                    }

                    session.statusMessage?.let { msg ->
                        Text(
                            text = msg,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF9EE6B8)
                        )
                    }
                }
            }
        }

        // ---------- Suggested Names Card ----------
        if (session.suggestedNames.isNotEmpty()) {
            item(key = "names_card") {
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
                            text = "Nomes recorrentes detectados (toque para fixar no Glossário)",
                            style = MaterialTheme.typography.titleSmall,
                            color = Color.White
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            session.suggestedNames.take(12).forEach { name ->
                                AssistChip(
                                    onClick = {
                                        app.glossaryRepository.addOrUpdateEntry(
                                            comicTitle = settings.activeComicTitle,
                                            entry = GlossaryEntry(
                                                id = java.util.UUID.randomUUID().toString(),
                                                originalTerm = name,
                                                translatedTerm = name,
                                                genderHint = GenderHint.NEUTRO,
                                                keepOriginal = true
                                            )
                                        )
                                        app.srtSession.dismissSuggestedName(name)
                                        app.srtSession.setStatusMessage(
                                            "\"$name\" fixado no glossário de ${settings.activeComicTitle}."
                                        )
                                    },
                                    label = { Text("+ $name") }
                                )
                            }
                        }
                    }
                }
            }
        }

        // ---------- Preview Header ----------
        if (previewCues.isNotEmpty()) {
            item(key = "preview_header") {
                Text(
                    text = "Prévia (primeiras ${previewCues.size} de ${session.cues.size} falas)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
            }
            itemsIndexed(
                items = previewCues,
                key = { idx, cue -> "${cue.index}_$idx" },
                contentType = { _, _ -> "srt_preview" }
            ) { _, cue ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF111524), RoundedCornerShape(10.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "#${cue.index} • ${cue.timingLine}" +
                            if (cue.revisedByLlm) " • LLM" else "",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (cue.revisedByLlm) Color(0xFF9EE6B8) else Color(0xFF8A95BA),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = cue.translatedText.ifBlank { cue.text },
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White
                    )
                }
            }
            item(key = "bottom_spacer") {
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

private fun querySubtitleDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
    }.getOrNull()
}

private fun importModelAtomically(
    context: Context,
    uri: Uri,
    oldModelPath: String
): Result<File> = runCatching {
    val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
    val rawName = querySubtitleDisplayName(context, uri) ?: "mini_llm.task"
    val safeName = rawName.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
    val targetFile = File(modelsDir, safeName)
    val tmpFile = File(modelsDir, "$safeName.tmp")

    // Check file size & free storage via StatFs before copying
    val expectedSize = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getLong(0) else -1L } ?: -1L
    }.getOrDefault(-1L)

    val stat = StatFs(modelsDir.absolutePath)
    val availableBytes = stat.availableBytes
    val minRequiredBytes = if (expectedSize > 0L) expectedSize + (64L * 1024L * 1024L) else 256L * 1024L * 1024L
    if (availableBytes < minRequiredBytes) {
        error("Espaço livre insuficiente para importar o modelo.")
    }

    context.contentResolver.openInputStream(uri)?.use { input ->
        FileOutputStream(tmpFile).use { output ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                output.write(buffer, 0, read)
            }
            output.flush()
        }
    } ?: error("Não foi possível ler o arquivo do modelo.")

    if (tmpFile.length() <= 0L) {
        tmpFile.delete()
        error("O arquivo do modelo está vazio.")
    }

    if (targetFile.exists()) targetFile.delete()
    if (!tmpFile.renameTo(targetFile)) {
        tmpFile.copyTo(targetFile, overwrite = true)
        tmpFile.delete()
    }

    // Remove previous model only AFTER the new model is safely in place
    if (oldModelPath.isNotBlank() && oldModelPath != targetFile.absolutePath) {
        runCatching { File(oldModelPath).delete() }
    }
    targetFile
}
