package com.hqtranslate.app

import android.app.Application
import com.hqtranslate.app.core.ComicOcrEngine
import com.hqtranslate.app.data.AppPreferences
import com.hqtranslate.app.data.GlossaryRepository
import com.hqtranslate.app.data.PhraseCacheRepository
import com.hqtranslate.app.data.ReaderProfileRepository
import com.hqtranslate.app.memory.RamManager
import com.hqtranslate.app.translation.ContextMemory
import com.hqtranslate.app.translation.FastOfflineTranslator
import com.hqtranslate.app.translation.FrequencyLearner
import com.hqtranslate.app.translation.MiniLlmRevisor

/**
 * Lazy-initialized Application container so idle RAM stays minimal on 4GB devices.
 * Heavy modules (OCR, Translator) are only instantiated on first use and released when idle.
 */
class HQTranslateApp : Application() {

    private val ocrEngineLazy = lazy { ComicOcrEngine() }
    private val fastTranslatorLazy = lazy { FastOfflineTranslator() }

    val preferences: AppPreferences by lazy { AppPreferences(this) }
    val glossaryRepository: GlossaryRepository by lazy { GlossaryRepository(this) }
    val phraseCache: PhraseCacheRepository by lazy { PhraseCacheRepository(this) }
    val readerProfiles: ReaderProfileRepository by lazy { ReaderProfileRepository(this) }
    val contextMemory: ContextMemory by lazy { ContextMemory() }
    val frequencyLearner: FrequencyLearner by lazy { FrequencyLearner(this) }
    val ocrEngine: ComicOcrEngine by ocrEngineLazy
    val fastTranslator: FastOfflineTranslator by fastTranslatorLazy
    val miniLlmRevisor: MiniLlmRevisor by lazy { MiniLlmRevisor() }

    @Volatile
    var onExtraIdleCleanup: (() -> Unit)? = null

    val ramManager: RamManager by lazy {
        RamManager(
            context = this,
            revisor = miniLlmRevisor,
            contextMemory = contextMemory,
            onReleaseHeavyModules = {
                if (ocrEngineLazy.isInitialized()) {
                    ocrEngine.release()
                }
                if (fastTranslatorLazy.isInitialized()) {
                    fastTranslator.release()
                }
                runCatching { onExtraIdleCleanup?.invoke() }
            }
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ramManager.onTrimMemory(level)
    }
}
