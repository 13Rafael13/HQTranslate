package com.hqtranslate.app.core

/**
 * Repairs typical OCR errors from tiny comic lettering before translation:
 * - leading border noise such as "= AND THEN" or "| HEY" or ".SERIOUSLY"
 * - dropped apostrophes: "DON T" -> "DON'T", "YOU RE" -> "YOU'RE", "IT S" -> "IT'S"
 * - digits inside words: "QU1CKLY" -> "QUICKLY", "N0W" -> "NOW", "G0" -> "GO"
 * - "TIIAT" / "TIIE" -> "THAT" / "THE" (H read as II)
 * Real numbers (100%, 24, 3rd, 2x) are never touched because only tokens containing letters
 * on both sides of a digit, or short letter+0 tokens, are changed.
 */
object OcrTextRepair {

    private val LEADING_NOISE = Regex("^[\\s=|_~^*.,:;\\-]+(?=[A-Za-z])")
    private val TRAILING_NOISE = Regex("(?<=[A-Za-z!?.])[\\s=|_~^*]+$")
    private val APOSTROPHE = Regex(
        "\\b(DON|CAN|WON|ISN|AREN|WASN|WEREN|DIDN|DOESN|HAVEN|HASN|COULDN|WOULDN|SHOULDN|AIN)\\s+T\\b|" +
            "\\b(YOU|WE|THEY)\\s+(RE|VE|LL|D)\\b|" +
            "\\b(I)\\s+(M|VE|LL|D)\\b|" +
            "\\b(IT|THAT|WHAT|THERE|HE|SHE|LET|WHO|HERE)\\s+(S|LL|D)\\b",
        RegexOption.IGNORE_CASE
    )
    private val TOKEN = Regex("[A-Za-z0-9]+")

    fun repair(text: String): String {
        if (text.isBlank()) return text
        var t = text.replace(LEADING_NOISE, "").replace(TRAILING_NOISE, "")
        t = APOSTROPHE.replace(t) { m ->
            val raw = m.value
            val idx = raw.indexOfFirst { it.isWhitespace() }
            if (idx < 0) raw else raw.substring(0, idx) + "'" + raw.substring(idx).trimStart()
        }
        t = TOKEN.replace(t) { m -> fixToken(m.value) }
        return t
    }

    private fun fixToken(tok: String): String {
        val letters = tok.count { it.isLetter() }
        val digits = tok.count { it.isDigit() }
        var out = tok
        if (digits > 0 && letters >= 1 && letters >= digits) {
            // Keep ordinals and multipliers like 3rd, 21st, 2x, 4th, 10am
            if (Regex("^\\d+(st|nd|rd|th|x|am|pm|s|k|kg|km|m|cm)$", RegexOption.IGNORE_CASE).matches(tok)) return tok
            val upper = tok.uppercase() == tok
            val sb = StringBuilder(tok.length)
            for (i in tok.indices) {
                val c = tok[i]
                val prevLetter = i > 0 && tok[i - 1].isLetter()
                val nextLetter = i < tok.length - 1 && tok[i + 1].isLetter()
                if (c.isDigit() && (prevLetter || nextLetter)) {
                    val rep = when (c) {
                        '0' -> 'O'
                        '1' -> 'I'
                        '5' -> 'S'
                        '8' -> 'B'
                        else -> c
                    }
                    sb.append(if (upper) rep else rep.lowercaseChar())
                } else {
                    sb.append(c)
                }
            }
            out = sb.toString()
        }
        if (out.contains("II") && out.uppercase() == out) {
            out = when (out) {
                "TIIAT" -> "THAT"
                "TIIE" -> "THE"
                "TIIIS" -> "THIS"
                "TIIEY" -> "THEY"
                "TIIERE" -> "THERE"
                "WIIAT" -> "WHAT"
                "WIIO" -> "WHO"
                else -> out
            }
        }
        return out
    }
}
