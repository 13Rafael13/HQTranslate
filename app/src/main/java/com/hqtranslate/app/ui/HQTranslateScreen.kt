package com.hqtranslate.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hqtranslate.app.HQTranslateApp
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.ReadingModePreference
import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.overlay.ScreenTranslatorService
import kotlinx.coroutines.launch
import java.util.UUID

private val HQColorScheme = darkColorScheme(
    primary = Color(0xFF6C63FF),
    secondary = Color(0xFF2EB872),
    background = Color(0xFF0F111A),
    surface = Color(0xFF181C2B),
    surfaceVariant = Color(0xFF22283D),
    onBackground = Color(0xFFF3F4F8),
    onSurface = Color(0xFFF3F4F8)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HQTranslateAppUi(
    app: HQTranslateApp,
    hasOverlayPermission: () -> Boolean,
    onRequestOverlayPermission: () -> Unit,
    onStartFloatingService: () -> Unit,
    onStopFloatingService: () -> Unit,
    onPickLocalLlmModel: () -> Unit
) {
    MaterialTheme(colorScheme = HQColorScheme) {
        var selectedTab by remember { mutableIntStateOf(0) }

        Scaffold(
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text("HQTranslate", fontWeight = FontWeight.Bold)
                            Text(
                                "Tradutor Offline de HQ & Mangá (4 GB RAM)",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFA0A7C0)
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = Color(0xFF141826)
                    )
                )
            },
            bottomBar = {
                NavigationBar(containerColor = Color(0xFF141826)) {
                    NavigationBarItem(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Default.Home, contentDescription = null) },
                        label = { Text("Início") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Default.Book, contentDescription = null) },
                        label = { Text("Glossário") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(Icons.Default.History, contentDescription = null) },
                        label = { Text("Memória") }
                    )
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(innerPadding)
            ) {
                when (selectedTab) {
                    0 -> DashboardTab(
                        app = app,
                        hasOverlayPermission = hasOverlayPermission,
                        onRequestOverlayPermission = onRequestOverlayPermission,
                        onStartFloatingService = onStartFloatingService,
                        onStopFloatingService = onStopFloatingService,
                        onPickLocalLlmModel = onPickLocalLlmModel
                    )
                    1 -> GlossaryTab(app = app)
                    2 -> MemoryHistoryTab(app = app)
                }
            }
        }
    }
}

