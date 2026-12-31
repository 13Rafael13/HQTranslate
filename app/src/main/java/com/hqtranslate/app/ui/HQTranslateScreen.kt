package com.hqtranslate.app.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hqtranslate.app.HQTranslateApp
import com.hqtranslate.app.R
import com.hqtranslate.app.core.DetectedComicMode
import com.hqtranslate.app.core.PhraseCacheMode
import com.hqtranslate.app.core.ReadingModePreference
import com.hqtranslate.app.core.ScanZone
import com.hqtranslate.app.core.SourceLanguageMode
import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.data.ReaderAppProfile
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
    onRequestUsageStatsPermission: () -> Unit,
    onStartFloatingService: () -> Unit,
    onStopFloatingService: () -> Unit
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
                                "Tradutor Offline Ultra-Leve (4 GB RAM)",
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
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_hq_book),
                                contentDescription = null
                            )
                        },
                        label = { Text("Glossário") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_hq_history),
                                contentDescription = null
                            )
                        },
                        label = { Text("Memória") }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
                        icon = {
                            Icon(
                                painter = painterResource(R.drawable.ic_hq_translate),
                                contentDescription = null
                            )
                        },
                        label = { Text("Legendas") }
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
                        onRequestUsageStatsPermission = onRequestUsageStatsPermission,
                        onStartFloatingService = onStartFloatingService,
                        onStopFloatingService = onStopFloatingService
                    )
                    1 -> GlossaryTab(app = app)
                    2 -> MemoryHistoryTab(app = app)
                    3 -> SrtSubtitleTab(app = app)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DashboardTab(
    app: HQTranslateApp,
    hasOverlayPermission: () -> Boolean,
    onRequestOverlayPermission: () -> Unit,
    onRequestUsageStatsPermission: () -> Unit,
    onStartFloatingService: () -> Unit,
    onStopFloatingService: () -> Unit
) {
    val settings by app.preferences.settings.collectAsState()
    val ram by app.ramManager.telemetry.collectAsState()
    val isRunning by ScreenTranslatorService.isRunning.collectAsState()
    val phraseCacheCount by app.phraseCache.entryCount.collectAsState()
    val trackedCount by app.frequencyLearner.trackedPhrasesCount.collectAsState()
    val autoNamesCount by app.frequencyLearner.autoDetectedNamesCount.collectAsState()
    val readerProfiles by app.readerProfiles.profiles.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var downloadedModels by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var downloadingModels by remember { mutableStateOf<Set<String>>(emptySet()) }

    val selectedExtraLangCode = settings.sourceLanguageMode.code?.takeIf { it != "en" }

    LaunchedEffect(Unit) {
        val enReady = app.fastTranslator.isModelDownloaded("en")
        downloadedModels = downloadedModels + ("en" to enReady)
        app.ramManager.refreshTelemetry()
    }

    LaunchedEffect(selectedExtraLangCode) {
        if (selectedExtraLangCode != null && !downloadedModels.containsKey(selectedExtraLangCode)) {
            val ready = app.fastTranslator.isModelDownloaded(selectedExtraLangCode)
            downloadedModels = downloadedModels + (selectedExtraLangCode to ready)
        }
    }

    fun downloadLanguageModel(code: String) {
        if (code in downloadingModels) return
        downloadingModels = downloadingModels + code
        scope.launch {
            val ok = app.fastTranslator.ensureModelDownloaded(code)
            downloadedModels = downloadedModels + (code to ok)
            downloadingModels = downloadingModels - code
            if (!ok) {
                Toast.makeText(
                    context,
                    "Não foi possível baixar (${code.uppercase()}). Verifique a internet ou limpe o cache do Google Play Services.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    val hasUsagePermission = app.readerProfiles.hasUsageStatsPermission()

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1) Main floating button control (Ideia 1, Ideia 2, Ideia 6 & 7 tips)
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
                        if (isRunning) {
                            Icon(
                                painter = painterResource(R.drawable.ic_hq_stop),
                                contentDescription = null
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(if (isRunning) "Parar Botão Lateral" else "Ativar Botão Lateral")
                    }

                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = Color(0xFF283049))
                    Spacer(Modifier.height(10.dp))

                    SettingToggleRow(
                        title = "Botão semi-transparente quando ocioso",
                        subtitle = "Reduz a opacidade após alguns segundos para não atrapalhar a arte.",
                        checked = settings.idleFadeSideButton,
                        onCheckedChange = { enabled ->
                            app.preferences.update { it.copy(idleFadeSideButton = enabled) }
                        }
                    )

                    Spacer(Modifier.height(10.dp))

                    SettingToggleRow(
                        title = "Modo Lupa (arrastar no balão traduz só 1 fala)",
                        subtitle = "Arraste o botão sobre um balão específico para traduzir apenas aquela fala.",
                        checked = settings.enableTargetLupa,
                        onCheckedChange = { enabled ->
                            app.preferences.update { it.copy(enableTargetLupa = enabled) }
                        }
                    )

                    Spacer(Modifier.height(10.dp))

                    SettingToggleRow(
                        title = "Modo Leitura Livre (1 arraste)",
                        subtitle = "Permite rolar a HQ direto com a tradução na tela (toque no botão lateral para esconder).",
                        checked = settings.passThroughOverlay,
                        onCheckedChange = { enabled ->
                            app.preferences.update { it.copy(passThroughOverlay = enabled) }
                        }
                    )

                    Spacer(Modifier.height(10.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(10.dp)
                    ) {
                        Text(
                            "Gestos e Atalhos",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            "• Toque no botão: Traduzir por setores / Esconder\n• Toque em texto faltando: Traduz só ali e acumula na tela\n• Toque em 1 balão: Re-analisa focado (fontes difíceis/coloridas)\n• 2 toques no balão: Corrigir / Glossário\n• Segure no balão: Juntar balões / Ouvir / Copiar\n• Arraste no balão: Lupa (acumula!) • Chacoalhe: Menu e Área",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFC5CBE0)
                        )
                    }
                }
            }
        }

        // 2) Privacidade & Modo Anônimo
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.Lock,
                            contentDescription = null,
                            tint = if (settings.incognitoMode) {
                                Color(0xFFC084FC)
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Privacidade & Modo Anônimo",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    if (settings.incognitoMode) {
                        Spacer(Modifier.height(10.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF2B1F42))
                                .padding(10.dp)
                        ) {
                            Text(
                                "Ativo: histórico apagado e nada é salvo (nem cache nem aprendizado).",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFE9D5FF)
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    SettingToggleRow(
                        title = "Modo Anônimo",
                        subtitle = if (settings.incognitoMode) {
                            "Nenhuma tradução, cache ou aprendizado é gravado enquanto estiver ativo."
                        } else {
                            "Apaga o histórico atual e impede salvar cache, histórico ou aprendizado."
                        },
                        checked = settings.incognitoMode,
                        onCheckedChange = { enabled ->
                            if (enabled) {
                                app.contextMemory.clearAll()
                                app.phraseCache.clear()
                                app.frequencyLearner.clear()
                            }
                            app.preferences.update { it.copy(incognitoMode = enabled) }
                        }
                    )

                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = Color(0xFF283049))
                    Spacer(Modifier.height(10.dp))

                    SettingToggleRow(
                        title = "Salvar histórico de mensagens traduzidas",
                        subtitle = if (settings.incognitoMode) {
                            "Bloqueado pelo Modo Anônimo."
                        } else {
                            "Desative para não gravar nenhuma fala traduzida na aba Memória."
                        },
                        checked = settings.effectiveSaveHistory,
                        enabled = !settings.incognitoMode,
                        onCheckedChange = { enabled ->
                            app.preferences.update { it.copy(saveTranslationHistory = enabled) }
                        }
                    )

                    Spacer(Modifier.height(12.dp))

                    OutlinedButton(
                        onClick = {
                            app.contextMemory.clearAll()
                            app.phraseCache.clear()
                            app.frequencyLearner.clear()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Apagar histórico e cache agora")
                    }
                }
            }
        }

        // 3) Ideia 8: Idioma de Entrada + pacotes offline
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_hq_translate),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Idioma de Entrada",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Escolha o idioma da HQ/Mangá ou use Auto para detectar inglês, espanhol, japonês ou coreano.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB4BBD2)
                    )
                    Spacer(Modifier.height(10.dp))

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        SourceLanguageMode.entries.forEach { mode ->
                            val chipLabel = when (mode) {
                                SourceLanguageMode.AUTO -> "Auto"
                                SourceLanguageMode.EN -> "EN"
                                SourceLanguageMode.ES -> "ES"
                                SourceLanguageMode.JA -> "JA"
                                SourceLanguageMode.KO -> "KO"
                            }
                            FilterChip(
                                selected = settings.sourceLanguageMode == mode,
                                onClick = {
                                    app.preferences.update { it.copy(sourceLanguageMode = mode) }
                                },
                                label = { Text(chipLabel) }
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))
                    HorizontalDivider(color = Color(0xFF283049))
                    Spacer(Modifier.height(10.dp))

                    LanguagePackRow(
                        label = "Pacote Offline Padrão (EN→PT)",
                        isDownloaded = downloadedModels["en"],
                        isDownloading = "en" in downloadingModels,
                        onDownload = { downloadLanguageModel("en") }
                    )

                    if (selectedExtraLangCode != null) {
                        Spacer(Modifier.height(10.dp))
                        LanguagePackRow(
                            label = "Pacote ${settings.sourceLanguageMode.labelPt} (${selectedExtraLangCode.uppercase()}→PT)",
                            isDownloaded = downloadedModels[selectedExtraLangCode],
                            isDownloading = selectedExtraLangCode in downloadingModels,
                            onDownload = { downloadLanguageModel(selectedExtraLangCode) }
                        )
                    } else if (settings.sourceLanguageMode == SourceLanguageMode.AUTO) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "No modo Auto, selecione ES, JA ou KO acima caso queira pré-baixar outros pacotes offline.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF8F97B3)
                        )
                    }
                }
            }
        }

        // 3) Reading mode (Auto Cor vs P&B)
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

        // 4) Recorte de área útil (Webtoon / ignorar bordas fixas)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "Recorte de Área Útil (Webtoon / Bordas)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Traduzir só uma parte deixa o OCR 2x mais rápido e evita barras fixas.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFB4BBD2)
                    )
                    Spacer(Modifier.height(10.dp))
                    val area = settings.customWorkArea
                    if (settings.customWorkAreaEnabled && area.isValid) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                "Área personalizada ativa (${((area.right - area.left) * 100).toInt()}% × ${((area.bottom - area.top) * 100).toInt()}%)",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            OutlinedButton(
                                onClick = {
                                    app.preferences.update { it.copy(customWorkAreaEnabled = false) }
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text("Usar Tela Inteira", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    } else {
                        Text(
                            "Dica: chacoalhe rápido o botão lateral em qualquer app para desenhar a área exata da HQ na tela.",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF9EA6C2)
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.scanZone == ScanZone.FULL,
                            onClick = { app.preferences.update { it.copy(scanZone = ScanZone.FULL) } },
                            label = { Text("Tela inteira") }
                        )
                        FilterChip(
                            selected = settings.scanZone == ScanZone.CENTER,
                            onClick = { app.preferences.update { it.copy(scanZone = ScanZone.CENTER) } },
                            label = { Text("Centro") }
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = settings.scanZone == ScanZone.TOP_HALF,
                            onClick = { app.preferences.update { it.copy(scanZone = ScanZone.TOP_HALF) } },
                            label = { Text("Metade cima") }
                        )
                        FilterChip(
                            selected = settings.scanZone == ScanZone.BOTTOM_HALF,
                            onClick = { app.preferences.update { it.copy(scanZone = ScanZone.BOTTOM_HALF) } },
                            label = { Text("Metade baixo") }
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Ignorar bordas fixas (topo/rodapé): ${settings.trimMarginPercent}%",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        "Padrão 0% para não cortar textos nas bordas.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFA0A7C0)
                    )
                    Slider(
                        value = settings.trimMarginPercent.toFloat(),
                        onValueChange = { v ->
                            app.preferences.update { it.copy(trimMarginPercent = v.toInt()) }
                        },
                        valueRange = 0f..20f,
                        steps = 19
                    )
                }
            }
        }

        // 5) Tradução & Otimizações (Ideia 3 Cache, FrequencyLearner, Ideia 4 Grayscale OCR, Stage 2, SFX)
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "Tradução & Otimizações",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(Modifier.height(10.dp))

                    // Ideia 4: High-contrast grayscale OCR
                    SettingToggleRow(
                        title = "OCR em Escala de Cinza de Alto Contraste",
                        subtitle = "Realça o contraste antes do OCR para ler melhor mangás e balões apagados.",
                        checked = settings.grayscaleOcr,
                        onCheckedChange = { enabled ->
                            app.preferences.update { it.copy(grayscaleOcr = enabled) }
                        }
                    )

                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = Color(0xFF283049))
                    Spacer(Modifier.height(12.dp))

                    // Ideia 3 + FrequencyLearner: 3-way Phrase Cache mode + live stats
                    Text("Cache Inteligente de Frases", fontWeight = FontWeight.Medium)
                    Text(
                        "Controla o salvamento em disco e detecta nomes e falas repetidas automaticamente.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFA0A7C0)
                    )
                    Spacer(Modifier.height(8.dp))

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        PhraseCacheMode.entries.forEach { mode ->
                            FilterChip(
                                selected = settings.phraseCacheMode == mode,
                                onClick = {
                                    app.preferences.update { it.copy(phraseCacheMode = mode) }
                                },
                                label = { Text(mode.labelPt) }
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            "Cache: $phraseCacheCount frases • Rastreadas: $trackedCount/1000 • Nomes auto: $autoNamesCount",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFB4BBD2),
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = {
                                app.phraseCache.clear()
                                app.frequencyLearner.clear()
                            },
                            enabled = phraseCacheCount > 0 || trackedCount > 0 || autoNamesCount > 0,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Text("Limpar", style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider(color = Color(0xFF283049))
                    Spacer(Modifier.height(12.dp))

                    // Stage 2 toggle
                    SettingToggleRow(
                        title = "Estágio 2: Revisor Leve de HQ",
                        subtitle = "Ajusta falas robóticas usando contexto + glossário sem pesar na RAM.",
                        checked = settings.enableStage2Revisor,
                        onCheckedChange = { enabled ->
                            app.preferences.update { it.copy(enableStage2Revisor = enabled) }
                        }
                    )

                    Spacer(Modifier.height(12.dp))

                    // SFX Filter toggle
                    SettingToggleRow(
                        title = "Filtro de Onomatopeias (SFX)",
                        subtitle = "Ignora sons soltos (BOOM, CRACK, WHOOSH) para não poluir a arte.",
                        checked = settings.filterSfx,
                        onCheckedChange = { enabled ->
                            app.preferences.update { it.copy(filterSfx = enabled) }
                        }
                    )

                    Spacer(Modifier.height(12.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceVariant)
                            .padding(10.dp)
                    ) {
                        Text(
                            "Dicionário de 250+ gírias & expressões difíceis ativo + Zoom Virtual para texto pequeno",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }
                }
            }
        }

        // 6) Ideia 9: Perfis por Aplicativo de Leitura
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_hq_apps),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "Perfis por Aplicativo de Leitura",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(Modifier.height(8.dp))

                    SettingToggleRow(
                        title = "Detectar app leitor automaticamente",
                        subtitle = "Aplica modo de leitura e área útil salvos conforme o app aberto.",
                        checked = settings.enableAutoReaderProfile,
                        onCheckedChange = { enabled ->
                            app.preferences.update { it.copy(enableAutoReaderProfile = enabled) }
                        }
                    )

                    if (!hasUsagePermission) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = onRequestUsageStatsPermission,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Permitir detecção de app leitor")
                        }
                    } else {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Permissão de acesso de uso ativa",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary
                        )
                    }

                    if (readerProfiles.isNotEmpty()) {
                        Spacer(Modifier.height(10.dp))
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                "Perfis salvos (${readerProfiles.size})",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFB4BBD2)
                            )
                            readerProfiles.take(8).forEach { profile ->
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        profile.displayName,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = FontWeight.Medium
                                    )
                                    Text(
                                        formatReaderProfileSummary(profile),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 7) Smart 4GB RAM Manager card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            painter = painterResource(R.drawable.ic_hq_memory),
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
private fun SettingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                fontWeight = FontWeight.Medium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else Color(0xFF7C839E)
            )
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) Color(0xFFA0A7C0) else Color(0xFF6B728E)
            )
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled
        )
    }
}

