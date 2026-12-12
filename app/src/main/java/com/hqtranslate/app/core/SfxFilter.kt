package com.hqtranslate.app.core

/**
 * Ideia 4: Filtro de Onomatopeias (SFX)
 * Identifies short standalone comic sound effects ("BOOM!", "CRACK", "WHOOSH", "¡BAM!", "ゴゴゴ", "쾅!")
 * so they don't cover artwork with awkward rectangular masks when the filter is enabled.
 */
object SfxFilter {

    private val commonSfxTokens = setOf(
        // English SFX
        "BOOM", "BAM", "BANG", "POW", "WHAM", "SMASH", "CRASH", "CRACK", "SNAP",
        "WHOOSH", "SWOOSH", "SWISH", "SLASH", "SHING", "CLANG", "CLANK", "THUD",
        "THUMP", "BUMP", "SPLASH", "SPLAT", "ZAP", "FZZT", "BZZT", "KABOOM",
        "ROAR", "GROWL", "HISS", "GASP", "GULP", "SIGH", "COUGH", "SNIFF",
        "CLICK", "CLACK", "TICK", "TOCK", "BEEP", "DING", "DONG",
        "RUMBLE", "STOMP", "KNOCK", "CREAK", "SCREECH",
        "FLAP", "RUSTLE", "DRIP", "POOF", "PUFF", "FWOOSH", "VROOM",
        "ZOOM", "ZIP", "WHIR", "HUM", "BUZZ", "CRUNCH", "CHOMP", "MUNCH",
        "SLAP", "SMACK", "WHACK", "BONK", "BOING", "PING",
        "SFX", "FX", "BLAM", "KRAK", "SKRRT", "SHAA", "FWIP", "THWIP",
        // Spanish comic SFX
        "PUM", "BUM", "ZAS", "PLAF", "PAF", "CRAC", "CHAS", "PLASH", "CATAPUM",
        "CLONK", "ZUM", "FLOP", "PLOP", "GLUP", "UF", "PUF"
    )

    private val cjkKoreanSfxTokens = setOf(
        // Common Japanese manga standalone SFX
        "ドン", "ドーン", "ドドド", "ドドドド", "ゴゴゴ", "ゴゴゴゴ",
        "バン", "バーン", "バキ", "ボキ", "ザッ", "サッ", "シュッ", "パッ",
        "ガシャン", "ドカン", "ドキ", "ドキドキ", "シーン", "ギロッ", "ニヤッ",
        "ピカッ", "ビクッ", "ガタッ", "バタン", "ズドン", "ドサッ", "シャキーン",
        // Common Korean manhwa standalone SFX
        "쾅", "쿵", "탁", "퍽", "짝", "콱", "휙", "쓱", "슥", "뚝", "딱",
        "쏴아", "우르릉", "두근", "두근두근", "털썩", "와장창", "번쩍", "반짝",
        "부스럭", "찌릿", "스윽", "쿠구궁", "화르륵", "철컥", "찰칵", "덜컹", "쩌억"
    )

    private val repeatedLatinLetterRegex = Regex("([A-Z])\\1{2,}")
    private val repeatedAnyCharRegex = Regex("^(.)\\1{2,}$")
    private val nonWordNoiseRegex = Regex("^[^\\p{L}\\p{N}]+$")
    private val pureNumberRegex = Regex("^[0-9.,#:/-]+$")
    private val stripPunctuationRegex = Regex("[!?¡¿.,~*\\-'\"！？。、・…「」『』【】（）()〜～]")
    private val latinLettersAndAccentsRegex = Regex("^[A-ZÁÉÍÓÚÜÑÀÈÌÒÙÂÊÎÔÛÃÕÇ]+$")
    private val whitespaceRegex = Regex("\\s+")
    private const val LATIN_VOWELS = "AEIOUYÁÉÍÓÚÜÀÈÌÒÙÂÊÎÔÛÃÕ"

    /**
     * Returns true if the detected text block is likely an onomatopoeia / visual sound effect
     * or non-translatable noise (like page numbers or stray punctuation).
     * Single-character CJK/Hangul utterances (such as "何？", "誰？", "왜?", "뭐?", "응!") are
     * preserved unless explicitly listed in cjkKoreanSfxTokens.
     */
    fun isLikelySfx(rawText: String): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return true
        if (nonWordNoiseRegex.matches(trimmed)) return true
        if (pureNumberRegex.matches(trimmed)) return true

        val cleaned = trimmed.replace(stripPunctuationRegex, "").trim()
        if (cleaned.isEmpty()) return true
        if (cleaned.codePointCount(0, cleaned.length) <= 1 && !containsCjkOrHangul(cleaned)) {
            return true
        }

        val words = cleaned.split(whitespaceRegex).filter { it.isNotBlank() }
        if (words.isEmpty()) return true

        // Multi-sentence dialogue is almost never an SFX
        if (words.size > 3) return false

        // Direct match for Japanese / Korean standalone SFX or single-character repetition (e.g. "ゴゴゴ", "ㅋㅋㅋ")
        if (words.all { it in cjkKoreanSfxTokens || repeatedAnyCharRegex.matches(it) }) {
            return true
        }

        val upperWords = words.map { it.uppercase() }

        // Direct match against known Latin comic SFX dictionary (also catches stretched forms like "BOOOOOM", "¡BAM!")
        val allKnownSfx = upperWords.all { word ->
            val collapsed = collapseRepeatedLetters(word)
            word in commonSfxTokens || collapsed in commonSfxTokens
        }
        if (allKnownSfx) return true

        // Single short Latin word with heavy character repetition and no normal vowels (e.g. "KRRRRK", "BZZZZT")
        if (words.size == 1) {
            val w = upperWords.first()
            if (latinLettersAndAccentsRegex.matches(w)) {
                val hasThreeRepeated = repeatedLatinLetterRegex.containsMatchIn(w)
                val vowelCount = w.count { it in LATIN_VOWELS }
                if (hasThreeRepeated && vowelCount == 0) return true
                if (w.length <= 4 && vowelCount == 0) return true
            }
        }

        return false
    }

    private fun containsCjkOrHangul(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val script = Character.UnicodeScript.of(cp)
            if (script == Character.UnicodeScript.HAN ||
                script == Character.UnicodeScript.HIRAGANA ||
                script == Character.UnicodeScript.KATAKANA ||
                script == Character.UnicodeScript.HANGUL
            ) {
                return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    private fun collapseRepeatedLetters(word: String): String {
        if (word.length <= 2) return word
        val sb = StringBuilder(word.length)
        var prev = '\u0000'
        var count = 0
        for (ch in word) {
            if (ch == prev) {
                count++
                if (count <= 2) sb.append(ch)
            } else {
                prev = ch
                count = 1
                sb.append(ch)
            }
        }
        return sb.toString()
    }
}
