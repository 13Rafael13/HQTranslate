package com.hqtranslate.app.translation

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.hqtranslate.app.core.SourceLanguageMode
import com.hqtranslate.app.data.GlossaryEntry
import com.hqtranslate.app.data.PhraseCacheRepository
import kotlinx.coroutines.tasks.await
import java.util.concurrent.ConcurrentHashMap

/**
 * Stage 1: Fast offline neural translator (Google ML Kit Translate EN/ES/JA/KO -> PT).
 * Uses ~50-80MB RAM and translates an entire comic page in < 200ms so the user
 * sees the mask immediately while Stage 2 (Mini-LLM Revisor) refines context.
 * Also integrates Ideia 3 (persistent phrase cache) and Ideia 8 (multi-language ID).
 */
class FastOfflineTranslator {

    private val translators = ConcurrentHashMap<String, Translator>()

    @Volatile
    private var languageIdentifier: LanguageIdentifier? = null
    private val langIdLock = Any()

    private fun normalizeLangCode(code: String?): String {
        val clean = code?.trim()?.lowercase()?.substringBefore('-') ?: "en"
        return when (clean) {
            "en", "es", "ja", "ko" -> clean
            else -> "en"
        }
    }

    private fun toTranslateLanguage(sourceLangCode: String): String {
        return when (normalizeLangCode(sourceLangCode)) {
            "es" -> TranslateLanguage.SPANISH
            "ja" -> TranslateLanguage.JAPANESE
            "ko" -> TranslateLanguage.KOREAN
            else -> TranslateLanguage.ENGLISH
        }
    }

    private fun getOrCreateTranslator(sourceLangCode: String = "en"): Translator {
        val lang = normalizeLangCode(sourceLangCode)
        return translators.computeIfAbsent(lang) {
            Translation.getClient(
                TranslatorOptions.Builder()
                    .setSourceLanguage(toTranslateLanguage(lang))
                    .setTargetLanguage(TranslateLanguage.PORTUGUESE)
                    .build()
            )
        }
    }

    private fun getOrCreateLanguageIdentifier(): LanguageIdentifier {
        return languageIdentifier ?: synchronized(langIdLock) {
            languageIdentifier ?: LanguageIdentification.getClient().also {
                languageIdentifier = it
            }
        }
    }

    suspend fun isModelDownloaded(sourceLangCode: String = "en"): Boolean {
        val modelManager = RemoteModelManager.getInstance()
        val ptModel = TranslateRemoteModel.Builder(TranslateLanguage.PORTUGUESE).build()
        val srcModel = TranslateRemoteModel.Builder(toTranslateLanguage(sourceLangCode)).build()
        val ptReady = runCatching { modelManager.isModelDownloaded(ptModel).await() }.getOrDefault(false)
        val srcReady = runCatching { modelManager.isModelDownloaded(srcModel).await() }.getOrDefault(false)
        return ptReady && srcReady
    }

    suspend fun ensureModelDownloaded(sourceLangCode: String = "en"): Boolean {
        val conditions = DownloadConditions.Builder().build()
        return runCatching {
            getOrCreateTranslator(sourceLangCode).downloadModelIfNeeded(conditions).await()
            true
        }.getOrDefault(false)
    }

    suspend fun detectLanguageCode(text: String, preference: SourceLanguageMode): String {
        if (preference != SourceLanguageMode.AUTO && preference.code != null) {
            return normalizeLangCode(preference.code)
        }
        if (text.isBlank()) return "en"

        // Fast deterministic script heuristic for CJK/Hangul (works offline even before Play Services warms up)
        detectScriptLanguage(text)?.let { return it }

        val identified = runCatching {
            getOrCreateLanguageIdentifier().identifyLanguage(text).await()
        }.getOrNull()

        if (identified.isNullOrBlank() || identified == LanguageIdentifier.UNDETERMINED_LANGUAGE_TAG) {
            return "en"
        }
        return when (identified.lowercase().substringBefore('-')) {
            "es" -> "es"
            "ja" -> "ja"
            "ko" -> "ko"
            "en" -> "en"
            else -> "en"
        }
    }

    internal fun detectScriptLanguage(text: String): String? {
        var hasHangul = false
        var hasKana = false
        var hasKanji = false

        for (ch in text) {
            when (ch.code) {
                in 0xAC00..0xD7AF, in 0x1100..0x11FF, in 0x3130..0x318F -> {
                    hasHangul = true
                    break
                }
                in 0x3040..0x309F, in 0x30A0..0x30FF -> {
                    hasKana = true
                }
                in 0x4E00..0x9FFF -> {
                    hasKanji = true
                }
            }
        }
        return when {
            hasHangul -> "ko"
            hasKana || hasKanji -> "ja"
            else -> null
        }
    }

    suspend fun translate(
        text: String,
        glossary: List<GlossaryEntry>,
        sourceLangCode: String = "en",
        phraseCache: PhraseCacheRepository? = null
    ): String {
        if (text.isBlank()) return ""
        val lang = normalizeLangCode(sourceLangCode)

        // Ideia 3: 0 ms persistent phrase cache hit
        phraseCache?.get(lang, text)?.let { cached ->
            return cached
        }

        val (protectedInput, tokenMap) = protectGlossaryTerms(text, glossary)
        var succeeded = false
        val rawTranslated = runCatching {
            getOrCreateTranslator(lang).translate(protectedInput).await().also {
                succeeded = true
            }
        }.getOrElse {
            text
        }
        val restored = restoreGlossaryTerms(rawTranslated, tokenMap)

        // Only cache clean translations where comic-specific glossary didn't override terms
        if (succeeded && tokenMap.isEmpty() && restored.isNotBlank()) {
            phraseCache?.put(lang, text, restored)
        }
        return restored
    }

    /**
     * Replaces glossary terms with neutral placeholders before Stage 1 translation
     * so character names and special terms are never distorted.
     */
    internal fun protectGlossaryTerms(
        text: String,
        glossary: List<GlossaryEntry>
    ): Pair<String, Map<String, String>> {
        if (glossary.isEmpty()) return text to emptyMap()
        var working = text
        val map = LinkedHashMap<String, String>()
        val sorted = glossary
            .filter { it.originalTerm.isNotBlank() }
            .sortedByDescending { it.originalTerm.length }

        sorted.forEachIndexed { idx, entry ->
            val regex = Regex("\\b${Regex.escape(entry.originalTerm)}\\b", RegexOption.IGNORE_CASE)
            if (regex.containsMatchIn(working)) {
                val placeholder = "HQTERM${idx}X"
                working = regex.replace(working, placeholder)
                map[placeholder] = entry.effectiveTarget
            }
        }
        return working to map
    }

    internal fun restoreGlossaryTerms(text: String, tokenMap: Map<String, String>): String {
        var result = text
        for ((placeholder, target) in tokenMap) {
            result = result.replace(placeholder, target, ignoreCase = true)
        }
        return result
    }

    fun release() {
        val snapshot = translators.values.toList()
        translators.clear()
        snapshot.forEach { translator ->
            runCatching { translator.close() }
        }
        synchronized(langIdLock) {
            runCatching { languageIdentifier?.close() }
            languageIdentifier = null
        }
    }
}
