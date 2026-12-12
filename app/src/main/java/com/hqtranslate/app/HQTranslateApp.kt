package com.hqtranslate.app

import android.app.Application
import com.hqtranslate.app.core.ComicOcrEngine
import com.hqtranslate.app.data.AppPreferences
import com.hqtranslate.app.data.GlossaryRepository
import com.hqtranslate.app.memory.RamManager
import com.hqtranslate.app.translation.ContextMemory
import com.hqtranslate.app.translation.FastOfflineTranslator
import com.hqtranslate.app.translation.MiniLlmRevisor

class HQTranslateApp : Application() {

    lateinit var preferences: AppPreferences
        private set
    lateinit var glossaryRepository: GlossaryRepository
        private set
    lateinit var contextMemory: ContextMemory
        private set
    lateinit var ocrEngine: ComicOcrEngine
        private set
    lateinit var fastTranslator: FastOfflineTranslator
        private set
    lateinit var miniLlmRevisor: MiniLlmRevisor
        private set
    lateinit var ramManager: RamManager
        private set

    override fun onCreate() {
        super.onCreate()
        preferences = AppPreferences(this)
        glossaryRepository = GlossaryRepository(this)
        contextMemory = ContextMemory()
        ocrEngine = ComicOcrEngine()
        fastTranslator = FastOfflineTranslator()
        miniLlmRevisor = MiniLlmRevisor(this)
        ramManager = RamManager(this, miniLlmRevisor, contextMemory)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::ramManager.isInitialized) {
            ramManager.onTrimMemory(level)
        }
    }
}