@Composable
private fun DashboardTab(
    app: HQTranslateApp,
    hasOverlayPermission: () -> Boolean,
    onRequestOverlayPermission: () -> Unit,
    onStartFloatingService: () -> Unit,
    onStopFloatingService: () -> Unit,
    onPickLocalLlmModel: () -> Unit
) {
    val settings by app.preferences.settings.collectAsState()
    val ram by app.ramManager.telemetry.collectAsState()
    val isRunning by ScreenTranslatorService.isRunning.collectAsState()
    val scope = rememberCoroutineScope()

    var mlKitDownloaded by remember { mutableStateOf<Boolean?>(null) }
    var downloadingMlKit by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        mlKitDownloaded = app.fastTranslator.isModelDownloaded()
        app.ramManager.refreshTelemetry()
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1) Main floating button control
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "Botão Lateral Flutuante",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Toque no botão lateral para traduzir a tela. Role para cima/baixo para esconder; toque de novo na mesma tela para restaurar do cache instantaneamente.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB4BBD2)
                    )
                    Spacer(Modifier.height(12.dp))

                    if (!hasOverlayPermission()) {
                        OutlinedButton(
                            onClick = onRequestOverlayPermission,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("1. Permitir sobreposição em outros apps")
                        }
                        Spacer(Modifier.height(8.dp))
                    }

                    Button(
                        onClick = {
                            if (isRunning) onStopFloatingService() else onStartFloatingService()
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isRunning) Color(0xFFD94A4A) else MaterialTheme.colorScheme.primary
                        )
                    ) {
                        Icon(
                            if (isRunning) Icons.Default.Stop else Icons.Default.PlayArrow,
                            contentDescription = null
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(if (isRunning) "Parar Botão Lateral" else "Ativar Botão Lateral")
                    }
                }
            }
        }

        // 2) Reading mode (Auto Cor vs P&B)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "Ordem de Leitura (HQ vs. Mangá)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "No modo Auto, páginas em preto e branco viram Mangá (←) e coloridas viram HQ (→).",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB4BBD2)
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.readingMode == ReadingModePreference.AUTO,
                            onClick = {
                                app.preferences.update { it.copy(readingMode = ReadingModePreference.AUTO) }
                            },
                            label = { Text("Auto") }
                        )
                        FilterChip(
                            selected = settings.readingMode == ReadingModePreference.MANGA_RTL,
                            onClick = {
                                app.preferences.update { it.copy(readingMode = ReadingModePreference.MANGA_RTL) }
                            },
                            label = { Text("Mangá ←") }
                        )
                        FilterChip(
                            selected = settings.readingMode == ReadingModePreference.WESTERN_LTR,
                            onClick = {
                                app.preferences.update { it.copy(readingMode = ReadingModePreference.WESTERN_LTR) }
                            },
                            label = { Text("HQ →") }
                        )
                    }
                }
            }
        }

        // 3) Stage 1 + Stage 2 + Ideia 4 (SFX Filter)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "Tradução em 2 Estágios & Filtros",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(8.dp))

                    // Stage 1 offline translator status
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Estágio 1: Tradutor Offline (EN→PT)", fontWeight = FontWeight.Medium)
                            Text(
                                when {
                                    downloadingMlKit -> "Baixando pacote (~30 MB)..."
                                    mlKitDownloaded == true -> "Pronto (100% offline, ~50 MB RAM)"
                                    else -> "Necessário baixar 1x (~30 MB)"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFA0A7C0)
                            )
                        }
                        if (mlKitDownloaded != true) {
                            OutlinedButton(
                                enabled = !downloadingMlKit,
                                onClick = {
                                    downloadingMlKit = true
                                    scope.launch {
                                        mlKitDownloaded = app.fastTranslator.ensureModelDownloaded()
                                        downloadingMlKit = false
                                    }
                                }
                            ) {
                                Text("Baixar")
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // Stage 2 toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Estágio 2: Mini-LLM Revisora", fontWeight = FontWeight.Medium)
                            Text(
                                "Ajusta falas robóticas usando contexto anterior + glossário.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFA0A7C0)
                            )
                        }
                        Switch(
                            checked = settings.enableStage2Revisor,
                            onCheckedChange = { enabled ->
                                app.preferences.update { it.copy(enableStage2Revisor = enabled) }
                            }
                        )
                    }

                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onPickLocalLlmModel,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.AutoAwesome, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                if (settings.localLlmModelPath.isBlank()) "Carregar .task (opcional)"
                                else "Trocar Mini-LLM"
                            )
                        }
                        if (settings.localLlmModelPath.isNotBlank()) {
                            OutlinedButton(
                                onClick = {
                                    app.ramManager.forceUnloadNow()
                                    app.preferences.update { it.copy(localLlmModelPath = "") }
                                }
                            ) {
                                Text("Remover")
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // Ideia 4: SFX Filter toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Filtro de Onomatopeias (SFX)", fontWeight = FontWeight.Medium)
                            Text(
                                "Ignora sons soltos (BOOM, CRACK, WHOOSH) para não poluir a arte.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFA0A7C0)
                            )
                        }
                        Switch(
                            checked = settings.filterSfx,
                            onCheckedChange = { enabled ->
                                app.preferences.update { it.copy(filterSfx = enabled) }
                            }
                        )
                    }
                }
            }
        }

        // 4) Ideia 6: Smart 4GB RAM Manager card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Memory,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Gestão Inteligente de RAM (4 GB)",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "RAM livre agora: ${ram.availableRamMb} MB / ${ram.totalRamMb} MB",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "Status da Mini-LLM: ${ram.llmStatus.labelPt}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFA0A7C0)
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Descarregar Mini-LLM após ${settings.autoUnloadIdleMinutes} min sem traduzir",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Slider(
                        value = settings.autoUnloadIdleMinutes.toFloat(),
                        onValueChange = { v ->
                            app.preferences.update { it.copy(autoUnloadIdleMinutes = v.toInt()) }
                        },
                        valueRange = 1f..10f,
                        steps = 8
                    )
                    OutlinedButton(
                        onClick = { app.ramManager.forceUnloadNow() },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Liberar RAM agora")
                    }
                }
            }
        }
    }
}

