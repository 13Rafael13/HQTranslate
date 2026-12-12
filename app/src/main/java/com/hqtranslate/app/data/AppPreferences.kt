package com.hqtranslate.app.data

import android.content.Context
import com.hqtranslate.app.core.ReadingModePreference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UserSettings(
    val readingMode: ReadingModePreference = ReadingModePreference.AUTO,
    val filterSfx: Boolean = true,
    val enableStage2Revisor: Boolean = true,
    val autoUnloadIdleMinutes: Int = 2,
    val localLlmModelPath: String = "",
    val activeComicTitle: String = "Geral"
)

class AppPreferences(context: Context) {

    private val prefs = context.getSharedPreferences("hqtranslate_prefs", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(load())
    val settings: StateFlow<UserSettings> = _settings.asStateFlow()

    private fun load(): UserSettings {
        val modeName = prefs.getString(KEY_READING_MODE, ReadingModePreference.AUTO.name)
        val mode = runCatching { ReadingModePreference.valueOf(modeName ?: "") }
            .getOrDefault(ReadingModePreference.AUTO)
        return UserSettings(
            readingMode = mode,
            filterSfx = prefs.getBoolean(KEY_FILTER_SFX, true),
            enableStage2Revisor = prefs.getBoolean(KEY_STAGE2_ENABLED, true),
            autoUnloadIdleMinutes = prefs.getInt(KEY_IDLE_MINUTES, 2).coerceIn(1, 15),
            localLlmModelPath = prefs.getString(KEY_LLM_MODEL_PATH, "") ?: "",
            activeComicTitle = prefs.getString(KEY_ACTIVE_COMIC, "Geral") ?: "Geral"
        )
    }

    fun update(transform: (UserSettings) -> UserSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        prefs.edit()
            .putString(KEY_READING_MODE, next.readingMode.name)
            .putBoolean(KEY_FILTER_SFX, next.filterSfx)
            .putBoolean(KEY_STAGE2_ENABLED, next.enableStage2Revisor)
            .putInt(KEY_IDLE_MINUTES, next.autoUnloadIdleMinutes)
            .putString(KEY_LLM_MODEL_PATH, next.localLlmModelPath)
            .putString(KEY_ACTIVE_COMIC, next.activeComicTitle)
            .apply()
    }

    companion object {
        private const val KEY_READING_MODE = "reading_mode"
        private const val KEY_FILTER_SFX = "filter_sfx"
        private const val KEY_STAGE2_ENABLED = "stage2_enabled"
        private const val KEY_IDLE_MINUTES = "idle_unload_minutes"
        private const val KEY_LLM_MODEL_PATH = "llm_model_path"
        private const val KEY_ACTIVE_COMIC = "active_comic_title"
    }
}
