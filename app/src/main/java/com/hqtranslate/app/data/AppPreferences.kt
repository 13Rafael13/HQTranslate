package com.hqtranslate.app.data

import android.content.Context
import com.hqtranslate.app.core.CustomWorkArea
import com.hqtranslate.app.core.PhraseCacheMode
import com.hqtranslate.app.core.ReadingModePreference
import com.hqtranslate.app.core.ScanZone
import com.hqtranslate.app.core.SourceLanguageMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UserSettings(
    val readingMode: ReadingModePreference = ReadingModePreference.AUTO,
    val scanZone: ScanZone = ScanZone.FULL,
    val trimMarginPercent: Int = 0,
    val filterSfx: Boolean = true,
    val enableStage2Revisor: Boolean = true,
    val autoUnloadIdleMinutes: Int = 2,
    val activeComicTitle: String = "Geral",
    val idleFadeSideButton: Boolean = true,
    val enableTargetLupa: Boolean = true,
    val phraseCacheMode: PhraseCacheMode = PhraseCacheMode.SMART_REPEATED,
    val enablePhraseCache: Boolean = true,
    val grayscaleOcr: Boolean = true,
    val sourceLanguageMode: SourceLanguageMode = SourceLanguageMode.AUTO,
    val enableAutoReaderProfile: Boolean = true,
    val passThroughOverlay: Boolean = false,
    val customWorkAreaEnabled: Boolean = false,
    val customWorkArea: CustomWorkArea = CustomWorkArea(),
    val incognitoMode: Boolean = false,
    val saveTranslationHistory: Boolean = true,
    val miniLlmModelPath: String = "",
    val useMiniLlmForSrt: Boolean = true
) {
    val effectiveSaveHistory: Boolean
        get() = !incognitoMode && saveTranslationHistory

    val effectivePhraseCacheMode: PhraseCacheMode
        get() = if (incognitoMode) PhraseCacheMode.OFF else phraseCacheMode
}

class AppPreferences(context: Context) {