@Composable
private fun GlossaryTab(app: HQTranslateApp) {
    val settings by app.preferences.settings.collectAsState()
    val glossaries by app.glossaryRepository.glossaries.collectAsState()

    var newComicTitle by remember { mutableStateOf("") }
    var origTerm by remember { mutableStateOf("") }
    var transTerm by remember { mutableStateOf("") }
    var keepOriginal by remember { mutableStateOf(false) }
    var selectedGender by remember { mutableStateOf(GenderHint.NEUTRO) }

    val activeTitle = settings.activeComicTitle
    val activeEntries = glossaries.firstOrNull {
        it.comicTitle.equals(activeTitle, ignoreCase = true)
    }?.entries ?: emptyList()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "HQ / Mangá Ativo",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        glossaries.take(4).forEach { comic ->
                            FilterChip(
                                selected = comic.comicTitle.equals(activeTitle, ignoreCase = true),
                                onClick = {
                                    app.preferences.update { it.copy(activeComicTitle = comic.comicTitle) }
                                },
                                label = { Text(comic.comicTitle) }
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newComicTitle,
                            onValueChange = { newComicTitle = it },
                            label = { Text("Nova HQ/Mangá") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = {
                            if (newComicTitle.isNotBlank()) {
                                val title = newComicTitle.trim()
                                app.glossaryRepository.ensureComicExists(title)
                                app.preferences.update { it.copy(activeComicTitle = title) }
                                newComicTitle = ""
                            }
                        }) {
                            Icon(Icons.Default.Add, contentDescription = "Criar")
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "Adicionar Termo em \"$activeTitle\"",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = origTerm,
                        onValueChange = { origTerm = it },
                        label = { Text("Termo original (ex.: Quirk, Luffy)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = keepOriginal, onCheckedChange = { keepOriginal = it })
                        Text("Manter nome original sem traduzir")
                    }
                    if (!keepOriginal) {
                        OutlinedTextField(
                            value = transTerm,
                            onValueChange = { transTerm = it },
                            label = { Text("Tradução fixa (ex.: Individualidade)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GenderHint.entries.forEach { hint ->
                            FilterChip(
                                selected = selectedGender == hint,
                                onClick = { selectedGender = hint },
                                label = { Text(hint.labelPt) }
                            )
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = {
                            if (origTerm.isNotBlank()) {
                                app.glossaryRepository.addOrUpdateEntry(
                                    comicTitle = activeTitle,
                                    entry = GlossaryEntry(
                                        id = UUID.randomUUID().toString(),
                                        originalTerm = origTerm.trim(),
                                        translatedTerm = if (keepOriginal) origTerm.trim() else transTerm.trim(),
                                        genderHint = selectedGender,
                                        keepOriginal = keepOriginal
                                    )
                                )
                                origTerm = ""
                                transTerm = ""
                                keepOriginal = false
                                selectedGender = GenderHint.NEUTRO
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Salvar no Glossário")
                    }
                }
            }
        }

        items(activeEntries, key = { it.id }) { entry ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            "${entry.originalTerm} → ${entry.effectiveTarget}",
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            "Gênero: ${entry.genderHint.labelPt}" +
                                if (entry.keepOriginal) " • Não traduzir" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFB4BBD2)
                        )
                    }
                    IconButton(onClick = {
                        app.glossaryRepository.removeEntry(activeTitle, entry.id)
                    }) {
                        Icon(Icons.Default.Delete, contentDescription = "Excluir")
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoryHistoryTab(app: HQTranslateApp) {
    val history by app.contextMemory.history.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "Contexto das Últimas Falas (${history.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            OutlinedButton(onClick = { app.contextMemory.clearAll() }) {
                Text("Limpar")
            }
        }
        Spacer(Modifier.height(8.dp))

        if (history.isEmpty()) {
            Text(
                "Nenhuma fala traduzida ainda. Quando você traduzir uma página, o original em inglês e o ajuste da IA aparecerão aqui.",
                color = Color(0xFFA0A7C0)
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(history.reversed()) { item ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                (if (item.comicMode == DetectedComicMode.MANGA_RTL) "Mangá ←" else "HQ →") +
                                    if (item.revisedByLlm) " • Ajustado no Estágio 2" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "EN: ${item.originalEn}",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFA0A7C0)
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "PT: ${item.finalPt}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }
}
