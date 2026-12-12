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
    val readingOrderIndex: Int = 0
) {
    val displayText: String
        get() = finalTranslation.ifBlank { draftTranslation.ifBlank { originalText } }
}

data class ScreenTranslationResult(
    val screenHash: Long,
    val comicMode: DetectedComicMode,
    val bubbles: List<TextBubble>,
    val timestampMs: Long = System.currentTimeMillis()
)
