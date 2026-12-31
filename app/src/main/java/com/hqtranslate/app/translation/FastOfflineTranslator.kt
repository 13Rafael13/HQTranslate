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
import java.util.Locale

data class TranslationOutcome(
    val text: String,
    val translatedOk: Boolean
)

/**
 * Stage 1: Fast offline neural translator (Google ML Kit Translate EN/ES/JA/KO -> PT).
 * Uses ~50-80MB RAM and translates an entire comic page in < 200ms so the user
 * sees the mask immediately while Stage 2 (Mini-LLM Revisor) refines context.
 * Also integrates Ideia 3 (persistent phrase cache) and Ideia 8 (multi-language ID).
 */
class FastOfflineTranslator {

    private val translators = HashMap<String, Translator>()

    @Volatile
    private var languageIdentifier: LanguageIdentifier? = null
    private val langIdLock = Any()

    private fun normalizeLangCode(code: String?): String {
        val clean = code?.trim()?.lowercase(Locale.ROOT)?.substringBefore('-') ?: "en"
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

    @Synchronized
    private fun getOrCreateTranslator(sourceLangCode: String = "en"): Translator {
        val lang = normalizeLangCode(sourceLangCode)
        return translators.getOrPut(lang) {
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

    private val downloadMutex = kotlinx.coroutines.sync.Mutex()

    suspend fun ensureModelDownloaded(sourceLangCode: String = "en"): Boolean {
        val code = normalizeLangCode(sourceLangCode)
        if (isModelDownloaded(code)) return true

        val conditions = DownloadConditions.Builder().build()
        return downloadMutex.lock().let {
            try {
                if (isModelDownloaded(code)) return@let true
                val downloaded = kotlinx.coroutines.withTimeoutOrNull(MODEL_DOWNLOAD_TIMEOUT_MS) {
                    runCatching {
                        val modelManager = RemoteModelManager.getInstance()
                        val ptModel = TranslateRemoteModel.Builder(TranslateLanguage.PORTUGUESE).build()
                        val srcModel = TranslateRemoteModel.Builder(toTranslateLanguage(code)).build()
                        if (!modelManager.isModelDownloaded(ptModel).await()) {
                            modelManager.download(ptModel, conditions).await()
                        }
                        if (!modelManager.isModelDownloaded(srcModel).await()) {
                            modelManager.download(srcModel, conditions).await()
                        }
                        true
                    }.getOrDefault(false)
                } ?: false
                downloaded
            } finally {
                downloadMutex.unlock()
            }
        }
    }

    /**
     * Downloads the core offline models (Portuguese target + EN, JA, KO sources by default)
     * in sequence so the app stays low-RAM and works without Wi-Fi once fetched.
     * Returns a map of language code -> ready status.
     */
    suspend fun ensureCoreModelsDownloaded(
        sourceLangCodes: List<String> = listOf("en", "ja", "ko")
    ): Map<String, Boolean> {
        val results = LinkedHashMap<String, Boolean>()
        for (raw in sourceLangCodes) {
            val code = normalizeLangCode(raw)
            val already = isModelDownloaded(code)
            results[code] = if (already) true else ensureModelDownloaded(code)
        }
        return results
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
        return when (identified.lowercase(Locale.ROOT).substringBefore('-')) {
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

    suspend fun translateWithStatus(
        text: String,
        glossary: List<GlossaryEntry>,
        sourceLangCode: String = "en",
        phraseCache: PhraseCacheRepository? = null,
        allowCacheWrite: Boolean = true,
        useDeepMultiPass: Boolean = false,
        previousEnContext: String? = null
    ): TranslationOutcome {
        if (text.isBlank()) return TranslationOutcome("", translatedOk = true)
        val lang = normalizeLangCode(sourceLangCode)

        // Protect glossary terms FIRST so newly added terms always override phrase cache
        // and keep exact casing during ALL CAPS normalization.
        val (protectedInput, tokenMap) = protectGlossaryTerms(text, glossary)
        val hasGlossaryMatch = tokenMap.isNotEmpty()

        // 0 ms natural PT-BR phrasebook & hard idioms dictionary hit for English
        if (lang == "en") {
            ComicIdiomsDictionary.lookupExactPhrase(protectedInput)?.let { exactPt ->
                val restoredExact = restoreGlossaryTerms(exactPt, tokenMap)
                return TranslationOutcome(text = restoredExact, translatedOk = true)
            }
        }

        // Ideia 3: 0 ms persistent phrase cache hit (only when no active glossary entry matches)
        if (!hasGlossaryMatch) {
            phraseCache?.get(lang, text)?.let { cached ->
                val cleanCached = if (lang == "en") {
                    ComicIdiomsDictionary.fixLiteralPortugueseMistakes(text, cached)
                } else {
                    cached
                }
                return TranslationOutcome(text = cleanCached, translatedOk = true)
            }
        }

        val normalizedInput = normalizeComicCaseForTranslation(protectedInput)
        val wordCount = countWords(protectedInput)
        val shouldRunDeep = lang == "en" && (useDeepMultiPass || wordCount <= 3)
        val translator = getOrCreateTranslator(lang)

        val (rawTranslated, succeeded) = if (shouldRunDeep) {
            deepTranslateWithConsensus(
                translator = translator,
                originalEn = protectedInput,
                normalizedInput = normalizedInput,
                previousEnContext = previousEnContext
            )
        } else {
            var ok = false
            val pass1 = runCatching {
                translator.translate(normalizedInput).await().also { ok = true }
            }.getOrElse { text }
            if (ok && lang == "en" && looksUntranslatedOrSuspicious(protectedInput, pass1)) {
                deepTranslateWithConsensus(
                    translator = translator,
                    originalEn = protectedInput,
                    normalizedInput = normalizedInput,
                    previousEnContext = previousEnContext,
                    initialPass1 = pass1
                )
            } else {
                val fixed = if (ok && lang == "en") {
                    ComicIdiomsDictionary.fixLiteralPortugueseMistakes(protectedInput, pass1)
                } else {
                    pass1
                }
                fixed to ok
            }
        }

        val restored = if (succeeded) {
            val withTerms = restoreGlossaryTerms(rawTranslated, tokenMap)
            if (lang == "en") {
                ComicIdiomsDictionary.fixLiteralPortugueseMistakes(text, withTerms)
            } else {
                withTerms
            }
        } else {
            text
        }

        // Only cache clean translations when permitted by PhraseCacheMode and no glossary overrode terms
        if (succeeded && allowCacheWrite && !hasGlossaryMatch && restored.isNotBlank()) {
            phraseCache?.put(lang, text, restored)
        }
        return TranslationOutcome(text = restored, translatedOk = succeeded)
    }

    suspend fun translate(
        text: String,
        glossary: List<GlossaryEntry>,
        sourceLangCode: String = "en",
        phraseCache: PhraseCacheRepository? = null,
        allowCacheWrite: Boolean = true,
        useDeepMultiPass: Boolean = false,
        previousEnContext: String? = null
    ): String {
        return translateWithStatus(
            text = text,
            glossary = glossary,
            sourceLangCode = sourceLangCode,
            phraseCache = phraseCache,
            allowCacheWrite = allowCacheWrite,
            useDeepMultiPass = useDeepMultiPass,
            previousEnContext = previousEnContext
        ).text
    }

    /**
     * Fast capped two-pass offline re-translation on the ML Kit model:
     *  - Pass 1: Normalized sentence
     *  - Pass 2: Context-augmented sentence (previous bubble or "She said: <norm>." framing),
     *    executed ONLY when Pass 1 looks untranslated/identical to English OR wordCount <= 3
     *    without an idiom dictionary/fix hit. Never runs a 3rd pass.
     */
    internal suspend fun deepTranslateWithConsensus(
        translator: Translator,
        originalEn: String,
        normalizedInput: String,
        previousEnContext: String? = null,
        initialPass1: String? = null
    ): Pair<String, Boolean> {
        val pass1Raw = if (initialPass1 != null) {
            initialPass1
        } else {
            runCatching { translator.translate(normalizedInput).await() }.getOrElse {
                return originalEn to false
            }
        }
        val pass1Fixed = ComicIdiomsDictionary.fixLiteralPortugueseMistakes(originalEn, pass1Raw)
        val candidates = mutableListOf<String>()
        if (pass1Fixed.isNotBlank()) {
            candidates.add(pass1Fixed)
        }

        val pass1Suspicious = looksUntranslatedOrSuspicious(originalEn, pass1Fixed)
        val wordCount = countWords(originalEn)
        val hadIdiomHit = pass1Fixed != pass1Raw ||
            ComicIdiomsDictionary.lookupExactPhrase(originalEn) != null
        val needsPass2 = pass1Suspicious || (wordCount <= 3 && !hadIdiomHit)

        if (needsPass2) {
            // Pass 2 (hard cap: at most 2 ML Kit Translate calls): Context-augmented translation
            val pass2Raw = runCatching {
                if (!previousEnContext.isNullOrBlank()) {
                    val prevNorm = normalizeComicCaseForTranslation(previousEnContext.trim())
                    val combined = translator.translate("$prevNorm\n$normalizedInput").await()
                    val lines = combined.lines().map { it.trim() }.filter { it.isNotBlank() }
                    if (lines.size >= 2) lines.last() else null
                } else {
                    val origHadPeriod = normalizedInput.trimEnd().endsWith(".")
                    val framedInput = buildString {
                        append("She said: ")
                        append(normalizedInput.trim())
                        val lastCh = normalizedInput.trim().lastOrNull()
                        if (lastCh != '.' && lastCh != '!' && lastCh != '?') {
                            append('.')
                        }
                    }
                    val framedPt = translator.translate(framedInput).await()
                    stripFramingPrefix(framedPt, stripTrailingPeriod = !origHadPeriod)
                }
            }.getOrNull()

            val pass2Fixed = pass2Raw
                ?.takeIf { it.isNotBlank() }
                ?.let { ComicIdiomsDictionary.fixLiteralPortugueseMistakes(originalEn, it) }
            if (!pass2Fixed.isNullOrBlank()) {
                candidates.add(pass2Fixed)
            }
        }

        val best = selectBestTranslationCandidate(originalEn, candidates)
        return best to true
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
            val term = entry.originalTerm
            val hasNonAscii = term.any { it.code >= 128 }
            val pattern = if (hasNonAscii) {
                Regex.escape(term)
            } else {
                "\\b${Regex.escape(term)}\\b"
            }
            val regex = Regex(pattern, RegexOption.IGNORE_CASE)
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
            val idx = PLACEHOLDER_INDEX_REGEX.matchEntire(placeholder)?.groupValues?.get(1)
            result = if (idx != null) {
                val tolerantRegex = Regex("HQ\\s*TERM\\s*${idx}\\s*X", RegexOption.IGNORE_CASE)
                tolerantRegex.replace(result, Regex.escapeReplacement(target))
            } else {
                result.replace(placeholder, target, ignoreCase = true)
            }
        }
        return result
    }

    @Synchronized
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

    companion object {
        private const val MODEL_DOWNLOAD_TIMEOUT_MS = 45_000L
        private val PLACEHOLDER_REGEX = Regex("HQTERM\\d+X")
        private val PLACEHOLDER_INDEX_REGEX = Regex("HQTERM(\\d+)X", RegexOption.IGNORE_CASE)
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val NON_WORD_REGEX = Regex("[^\\p{L}\\p{N}'\\s]")
        private val ENGLISH_PRONOUN_I_REGEX = Regex(
            "(?<![\\p{L}\\p{N}_'’])i(?:(?=['’](?:m|ve|ll|d)(?![\\p{L}\\p{N}_]))|(?![\\p{L}\\p{N}_'’]))"
        )
        private val FRAMING_PREFIX_REGEX = Regex(
            "^(?:ela|ele)\\s+(?:disse|falou)\\s*:?\\s*|^(?:disse|falou)\\s+(?:ela|ele)\\s*:?\\s*|^she\\s+said\\s*:?\\s*",
            RegexOption.IGNORE_CASE
        )

        private val ENGLISH_ONLY_MARKERS: Set<String> = setOf(
            "the", "that", "was", "were", "and", "then", "with", "you", "your", "are", "not",
            "have", "this", "what", "from", "they", "would", "could", "should", "going",
            "right", "now", "don't", "you're", "it's", "i'm", "can't", "won't", "aren't",
            "seriously", "quickly", "careful", "goodbye", "working", "tired", "bath"
        )

        private val PORTUGUESE_NATURAL_WORDS: Set<String> = setOf(
            "não", "você", "que", "com", "para", "pra", "uma", "isso", "aquilo", "então",
            "agora", "rápido", "vai", "tá", "tô", "foi", "sério", "cuidado", "como", "por",
            "dos", "das", "nos", "nas", "pelo", "pela", "mais", "muito", "bem", "aqui",
            "ali", "já", "só", "até", "mas", "nem", "sem", "tudo", "nada", "quando", "onde",
            "porque", "quem", "qual", "estou", "está", "estão", "fazer", "falar", "dizer",
            "saber", "poder", "deixa", "espera", "calma", "tempo", "moleza", "sorte",
            "tchau", "banho", "carros", "precisa", "clube", "cansado", "trabalhando"
        )

        private const val PT_DIACRITICS = "áàâãéêíóôõúçÁÀÂÃÉÊÍÓÔÕÚÇ"

        private fun countWords(text: String): Int {
            return text.trim().split(WHITESPACE_REGEX).count { it.isNotBlank() }
        }

        private fun normalizeForConsensus(text: String): String {
            return NON_WORD_REGEX.replace(
                text.replace('’', '\'').replace('‘', '\'').lowercase(Locale.ROOT),
                " "
            )
                .replace(WHITESPACE_REGEX, " ")
                .trim()
        }

        internal fun stripFramingPrefix(translatedPt: String, stripTrailingPeriod: Boolean): String {
            var cleaned = FRAMING_PREFIX_REGEX.replace(translatedPt.trim(), "").trim()
            if ((cleaned.startsWith('"') && cleaned.endsWith('"')) ||
                (cleaned.startsWith('“') && cleaned.endsWith('”')) ||
                (cleaned.startsWith('«') && cleaned.endsWith('»'))
            ) {
                if (cleaned.length >= 2) {
                    cleaned = cleaned.substring(1, cleaned.length - 1).trim()
                }
            }
            if (stripTrailingPeriod && cleaned.endsWith(".") && !cleaned.endsWith("...")) {
                cleaned = cleaned.dropLast(1).trimEnd()
            }
            return cleaned
        }

        internal fun looksUntranslatedOrSuspicious(originalEn: String, candidatePt: String): Boolean {
            val normOrig = normalizeForConsensus(originalEn)
            val normCand = normalizeForConsensus(candidatePt)
            if (normCand.isEmpty()) return true
            if (normOrig.length >= 2 && normCand == normOrig) return true
            val candTokens = normCand.split(" ").filter { it.isNotBlank() }
            val englishHits = candTokens.count { it in ENGLISH_ONLY_MARKERS }
            if (candTokens.isNotEmpty() && englishHits * 2 >= candTokens.size) return true
            if (normOrig.length >= 6 && normCand.length < normOrig.length * 0.35f) return true
            return false
        }

        /**
         * Pure JVM-testable selector that ranks multi-pass offline translation candidates,
         * rejecting untranslated English fallbacks or garbled fragments and preferring
         * natural Brazilian Portuguese consensus translations.
         */
        internal fun selectBestTranslationCandidate(
            originalEn: String,
            candidates: List<String>
        ): String {
            val cleaned = candidates
                .map { ComicIdiomsDictionary.fixLiteralPortugueseMistakes(originalEn, it.trim()) }
                .filter { it.isNotBlank() }
            if (cleaned.isEmpty()) return originalEn
            if (cleaned.size == 1) return cleaned.first()

            val normOrig = normalizeForConsensus(originalEn)
            val origHasLetters = normOrig.count { it.isLetter() } >= 2
            val origEndsQ = originalEn.trim().endsWith("?")
            val origEndsEx = originalEn.trim().endsWith("!")

            // Count consensus votes per normalized candidate
            val votes = HashMap<String, Int>()
            for (cand in cleaned) {
                val key = normalizeForConsensus(cand)
                votes[key] = (votes[key] ?: 0) + 1
            }

            var bestCandidate = cleaned.first()
            var bestScore = Int.MIN_VALUE

            cleaned.forEachIndexed { idx, cand ->
                val normCand = normalizeForConsensus(cand)
                var score = 0

                val isUntranslatedExact = origHasLetters && normCand == normOrig
                if (isUntranslatedExact) {
                    score -= 100
                }

                if (FRAMING_PREFIX_REGEX.containsMatchIn(cand)) {
                    score -= 60
                }

                val candTokens = normCand.split(" ").filter { it.isNotBlank() }
                val englishHits = candTokens.count { it in ENGLISH_ONLY_MARKERS }
                if (englishHits >= 2) {
                    score -= 50
                } else if (englishHits == 1 && candTokens.size <= 3) {
                    score -= 25
                }

                // Length sanity check against truncated/garbled or hallucinated outputs
                if (normOrig.length >= 6 && normCand.length < (normOrig.length * 0.35f).toInt()) {
                    score -= 35
                } else if (normCand.length > (normOrig.length * 2.8f).toInt() + 15) {
                    score -= 30
                }

                // Consensus bonus (only for genuine non-untranslated candidates)
                val voteCount = votes[normCand] ?: 1
                if (!isUntranslatedExact && englishHits == 0 && voteCount > 1) {
                    score += (voteCount - 1) * 35
                }

                // Natural Brazilian Portuguese signals
                val ptWordHits = candTokens.count { it in PORTUGUESE_NATURAL_WORDS }
                if (ptWordHits > 0) {
                    score += 18 + (ptWordHits - 1).coerceAtMost(3) * 4
                }
                if (cand.any { it in PT_DIACRITICS }) {
                    score += 8
                }

                // Punctuation mood alignment
                if (origEndsQ && cand.endsWith("?")) score += 8
                if (origEndsEx && cand.endsWith("!")) score += 8

                // Mild preference for earlier pass on exact ties
                score += (cleaned.size - idx)

                if (score > bestScore) {
                    bestScore = score
                    bestCandidate = cand
                }
            }

            return bestCandidate
        }

        /**
         * Normalizes classic ALL CAPS comic-book lettering into natural sentence case
         * before ML Kit translation while preserving standalone "I", English I-contractions,
         * and glossary placeholder tokens (HQTERM<idx>X).
         */
        internal fun normalizeComicCaseForTranslation(text: String): String {
            if (text.isBlank()) return text

            val withoutPlaceholders = PLACEHOLDER_REGEX.replace(text, "")
            var latinLetters = 0
            var uppercaseLatin = 0
            for (ch in withoutPlaceholders) {
                if (ch.isLetter() && Character.UnicodeScript.of(ch.code) == Character.UnicodeScript.LATIN) {
                    latinLetters++
                    if (ch.isUpperCase()) {
                        uppercaseLatin++
                    }
                }
            }
            if (latinLetters < 4 || uppercaseLatin * 4 < latinLetters * 3) {
                return text
            }

            // Single pass: preserve placeholder spans verbatim while converting other text to sentence case
            val placeholderSpans = PLACEHOLDER_REGEX.findAll(text).map { it.range }.toList()
            val sentenceCased = StringBuilder(text.length)
            var capitalizeNext = true
            var spanIdx = 0
            var i = 0
            while (i < text.length) {
                if (spanIdx < placeholderSpans.size && i == placeholderSpans[spanIdx].first) {
                    val span = placeholderSpans[spanIdx]
                    sentenceCased.append(text, span.first, span.last + 1)
                    capitalizeNext = false
                    i = span.last + 1
                    spanIdx++
                    continue
                }
                val ch = text[i]
                if (capitalizeNext && ch.isLetter()) {
                    sentenceCased.append(ch.uppercaseChar())
                    capitalizeNext = false
                } else if (ch.isLetter()) {
                    sentenceCased.append(ch.lowercaseChar())
                } else {
                    sentenceCased.append(ch)
                    if (ch == '.' || ch == '!' || ch == '?' || ch == '\n') {
                        capitalizeNext = true
                    }
                }
                i++
            }

            return ENGLISH_PRONOUN_I_REGEX.replace(sentenceCased.toString(), "I")
        }
    }
}
