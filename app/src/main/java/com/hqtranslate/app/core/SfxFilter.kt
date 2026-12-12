package com.hqtranslate.app.core

/**
 * Ideia 4: Filtro de Onomatopeias (SFX)
 * Identifies short standalone comic sound effects ("BOOM!", "CRACK", "WHOOSH", "BAM", "KRAAK")
 * so they don't cover artwork with awkward rectangular masks when the filter is enabled.
 */
object SfxFilter {

    private val commonSfxTokens = setOf(
        "BOOM", "BAM", "BANG", "POW", "WHAM", "SMASH", "CRASH", "CRACK", "SNAP",
        "WHOOSH", "SWOOSH", "SWISH", "SLASH", "SHING", "CLANG", "CLANK", "THUD",
        "THUMP", "BUMP", "SPLASH", "SPLAT", "ZAP", "FZZT", "BZZT", "KABOOM",
        "ROAR", "GROWL", "HISS", "GASP", "GULP", "SIGH", "COUGH", "SNIFF",
        "CLICK", "CLACK", "TICK", "TOCK", "RING", "BEEP", "DING", "DONG",
        "RUMBLE", "SHAKE", "STOMP", "STEP", "TAP", "KNOCK", "CREAK", "SCREECH",
        "FLAP", "RUSTLE", "DRIP", "DROP", "POOF", "PUFF", "FWOOSH", "VROOM",
        "ZOOM", "ZIP", "WHIR", "HUM", "BUZZ", "CRUNCH", "CHOMP", "MUNCH",
        "SLAP", "SMACK", "PUNCH", "KICK", "WHACK", "BONK", "BOING", "PING",
        "SFX", "FX", "BLAM", "KRAK", "SKRRT", "SHAA", "FWIP", "THWIP"
    )

    private val repeatedLetterRegex = Regex("([A-Z])\\1{2,}")
    private val nonWordNoiseRegex = Regex("^[^A-Za-z0-9]+$")
    private val pureNumberRegex = Regex("^[0-9.,#:/-]+$")

    /**
     * Returns true if the detected text block is likely an onomatopoeia / visual sound effect
     * or non-translatable noise (like page numbers or stray punctuation).
     */
    fun isLikelySfx(rawText: String): Boolean {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return true
        if (nonWordNoiseRegex.matches(trimmed)) return true
        if (pureNumberRegex.matches(trimmed)) return true

        val cleaned = trimmed.replace(Regex("[!?.,~*\\-'\"]"), "").trim()
        if (cleaned.length <= 1) return true

        val words = cleaned.split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return true

        // Multi-sentence dialogue is almost never an SFX
        if (words.size > 3) return false

        val upperWords = words.map { it.uppercase() }

        // Direct match against known comic SFX dictionary (also catches stretched forms like "BOOOOOM")
        val allKnownSfx = upperWords.all { word ->
            val collapsed = collapseRepeatedLetters(word)
            word in commonSfxTokens || collapsed in commonSfxTokens
        }
        if (allKnownSfx) return true

        // Single short word with heavy character repetition and no normal vowels (e.g. "KRRRRK", "BZZZZT")
        if (words.size == 1) {
            val w = upperWords.first()
            val hasThreeRepeated = repeatedLetterRegex.containsMatchIn(w)
            val vowelCount = w.count { it in "AEIOUY" }
            if (hasThreeRepeated && vowelCount == 0) return true
            if (w.length <= 4 && vowelCount == 0 && w.all { it.isLetter() }) return true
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
