package com.hqtranslate.app.overlay

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.widget.Toast
import java.util.Locale

/**
 * Ideia 7: Native Android Text-To-Speech pronunciation helper (0 MB extra APK weight).
 * Lazily initializes TextToSpeech ONLY on the first "Ouvir" tap so zero RAM is used
 * if the user never invokes audio pronunciation.
 */
class BubbleTtsHelper(context: Context) {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var isReady: Boolean = false

    private var pendingText: String? = null
    private var pendingLangCode: String = "en"

    @Synchronized
    fun speak(text: String, languageCode: String) {
        val cleanText = text.trim()
        if (cleanText.isEmpty()) return

        val engine = tts
        if (engine == null) {
            pendingText = cleanText
            pendingLangCode = languageCode
            isReady = false
            try {
                tts = TextToSpeech(appContext) { status ->
                    onTtsInitialized(status)
                }
            } catch (_: Throwable) {
                pendingText = null
                isReady = false
                tts = null
                showToast("TTS indisponível neste aparelho.")
            }
            return
        }

        if (!isReady) {
            pendingText = cleanText
            pendingLangCode = languageCode
            return
        }

        speakInternal(engine, cleanText, languageCode)
    }

    @Synchronized
    private fun onTtsInitialized(status: Int) {
        val engine = tts ?: return
        if (status == TextToSpeech.SUCCESS) {
            isReady = true
            val queuedText = pendingText
            val queuedLang = pendingLangCode
            pendingText = null
            if (!queuedText.isNullOrBlank()) {
                speakInternal(engine, queuedText, queuedLang)
            }
        } else {
            pendingText = null
            isReady = false
            runCatching { engine.shutdown() }
            tts = null
            showToast("TTS indisponível neste aparelho.")
        }
    }

    private fun speakInternal(engine: TextToSpeech, text: String, languageCode: String) {
        val normalizedLang = languageCode.trim().lowercase(Locale.ROOT).ifEmpty { "en" }
        val targetLocale = mapLocale(normalizedLang)
        val langResult = runCatching { engine.setLanguage(targetLocale) }
            .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)

        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            if (normalizedLang == "ja" || normalizedLang == "ko" || normalizedLang == "es") {
                showToast("Pacote de voz $normalizedLang não instalado no Android.")
                return
            }
            val fallbackResult = runCatching { engine.setLanguage(Locale.US) }
                .getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
            if (fallbackResult == TextToSpeech.LANG_MISSING_DATA ||
                fallbackResult == TextToSpeech.LANG_NOT_SUPPORTED
            ) {
                showToast("Pacote de voz $normalizedLang não instalado no Android.")
                return
            }
        }

        runCatching {
            engine.setSpeechRate(0.95f)
            engine.speak(
                text,
                TextToSpeech.QUEUE_FLUSH,
                null,
                "hqtranslate_bubble_${System.currentTimeMillis()}"
            )
        }
    }

    private fun mapLocale(languageCode: String): Locale {
        return when (languageCode) {
            "en" -> Locale.US
            "es" -> Locale.forLanguageTag("es-ES")
            "ja" -> Locale.JAPANESE
            "ko" -> Locale.KOREAN
            else -> Locale.US
        }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            runCatching {
                Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Synchronized
    fun stop() {
        pendingText = null
        runCatching { tts?.stop() }
    }

    @Synchronized
    fun shutdown() {
        pendingText = null
        isReady = false
        val engine = tts
        tts = null
        if (engine != null) {
            runCatching { engine.stop() }
            runCatching { engine.shutdown() }
        }
    }
}