@Composable
private fun LanguagePackRow(
    label: String,
    isDownloaded: Boolean?,
    isDownloading: Boolean,
    onDownload: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, fontWeight = FontWeight.Medium, style = MaterialTheme.typography.bodyMedium)
            Text(
                when {
                    isDownloading -> "Baixando pacote (~30 MB)..."
                    isDownloaded == true -> "Pronto (100% offline, ~50 MB RAM)"
                    isDownloaded == false -> "Necessário baixar 1x (~30 MB)"
                    else -> "Verificando pacote..."
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (isDownloaded == true) MaterialTheme.colorScheme.secondary else Color(0xFFA0A7C0)
            )
        }
        if (isDownloaded != true) {
            Spacer(Modifier.width(8.dp))
            OutlinedButton(
                enabled = !isDownloading,
                onClick = onDownload,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(if (isDownloading) "Baixando..." else "Baixar")
            }
        }
    }
}

private fun formatReaderProfileSummary(profile: ReaderAppProfile): String {
    val modeLabel = when (profile.readingMode) {
        ReadingModePreference.AUTO -> "Auto"
        ReadingModePreference.MANGA_RTL -> "Mangá ←"
        ReadingModePreference.WESTERN_LTR -> "HQ →"
    }
    val zoneLabel = if (profile.scanZone == ScanZone.FULL) {
        ""
    } else {
        " + ${profile.scanZone.shortBadge.ifBlank { profile.scanZone.labelPt }}"
    }
    return "$modeLabel$zoneLabel"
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

        items(activeEntries, key = { it.id }, contentType = { "glossary_entry" }) { entry ->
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
    val settings by app.preferences.settings.collectAsState()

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
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(8.dp))
            OutlinedButton(
                onClick = { app.contextMemory.clearAll() },
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text("Limpar")
            }
        }
        Spacer(Modifier.height(8.dp))

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            shape = RoundedCornerShape(12.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Salvar histórico de traduções",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        color = if (!settings.incognitoMode) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            Color(0xFF7C839E)
                        }
                    )
                    Text(
                        when {
                            settings.incognitoMode -> "Bloqueado pelo Modo Anônimo"
                            settings.saveTranslationHistory -> "Gravando últimas falas traduzidas"
                            else -> "Desativado — novas falas não serão salvas"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (settings.incognitoMode) {
                            Color(0xFFC084FC)
                        } else {
                            Color(0xFFA0A7C0)
                        }
                    )
                }
                Spacer(Modifier.width(8.dp))
                Switch(
                    checked = settings.effectiveSaveHistory,
                    enabled = !settings.incognitoMode,
                    onCheckedChange = { enabled ->
                        app.preferences.update { it.copy(saveTranslationHistory = enabled) }
                    }
                )
            }
        }
        Spacer(Modifier.height(10.dp))

        if (history.isEmpty()) {
            Text(
                when {
                    settings.incognitoMode ->
                        "Modo Anônimo ativo: o histórico foi apagado e nenhuma tradução está sendo salva."
                    !settings.saveTranslationHistory ->
                        "Salvamento de histórico desativado. Ative a opção acima se quiser registrar as últimas falas."
                    else ->
                        "Nenhuma fala traduzida ainda. Quando você traduzir uma página, o texto original e o ajuste da IA aparecerão aqui."
                },
                color = Color(0xFFA0A7C0)
            )
        } else {
            val reversedHistory = remember(history) { history.asReversed() }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                itemsIndexed(
                    items = reversedHistory,
                    key = { idx, item -> "${idx}_${item.originalEn.hashCode()}" },
                    contentType = { _, _ -> "history_item" }
                ) { _, item ->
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
                                "Original: ${item.originalEn}",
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
