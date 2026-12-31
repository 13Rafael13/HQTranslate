package com.hqtranslate.app.translation

/**
 * Pure-Kotlin, zero-allocation-friendly Portuguese (PT-BR) orthographic normalizer
 * optimized for comic bubbles and SRT subtitle translation on 4 GB RAM devices.
 *
 * All Regex instances are compiled once in the singleton companion/object.
 * Covers:
 *  - Acordo Ortográfico da Língua Portuguesa (trema removal, open diphthongs, double vowels/verbs)
 *  - Common fused/misspelled expressions ("porisso" -> "por isso", "derepente" -> "de repente", etc.)
 *  - Punctuation spacing (no space before , . ! ? : ; and one space after when followed by a letter)
 *  - Ellipsis & repeated punctuation cleanup ("...." -> "...", "!!" -> "!", "!?" -> "?!")
 *  - Sentence-boundary capitalization (preserving decimals, times, and speaker dashes)
 */
object PortugueseOrthography {

    private val HORIZONTAL_WS = Regex("[ \\t]+")
    private val SPACE_BEFORE_PUNCT = Regex("""[ \t]+([,.;:!?…])""")
    private val MISSING_SPACE_AFTER_COMMA_SEMI = Regex("""([,;])([\p{L}])""")
    private val MISSING_SPACE_AFTER_END_PUNCT = Regex("""([!?])([\p{L}])|(?<!\.)(\.)([\p{Lu}])""")
    private val MISSING_SPACE_AFTER_COLON = Regex("""(:)([\p{L}])""")
    private val EXCESS_ELLIPSIS = Regex("""\.{4,}""")
    private val DOUBLE_DOT_END_OR_SPACE = Regex("""(?<!\.)\.\.(?!\.)(?=\s|$)""")
    private val REPEATED_EXCL = Regex("""!{2,}""")
    private val REPEATED_QUEST = Regex("""\?{2,}""")
    private val INVERTED_INTERROBANG = Regex("""!\?""")
    private val SENTENCE_CAP = Regex("""([.!?])\s+(\p{Ll})""")

    private val ORTHOGRAPHY_FIXES: List<Pair<Regex, String>> = listOf(
        // Acordo Ortográfico — open diphthongs (ei / oi in paroxytones)
        wordRegex("idéia") to "ideia",
        wordRegex("idéias") to "ideias",
        wordRegex("assembléia") to "assembleia",
        wordRegex("assembléias") to "assembleias",
        wordRegex("platéia") to "plateia",
        wordRegex("platéias") to "plateias",
        wordRegex("estréia") to "estreia",
        wordRegex("estréias") to "estreias",
        wordRegex("heróico") to "heroico",
        wordRegex("heróica") to "heroica",
        wordRegex("heróicos") to "heroicos",
        wordRegex("heróicas") to "heroicas",
        wordRegex("paranóico") to "paranoico",
        wordRegex("paranóica") to "paranoica",
        wordRegex("jibóia") to "jiboia",
        wordRegex("jóia") to "joia",
        wordRegex("jóias") to "joias",
        wordRegex("bóia") to "boia",
        wordRegex("apóio") to "apoio",
        // Acordo Ortográfico — double vowels & verbs (oo / ee)
        wordRegex("vôo") to "voo",
        wordRegex("vôos") to "voos",
        wordRegex("enjôo") to "enjoo",
        wordRegex("enjôos") to "enjoos",
        wordRegex("perdôo") to "perdoo",
        wordRegex("abençôo") to "abençoo",
        wordRegex("crêem") to "creem",
        wordRegex("lêem") to "leem",
        wordRegex("vêem") to "veem",
        wordRegex("dêem") to "deem",
        wordRegex("relêem") to "releem",
        wordRegex("prevêem") to "preveem",
        // Acordo Ortográfico — trema removal (ü -> u)
        wordRegex("tranqüilo") to "tranquilo",
        wordRegex("tranqüila") to "tranquila",
        wordRegex("tranqüilos") to "tranquilos",
        wordRegex("tranqüilas") to "tranquilas",
        wordRegex("freqüente") to "frequente",
        wordRegex("freqüentes") to "frequentes",
        wordRegex("conseqüência") to "consequência",
        wordRegex("conseqüências") to "consequências",
        wordRegex("cinqüenta") to "cinquenta",
        wordRegex("lingüiça") to "linguiça",
        wordRegex("seqüestro") to "sequestro",
        wordRegex("seqüência") to "sequência",
        wordRegex("pingüim") to "pinguim",
        wordRegex("agüentar") to "aguentar",
        wordRegex("eqüino") to "equino",
        wordRegex("bilíngüe") to "bilíngue",
        // Acordo Ortográfico — differential accents dropped
        wordRegex("pêlo") to "pelo",
        wordRegex("pólo") to "polo",
        wordRegex("pólos") to "polos",
        wordRegex("pêra") to "pera",
        // Common PT-BR fused/misspelled phrases in subtitles
        wordRegex("porisso") to "por isso",
        wordRegex("derepente") to "de repente",
        wordRegex("derrepente") to "de repente",
        wordRegex("comcerteza") to "com certeza",
        wordRegex("concerteza") to "com certeza",
        wordRegex("nadaver") to "nada a ver",
        wordRegex("porfavor") to "por favor",
        wordRegex("apartir") to "a partir",
        wordRegex("tbm") to "também",
        wordRegex("menas") to "menos",
        wordRegex("seje") to "seja",
        wordRegex("esteje") to "esteja",
        wordRegex("faze-lo") to "fazê-lo",
        wordRegex("dize-lo") to "dizê-lo",
        wordRegex("ve-lo") to "vê-lo",
        wordRegex("excessão") to "exceção",
        wordRegex("excessões") to "exceções",
        wordRegex("advinhar") to "adivinhar",
        wordRegex("previlégio") to "privilégio",
        wordRegex("beneficiente") to "beneficente",
        wordRegex("mendingo") to "mendigo",
        wordRegex("impecilho") to "empecilho",
        wordRegex("entretando") to "entretanto",
        wordRegex("voce") to "você",
        wordRegex("voces") to "vocês",
        wordRegex("nao") to "não",
        wordRegex("tambem") to "também",
        wordRegex("alguem") to "alguém",
        wordRegex("ninguem") to "ninguém",
        wordRegex("coracao") to "coração",
        wordRegex("atencao") to "atenção",
        wordRegex("possivel") to "possível",
        wordRegex("impossivel") to "impossível"
    )

