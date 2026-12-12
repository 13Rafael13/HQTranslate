package com.hqtranslate.app.data

import android.content.Context
import com.hqtranslate.app.core.ReadingModePreference
import com.hqtranslate.app.core.ScanZone
import com.hqtranslate.app.core.SourceLanguageMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UserSettings(
    val readingMode: ReadingModePreference = ReadingModePreference.AUTO,
    val scanZone: ScanZone = ScanZone.FULL,
    val trimMarginPercent: Int = 6,
    val filterSfx: Boolean = true,
    val enableStage2Revisor: Boolean = true,
    val autoUnloadIdleMinutes: Int = 2,
    val activeComicTitle: String = "Geral",
    val idleFadeSideButton: Boolean = true,
    val enableTargetLupa: Boolean = true,
    val enablePhraseCache: Boolean = true,
    val grayscaleOcr: Boolean = true,
    val sourceLanguageMode: SourceLanguageMode = SourceLanguageMode.AUTO,
    val enableAutoReaderProfile: Boolean = true,
    val passThroughOverlay: Boolean = false
)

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
        return UserSettings(
            readingMode = mode,
            scanZone = zone,
            trimMarginPercent = prefs.getInt(KEY_TRIM_MARGIN, 6).coerceIn(0, 20),
            filterSfx = prefs.getBoolean(KEY_FILTER_SFX, true),
            enableStage2Revisor = prefs.getBoolean(KEY_STAGE2_ENABLED, true),
            autoUnloadIdleMinutes = prefs.getInt(KEY_IDLE_MINUTES, 2).coerceIn(1, 15),
            activeComicTitle = prefs.getString(KEY_ACTIVE_COMIC, "Geral") ?: "Geral",
            idleFadeSideButton = prefs.getBoolean(KEY_IDLE_FADE_SIDE_BUTTON, true),
            enableTargetLupa = prefs.getBoolean(KEY_ENABLE_TARGET_LUPA, true),
            enablePhraseCache = prefs.getBoolean(KEY_ENABLE_PHRASE_CACHE, true),
            grayscaleOcr = prefs.getBoolean(KEY_GRAYSCALE_OCR, true),
            sourceLanguageMode = langMode,
            enableAutoReaderProfile = prefs.getBoolean(KEY_ENABLE_AUTO_READER_PROFILE, true),
            passThroughOverlay = prefs.getBoolean(KEY_PASS_THROUGH_OVERLAY, false)
        )
    }

    fun update(transform: (UserSettings) -> UserSettings) {
        val next = transform(_settings.value)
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
            .putBoolean(KEY_ENABLE_PHRASE_CACHE, next.enablePhraseCache)
            .putBoolean(KEY_GRAYSCALE_OCR, next.grayscaleOcr)
            .putString(KEY_SOURCE_LANG_MODE, next.sourceLanguageMode.name)
            .putBoolean(KEY_ENABLE_AUTO_READER_PROFILE, next.enableAutoReaderProfile)
            .putBoolean(KEY_PASS_THROUGH_OVERLAY, next.passThroughOverlay)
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
        private const val KEY_ENABLE_PHRASE_CACHE = "enable_phrase_cache"
        private const val KEY_GRAYSCALE_OCR = "grayscale_ocr"
        private const val KEY_SOURCE_LANG_MODE = "source_language_mode"
        private const val KEY_ENABLE_AUTO_READER_PROFILE = "enable_auto_reader_profile"
        private const val KEY_PASS_THROUGH_OVERLAY = "pass_through_overlay"
    }
}
