package com.hqtranslate.app.translation

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.hqtranslate.app.data.GlossaryEntry
import kotlinx.coroutines.tasks.await

/**
 * Stage 1: Fast offline neural translator (Google ML Kit Translate EN -> PT).
 * Uses ~50-80MB RAM and translates an entire comic page in < 200ms so the user
 * sees the mask immediately while Stage 2 (Mini-LLM Revisor) refines context.
 */
class FastOfflineTranslator {

    private var translator: Translator? = null

    private fun getOrCreateTranslator(): Translator {
        return translator ?: Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.PORTUGUESE)
                .build()
        ).also { translator = it }
    }

    suspend fun isModelDownloaded(): Boolean {
        val modelManager = RemoteModelManager.getInstance()
        val ptModel = TranslateRemoteModel.Builder(TranslateLanguage.PORTUGUESE).build()
        val enModel = TranslateRemoteModel.Builder(TranslateLanguage.ENGLISH).build()
        val ptReady = runCatching { modelManager.isModelDownloaded(ptModel).await() }.getOrDefault(false)
        val enReady = runCatching { modelManager.isModelDownloaded(enModel).await() }.getOrDefault(false)
        return ptReady && enReady
    }

    suspend fun ensureModelDownloaded(): Boolean {
        val conditions = DownloadConditions.Builder().build()
        return runCatching {
            getOrCreateTranslator().downloadModelIfNeeded(conditions).await()
            true
        }.getOrDefault(false)
    }

    suspend fun translate(textEn: String, glossary: List<GlossaryEntry>): String {
        if (textEn.isBlank()) return ""
        val (protectedInput, tokenMap) = protectGlossaryTerms(textEn, glossary)
        val rawTranslated = runCatching {
            getOrCreateTranslator().translate(protectedInput).await()
        }.getOrElse {
            textEn
        }
        return restoreGlossaryTerms(rawTranslated, tokenMap)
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
        translator?.close()
        translator = null
    }
}