    private fun wordRegex(word: String): Regex {
        return Regex("(?<![\\p{L}\\p{N}_])${Regex.escape(word)}(?![\\p{L}\\p{N}_])", RegexOption.IGNORE_CASE)
    }

    /**
     * Applies PT-BR orthography, punctuation spacing, and sentence capitalization to a single line
     * (caller should strip outer HTML tags like <i>...</i> and speaker dashes "- " beforehand).
     */
    fun normalizeLine(rawLine: String, originalLine: String = ""): String {
        if (rawLine.isBlank()) return ""
        var text = rawLine.trim().replace(HORIZONTAL_WS, " ")

        // 1) Normalize ellipsis and repeated punctuation
        text = EXCESS_ELLIPSIS.replace(text, "...")
        text = DOUBLE_DOT_END_OR_SPACE.replace(text, "...")
        text = INVERTED_INTERROBANG.replace(text, "?!")
        text = REPEATED_EXCL.replace(text, "!")
        text = REPEATED_QUEST.replace(text, "?")

        // 2) Fix punctuation spacing (skipping digits/lowercase domains so 12:30, 3.5, and URLs stay untouched)
        text = SPACE_BEFORE_PUNCT.replace(text, "$1")
        text = MISSING_SPACE_AFTER_COMMA_SEMI.replace(text, "$1 $2")
        text = MISSING_SPACE_AFTER_END_PUNCT.replace(text) { m ->
            if (m.groupValues[1].isNotEmpty()) "${m.groupValues[1]} ${m.groupValues[2]}"
            else "${m.groupValues[3]} ${m.groupValues[4]}"
        }
        text = MISSING_SPACE_AFTER_COLON.replace(text, "$1 $2")

        // 3) Apply PT-BR Acordo Ortográfico & common typo fixes while preserving word casing
        for ((pattern, replacement) in ORTHOGRAPHY_FIXES) {
            text = pattern.replace(text) { m -> matchCase(m.value, replacement) }
        }

        // 4) Capitalize letter right after sentence-ending . ! ?
        text = SENTENCE_CAP.replace(text) { m ->
            "${m.groupValues[1]} ${m.groupValues[2].uppercase()}"
        }

        // 5) Preserve emphatic punctuation from original line ("?!" / "...")
        val origTrim = originalLine.trim()
        if (origTrim.endsWith("?!") && !text.endsWith("?!")) {
            text = text.trimEnd('?', '!', '.') + "?!"
        } else if (origTrim.endsWith("...") && !text.endsWith("...")) {
            text = text.trimEnd('.') + "..."
        }

        // 6) Match initial capitalization when original line starts uppercase
        val firstOrigLetter = origTrim.firstOrNull { it.isLetter() }
        if (firstOrigLetter?.isUpperCase() == true) {
            val firstIdx = text.indexOfFirst { it.isLetter() }
            if (firstIdx == 0) {
                text = text.replaceFirstChar { it.uppercaseChar() }
            } else if (firstIdx > 0 && text.startsWith("...")) {
                val chars = text.toCharArray()
                chars[firstIdx] = chars[firstIdx].uppercaseChar()
                text = String(chars)
            }
        }

        return text.replace(HORIZONTAL_WS, " ").trim()
    }

    private fun matchCase(template: String, replacement: String): String {
        return when {
            template.length > 1 && template.all { !it.isLetter() || it.isUpperCase() } -> replacement.uppercase()
            template.firstOrNull()?.isUpperCase() == true -> replacement.replaceFirstChar { it.uppercaseChar() }
            else -> replacement
        }
    }
}