    private val prefs = context.getSharedPreferences("hqtranslate_prefs", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private fun load(): UserSettings {
        val modeName = prefs.getString(KEY_READING_MODE, ReadingModePreference.AUTO.name)
        val mode = runCatching { ReadingModePreference.valueOf(modeName ?: "") }
            .getOrDefault(ReadingModePreference.AUTO)
        val zoneName = prefs.getString(KEY_SCAN_ZONE, ScanZone.FULL.name)
        val zone = runCatching { ScanZone.valueOf(zoneName ?: "") }
            .getOrDefault(ScanZone.FULL)
        val langName = prefs.getString(KEY_SOURCE_LANG_MODE, SourceLanguageMode.AUTO.name)
        val langMode = runCatching { SourceLanguageMode.valueOf(langName ?: "") }
            .getOrDefault(SourceLanguageMode.AUTO)
        val cacheMode = if (prefs.contains(KEY_PHRASE_CACHE_MODE)) {
            val savedMode = prefs.getString(KEY_PHRASE_CACHE_MODE, PhraseCacheMode.SMART_REPEATED.name)
            runCatching { PhraseCacheMode.valueOf(savedMode ?: "") }
                .getOrDefault(PhraseCacheMode.SMART_REPEATED)
        } else {
            val legacyEnabled = prefs.getBoolean(KEY_ENABLE_PHRASE_CACHE, true)
            if (legacyEnabled) PhraseCacheMode.SMART_REPEATED else PhraseCacheMode.OFF
        }
        val loadedArea = CustomWorkArea(
            left = prefs.getFloat(KEY_CUSTOM_AREA_LEFT, 0.0f).coerceIn(0f, 1f),
            top = prefs.getFloat(KEY_CUSTOM_AREA_TOP, 0.04f).coerceIn(0f, 1f),
            right = prefs.getFloat(KEY_CUSTOM_AREA_RIGHT, 1.0f).coerceIn(0f, 1f),
            bottom = prefs.getFloat(KEY_CUSTOM_AREA_BOTTOM, 0.96f).coerceIn(0f, 1f)
        )
        val customArea = if (loadedArea.isValid) loadedArea else CustomWorkArea()
        val customAreaEnabled = prefs.getBoolean(KEY_CUSTOM_AREA_ENABLED, false) && loadedArea.isValid
        return UserSettings(
            readingMode = mode,
            scanZone = zone,
            trimMarginPercent = prefs.getInt(KEY_TRIM_MARGIN, 0).coerceIn(0, 20),
            filterSfx = prefs.getBoolean(KEY_FILTER_SFX, true),
            enableStage2Revisor = prefs.getBoolean(KEY_STAGE2_ENABLED, true),
            autoUnloadIdleMinutes = prefs.getInt(KEY_IDLE_MINUTES, 2).coerceIn(1, 15),
            activeComicTitle = prefs.getString(KEY_ACTIVE_COMIC, "Geral") ?: "Geral",
            idleFadeSideButton = prefs.getBoolean(KEY_IDLE_FADE_SIDE_BUTTON, true),
            enableTargetLupa = prefs.getBoolean(KEY_ENABLE_TARGET_LUPA, true),
            phraseCacheMode = cacheMode,
            enablePhraseCache = cacheMode != PhraseCacheMode.OFF,
            grayscaleOcr = prefs.getBoolean(KEY_GRAYSCALE_OCR, true),
            sourceLanguageMode = langMode,
            enableAutoReaderProfile = prefs.getBoolean(KEY_ENABLE_AUTO_READER_PROFILE, true),
            passThroughOverlay = prefs.getBoolean(KEY_PASS_THROUGH_OVERLAY, false),
            customWorkAreaEnabled = customAreaEnabled,
            customWorkArea = customArea,
            incognitoMode = prefs.getBoolean(KEY_INCOGNITO_MODE, false),
            saveTranslationHistory = prefs.getBoolean(KEY_SAVE_TRANSLATION_HISTORY, true)
        )
    }

    fun update(transform: (UserSettings) -> UserSettings) {
        val prev = _settings.value
        val rawNext = transform(prev)
        val syncedMode = when {
            rawNext.phraseCacheMode != prev.phraseCacheMode -> rawNext.phraseCacheMode
            rawNext.enablePhraseCache != prev.enablePhraseCache -> {
                if (rawNext.enablePhraseCache) PhraseCacheMode.SMART_REPEATED else PhraseCacheMode.OFF
            }
            else -> rawNext.phraseCacheMode
        }
        val safeArea = if (rawNext.customWorkArea.isValid) rawNext.customWorkArea else CustomWorkArea()
        val safeAreaEnabled = rawNext.customWorkAreaEnabled && rawNext.customWorkArea.isValid
        val next = rawNext.copy(
            phraseCacheMode = syncedMode,
            enablePhraseCache = syncedMode != PhraseCacheMode.OFF,
            customWorkAreaEnabled = safeAreaEnabled,
            customWorkArea = safeArea
        )
        _settings.value = next
        prefs.edit()
            .putString(KEY_READING_MODE, next.readingMode.name)
            .putString(KEY_SCAN_ZONE, next.scanZone.name)
            .putInt(KEY_TRIM_MARGIN, next.trimMarginPercent)
            .putBoolean(KEY_FILTER_SFX, next.filterSfx)
            .putBoolean(KEY_STAGE2_ENABLED, next.enableStage2Revisor)
            .putInt(KEY_IDLE_MINUTES, next.autoUnloadIdleMinutes)
            .putString(KEY_ACTIVE_COMIC, next.activeComicTitle)
            .putBoolean(KEY_IDLE_FADE_SIDE_BUTTON, next.idleFadeSideButton)
            .putBoolean(KEY_ENABLE_TARGET_LUPA, next.enableTargetLupa)
            .putString(KEY_PHRASE_CACHE_MODE, next.phraseCacheMode.name)
            .putBoolean(KEY_ENABLE_PHRASE_CACHE, next.enablePhraseCache)
            .putBoolean(KEY_GRAYSCALE_OCR, next.grayscaleOcr)
            .putString(KEY_SOURCE_LANG_MODE, next.sourceLanguageMode.name)
            .putBoolean(KEY_ENABLE_AUTO_READER_PROFILE, next.enableAutoReaderProfile)
            .putBoolean(KEY_PASS_THROUGH_OVERLAY, next.passThroughOverlay)
            .putBoolean(KEY_CUSTOM_AREA_ENABLED, next.customWorkAreaEnabled)
            .putFloat(KEY_CUSTOM_AREA_LEFT, next.customWorkArea.left)
            .putFloat(KEY_CUSTOM_AREA_TOP, next.customWorkArea.top)
            .putFloat(KEY_CUSTOM_AREA_RIGHT, next.customWorkArea.right)
            .putFloat(KEY_CUSTOM_AREA_BOTTOM, next.customWorkArea.bottom)
            .putBoolean(KEY_INCOGNITO_MODE, next.incognitoMode)
            .putBoolean(KEY_SAVE_TRANSLATION_HISTORY, next.saveTranslationHistory)
            .putString(KEY_MINI_LLM_MODEL_PATH, next.miniLlmModelPath)
            .putBoolean(KEY_USE_MINI_LLM_FOR_SRT, next.useMiniLlmForSrt)
            .apply()
    }

    companion object {
        private const val KEY_READING_MODE = "reading_mode"
        private const val KEY_SCAN_ZONE = "scan_zone"
        private const val KEY_TRIM_MARGIN = "trim_margin_percent"
        private const val KEY_FILTER_SFX = "filter_sfx"
        private const val KEY_STAGE2_ENABLED = "stage2_enabled"
        private const val KEY_IDLE_MINUTES = "idle_unload_minutes"
        private const val KEY_ACTIVE_COMIC = "active_comic_title"
        private const val KEY_IDLE_FADE_SIDE_BUTTON = "idle_fade_side_button"
        private const val KEY_ENABLE_TARGET_LUPA = "enable_target_lupa"
        private const val KEY_PHRASE_CACHE_MODE = "phrase_cache_mode"
        private const val KEY_ENABLE_PHRASE_CACHE = "enable_phrase_cache"
        private const val KEY_GRAYSCALE_OCR = "grayscale_ocr"
        private const val KEY_SOURCE_LANG_MODE = "source_language_mode"
        private const val KEY_ENABLE_AUTO_READER_PROFILE = "enable_auto_reader_profile"
        private const val KEY_PASS_THROUGH_OVERLAY = "pass_through_overlay"
        private const val KEY_CUSTOM_AREA_ENABLED = "custom_area_enabled"
        private const val KEY_CUSTOM_AREA_LEFT = "custom_area_left"
        private const val KEY_CUSTOM_AREA_TOP = "custom_area_top"
        private const val KEY_CUSTOM_AREA_RIGHT = "custom_area_right"
        private const val KEY_CUSTOM_AREA_BOTTOM = "custom_area_bottom"
        private const val KEY_INCOGNITO_MODE = "incognito_mode"
        private const val KEY_SAVE_TRANSLATION_HISTORY = "save_translation_history"
        private const val KEY_MINI_LLM_MODEL_PATH = "mini_llm_model_path"
        private const val KEY_USE_MINI_LLM_FOR_SRT = "use_mini_llm_for_srt"
    }
}
