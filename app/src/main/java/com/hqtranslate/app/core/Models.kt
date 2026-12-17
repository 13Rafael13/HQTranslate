package com.hqtranslate.app.core

import android.graphics.Color
import android.graphics.Rect

enum class ReadingModePreference {
    AUTO,
    MANGA_RTL,
    WESTERN_LTR
}

enum class DetectedComicMode {
    MANGA_RTL,
    WESTERN_LTR
}

/**
 * Ideia 3: Recorte de área útil (ignorar bordas fixas e traduzir só metade de cima/baixo em Webtoons).
 */
enum class ScanZone(val labelPt: String, val shortBadge: String) {
    FULL("Tela inteira", ""),
    TOP_HALF("Metade cima", "Topo"),
    BOTTOM_HALF("Metade baixo", "Base"),
    CENTER("Centro", "Centro")
}

/**
 * Ideia 8: Idioma de origem para OCR e tradução offline (EN/ES/JA/KO -> PT).
 */
enum class SourceLanguageMode(val labelPt: String, val code: String?) {
    AUTO("Auto", null),
    EN("Inglês", "en"),
    ES("Espanhol", "es"),
    JA("Japonês", "ja"),
    KO("Coreano", "ko")
}

/**
 * Modo de cache de frases traduzidas (Desligado / Só repetidas / Salvar todas).
 */
enum class PhraseCacheMode(val labelPt: String) {
    OFF("Não salvar"),
    SMART_REPEATED("Só repetidas"),
    SAVE_ALL("Salvar todas")
}

data class TextBubble(
    val id: Int,
    val bounds: Rect,
    val originalText: String,
    val draftTranslation: String = "",
    val finalTranslation: String = "",
    val isRevisedByLlm: Boolean = false,
    val backgroundColor: Int = Color.WHITE,
    val textColor: Int = Color.BLACK,
    val isNarrationBox: Boolean = false,
    val readingOrderIndex: Int = 0,
    val isFloatingOnArt: Boolean = false,
    val detectedLanguageCode: String = "en"
) {
    val displayText: String
        get() = finalTranslation.ifBlank { draftTranslation.ifBlank { originalText } }
}

data class ScreenTranslationResult(
    val screenHash: Long,
    val comicMode: DetectedComicMode,
    val bubbles: List<TextBubble>,
    val scanZone: ScanZone = ScanZone.FULL,
    val timestampMs: Long = System.currentTimeMillis(),
    val sourceLanguageMode: SourceLanguageMode = SourceLanguageMode.AUTO,
    val activeComicTitle: String = "Geral"
)

data class CustomWorkArea(
    val left: Float = 0.0f,
    val top: Float = 0.04f,
    val right: Float = 1.0f,
    val bottom: Float = 0.96f
) {
    val isValid: Boolean
        get() = left in 0f..0.88f &&
            top in 0f..0.90f &&
            right in 0.12f..1f &&
            bottom in 0.10f..1f &&
            (right - left) >= 0.12f &&
            (bottom - top) >= 0.10f
}

