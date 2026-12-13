package com.hqtranslate.app.translation

import java.util.Locale

/**
 * Compact (< 30 KB), 0 ms in-memory phrasebook & literal-mistranslation fixer for
 * English comic/manga dialogue -> natural Brazilian Portuguese (PT-BR).
 *
 * Layer 1: Exact/normalized lookup of 270+ everyday expressions, hard idioms, slang & comic phrases.
 * Layer 2: Precompiled static regex rules correcting common ML Kit literal blunders.
 */
object ComicIdiomsDictionary {

    private val WHITESPACE_REGEX = Regex("\\s+")
    private val SPACE_BEFORE_COMMA_REGEX = Regex("\\s+,")
    private val COMMA_MISSING_SPACE_REGEX = Regex(",(?=\\S)")
    private val PLACEHOLDER_REGEX = Regex("^HQTERM\\d+X$", RegexOption.IGNORE_CASE)
    private val LEADING_STRAY_DOT_REGEX = Regex("^\\.(?!\\.)\\s*(?=[\\p{L}])")
    private val TRAILING_VOCATIVE_REGEX = Regex("^(.+?)([,?!])\\s+([\\p{L}][\\p{L}\\p{N}_'-]{1,20})$")
    private val LEADING_VOCATIVE_REGEX = Regex("^([\\p{L}][\\p{L}\\p{N}_'-]{1,20}),\\s+(.+)$")

    private val NON_VOCATIVE_NAME_WORDS: Set<String> = setOf(
        "too", "now", "then", "please", "okay", "ok", "right", "man", "bro", "dude",
        "sir", "here", "there", "no", "yes", "well", "though", "yet", "still", "already",
        "again", "either", "maybe", "really", "actually", "honestly", "seriously", "anyway",
        "however", "instead", "more", "less", "all", "one", "two", "three", "out", "up",
        "down", "back", "away", "off", "over", "under", "home", "today", "tonight",
        "tomorrow", "yesterday", "always", "never", "ever", "fast", "quick", "quickly",
        "slow", "slowly", "soon", "later", "early", "late", "not", "very", "much",
        "so", "just", "only", "even", "also", "like", "what", "who", "why", "how",
        "where", "when", "it", "this", "that", "these", "those", "him", "her", "them",
        "us", "me", "you", "we", "they", "he", "she", "fine", "good", "bad", "great",
        "nice", "cool", "sure", "true", "false", "wrong", "wait", "stop", "go", "come",
        "look", "see", "listen", "careful", "sorry", "thanks", "hey", "hi", "hello",
        "bye", "goodbye", "huh", "eh", "oh", "ah", "uh", "um", "hmm", "wow", "whoa"
    )

    private val EXACT_PHRASES: Map<String, String> = mapOf(
        // Everyday & manga photo phrases
        "how are you" to "Como você vai?",
        "how are you doing" to "Como você tá?",
        "how's it going" to "Como vão as coisas?",
        "i'm working right now" to "Tô trabalhando agora",
        "im working right now" to "Tô trabalhando agora",
        "i am working right now" to "Tô trabalhando agora",
        "seriously, you don't have to do that" to "Sério, você não precisa fazer isso",
        "you don't have to do that" to "Você não precisa fazer isso",
        "you don't need to do that" to "Você não precisa fazer isso",
        "aren't you going to say goodbye" to "Você não vai dar tchau?",
        "be careful of cars, okay" to "Toma cuidado com os carros, tá?",
        "be careful of cars" to "Toma cuidado com os carros",
        "go take a bath" to "Vai tomar banho",
        "go take a shower" to "Vai tomar banho",
        "quickly now" to "Rápido agora",
        "that was" to "Aquilo foi",
        "and then" to "E então",
        "you're tired from club activities, right" to "Você tá cansado das atividades do clube, né?",

        // Hard English idioms & slang
        "break a leg" to "Boa sorte",
        "piece of cake" to "Moleza",
        "it's a piece of cake" to "É moleza",
        "a piece of cake" to "Moleza",
        "give me a break" to "Me dá um tempo",
        "are you kidding me" to "Tá brincando comigo?",
        "you've got to be kidding me" to "Só pode estar brincando comigo",
        "you gotta be kidding me" to "Só pode estar brincando comigo",
        "are you serious" to "Tá falando sério?",
        "are you for real" to "Tá falando sério?",
        "no way" to "Nem pensar",
        "cut it out" to "Para com isso",
        "never mind" to "Deixa pra lá",
        "nevermind" to "Deixa pra lá",
        "my bad" to "Foi mal",
        "i'm beat" to "Tô exausto",
        "once in a blue moon" to "De vez em nunca",
        "under the weather" to "Meio mal",
        "i'm feeling under the weather" to "Tô me sentindo meio mal",
        "bite the bullet" to "Encarar de vez",
        "hit the sack" to "Ir dormir",
        "hit the hay" to "Ir dormir",
        "spill the beans" to "Abrir o bico",
        "it's up to you" to "Você que sabe",
        "up to you" to "Você que sabe",
        "long time no see" to "Quanto tempo",
        "hang in there" to "Aguenta firme",
        "so far so good" to "Até agora tudo bem",
        "so far, so good" to "Até agora tudo bem",
        "on the same page" to "Na mesma sintonia",
        "out of the blue" to "Do nada",
        "pull yourself together" to "Se recompõe",
        "beats me" to "Sei lá",
        "fair enough" to "Faz sentido",
        "go figure" to "Vai entender",
        "take it easy" to "Vai com calma",
        "what's up" to "E aí?",
        "for real" to "Sério mesmo?",
        "get out of here" to "Sai daqui",
        "watch out" to "Cuidado!",
        "look out" to "Cuidado!",
        "hold on" to "Espera aí",
        "hang on" to "Espera aí",
        "wait a second" to "Espera um segundo",
        "wait a minute" to "Espera um minuto",
        "just a second" to "Só um segundo",
        "just a moment" to "Só um momento",
        "shut up" to "Cala a boca",
        "forget it" to "Esquece",
        "i don't care" to "Tô nem aí",
        "who cares" to "Quem liga?",
        "of course" to "Claro",
        "of course not" to "Claro que não",
        "you bet" to "Pode apostar",
        "not at all" to "De jeito nenhum",
        "by the way" to "Aliás",
        "in the meantime" to "Enquanto isso",
        "after all" to "Afinal",
        "even so" to "Mesmo assim",
        "just in case" to "Só por garantia",
        "no wonder" to "Não é à toa",
        "at last" to "Finalmente",
        "right away" to "Agora mesmo",
        "all of a sudden" to "De repente",
        "make up your mind" to "Se decide",
        "keep an eye on" to "Fica de olho",
        "knock it off" to "Para com isso",
        "step aside" to "Sai da frente",
        "get out of my way" to "Sai da minha frente",
        "out of my way" to "Sai da frente",
        "here we go" to "Lá vamos nós",
        "here we go again" to "Lá vamos nós de novo",
        "that's it" to "É isso",
        "got it" to "Entendi",
        "i got it" to "Entendi",
        "gotcha" to "Entendi",
        "i see" to "Entendi",
        "let's go" to "Vamos lá",
        "come on" to "Vamos lá",
        "leave it to me" to "Deixa comigo",
        "don't worry about it" to "Relaxa",
        "don't worry" to "Não se preocupa",
        "no worries" to "Sem problemas",
        "that was close" to "Essa foi por pouco",
        "close call" to "Essa foi por pouco",
        "seriously" to "Sério",
        "call it a day" to "Encerrar por hoje",
        "get a grip" to "Se controla",
        "get over it" to "Supera isso",
        "mind your own business" to "Cuida da sua vida",
        "none of your business" to "Não é da sua conta",
        "speak of the devil" to "Falando no diabo",
        "better late than never" to "Antes tarde do que nunca",
        "easier said than done" to "Falar é fácil",
        "no big deal" to "Nada demais",
        "big deal" to "Grande coisa",
        "what a pain" to "Que saco",
        "what a drag" to "Que saco",
        "what a shame" to "Que pena",
        "what a mess" to "Que bagunça",
        "what a relief" to "Que alívio",
        "what a waste" to "Que desperdício",
        "what a surprise" to "Que surpresa",
        "what on earth" to "O que diabos",
        "what the heck" to "Que droga",
        "what the hell" to "Que diabos",
        "no offense" to "Sem ofensa",
        "take my word for it" to "Pode acreditar em mim",
        "mark my words" to "Escreve o que eu digo",
        "for goodness sake" to "Pelo amor de Deus",
        "for god's sake" to "Pelo amor de Deus",
        "thank goodness" to "Ainda bem",
        "thank god" to "Graças a Deus",
        "good grief" to "Meu Deus",
        "oh my god" to "Meu Deus",
        "oh boy" to "Nossa",
        "oh man" to "Poxa",
        "oh well" to "Fazer o quê",
        "oh really" to "Sério mesmo?",
        "you don't say" to "Não me diga",
        "tell me about it" to "Nem me fale",
        "i'm broke" to "Tô liso",
        "i'm starving" to "Tô morrendo de fome",
        "i'm exhausted" to "Tô exausto",
        "i'm freaked out" to "Tô surtando",
        "calm down" to "Se acalma",
        "chill out" to "Relaxa",
        "cheer up" to "Anima aí",
        "wake up" to "Acorda",
        "hurry up" to "Anda logo",
        "slow down" to "Devagar",
        "back off" to "Recua",
        "stand back" to "Para trás",
        "keep going" to "Continua",
        "go ahead" to "Vai em frente",
        "go away" to "Vai embora",
        "beat it" to "Cai fora",
        "get lost" to "Some daqui",
        "bring it on" to "Pode vir",
        "don't push it" to "Não abusa",
        "don't push your luck" to "Não abusa da sorte",
        "don't mention it" to "Por nada",
        "you're welcome" to "De nada",
        "no problem" to "Sem problemas",
        "i don't think so" to "Acho que não",
        "i guess so" to "Acho que sim",
        "i hope so" to "Espero que sim",
        "i doubt it" to "Duvido muito",
        "i have no idea" to "Não faço ideia",
        "i don't know" to "Não sei",
        "dunno" to "Sei lá",
        "i know, right" to "Né?",
        "i told you so" to "Eu avisei",
        "i knew it" to "Eu sabia",
        "i mean it" to "Tô falando sério",
        "i'm serious" to "Tô falando sério",
        "i'm sorry" to "Desculpa",
        "excuse me" to "Com licença",
        "good luck" to "Boa sorte",
        "well done" to "Muito bem",
        "nice try" to "Boa tentativa",
        "way to go" to "Mandou bem",
        "sounds good" to "Parece ótimo",
        "makes sense" to "Faz sentido",
        "it doesn't matter" to "Não importa",
        "as if" to "Até parece",
        "yeah right" to "Sei, tá bom",
        "as usual" to "Como sempre",
        "at least" to "Pelo menos",
        "for now" to "Por enquanto",
        "for good" to "De vez",
        "for sure" to "Com certeza",
        "in fact" to "Na verdade",
        "in short" to "Resumindo",
        "just in time" to "Bem na hora",
        "about time" to "Já era hora",
        "time's up" to "Acabou o tempo",
        "never again" to "Nunca mais",
        "not yet" to "Ainda não",
        "not really" to "Na verdade não",
        "not a chance" to "Sem chance",
        "no doubt" to "Sem dúvida",
        "no kidding" to "Sério mesmo?",
        "no hard feelings" to "Sem ressentimentos",
        "so what" to "E daí?",
        "or else" to "Senão",
        "what now" to "E agora?",
        "why not" to "Por que não?",
        "how come" to "Como assim?",
        "what do you mean" to "Como assim?",
        "what's wrong" to "O que houve?",
        "what's the matter" to "Qual é o problema?",
        "what happened" to "O que aconteceu?",
        "what's going on" to "O que tá acontecendo?",
        "what are you doing" to "O que tá fazendo?",
        "what are you talking about" to "Do que tá falando?",
        "are you okay" to "Você tá bem?",
        "are you sure" to "Tem certeza?",
        "are you ready" to "Tá pronto?",
        "i'm ready" to "Tô pronto",
        "i'm fine" to "Tô bem",
        "i'm good" to "Tô de boa",
        "i'm home" to "Cheguei",
        "i'm back" to "Voltei",
        "welcome back" to "Bem-vindo de volta",
        "see you later" to "Até mais",
        "see you tomorrow" to "Até amanhã",
        "take care" to "Se cuida",
        "be careful" to "Toma cuidado",
        "watch your step" to "Cuidado onde pisa",
        "good morning" to "Bom dia",
        "good night" to "Boa noite",
        "nice to meet you" to "Prazer em conhecer",
        "same here" to "Digo o mesmo",
        "me too" to "Eu também",
        "me neither" to "Nem eu",
        "believe it or not" to "Acredite ou não",
        "trust me" to "Confia em mim",
        "wait for me" to "Me espera",
        "let me go" to "Me solta",
        "hands off" to "Tira a mão",
        "stay away" to "Fica longe",
        "don't move" to "Não se mexe",
        "right now" to "Agora mesmo",
        "my turn" to "Minha vez",
        "your turn" to "Sua vez",
        "not my fault" to "Não é culpa minha",
        "it's not fair" to "Não é justo",
        "that's enough" to "Já chega",
        "i've had enough" to "Já deu",
        "it's over" to "Acabou",
        "don't give up" to "Não desiste",
        "never give up" to "Nunca desista",
        "i give up" to "Eu desisto",
        "do your best" to "Dê o seu melhor",
        "keep it up" to "Continua assim",
        "stop it" to "Para com isso",
        "stop right there" to "Para aí mesmo",
        "check this out" to "Olha só isso",
        "listen to me" to "Me escuta",
        "hear me out" to "Me ouve primeiro",
        "pay attention" to "Presta atenção",
        "i can't believe it" to "Não acredito",
        "thanks a lot" to "Valeu mesmo",
        "i owe you one" to "Tô te devendo uma",
        "what's the catch" to "Qual é a pegadinha?",
        "the bottom line" to "No fim das contas",
        "in the end" to "No fim das contas",
        "on the other hand" to "Por outro lado",
        "from now on" to "De agora em diante",
        "sooner or later" to "Mais cedo ou mais tarde",
        "now or never" to "Agora ou nunca",
        "little by little" to "Pouco a pouco",
        "more or less" to "Mais ou menos",
        "on purpose" to "De propósito",
        "by mistake" to "Por engano",
        "by accident" to "Sem querer",
        "in trouble" to "Em apuros",
        "out of control" to "Fora de controle",
        "out of nowhere" to "Do nada",
        "tough luck" to "Que azar",
        "too bad" to "Que pena",
        "too late" to "Tarde demais",
        "not so fast" to "Não tão rápido",
        "just kidding" to "Brincadeira",
        "i'm just kidding" to "Tô só brincando",
        "let it go" to "Deixa pra lá",
        "drop it" to "Esquece isso",
        "deal with it" to "Lida com isso",
        "suit yourself" to "Você que sabe",
        "as you wish" to "Como quiser",
        "count me in" to "Tô dentro",
        "count me out" to "Tô fora"
    )

    // Secondary index without apostrophes so OCR-dropped contractions still match in 0 ms.
    private val EXACT_PHRASES_NO_APOSTROPHE: Map<String, String> by lazy {
        buildMap {
            for ((k, v) in EXACT_PHRASES) {
                if (k.contains('\'')) {
                    val stripped = k.replace("'", "")
                    if (!EXACT_PHRASES.containsKey(stripped)) {
                        put(stripped, v)
                    }
                }
            }
        }
    }

    val phraseCount: Int
        get() = EXACT_PHRASES.size

    /**
     * Layer 1: 0 ms exact/normalized lookup of everyday & comic English phrases -> natural PT-BR.
     * Preserves leading ellipsis ("..."), trailing punctuation ("?", "!", "...", "?!"),
     * and single-word vocative character names (e.g. "GO TAKE A BATH, HIROKI" -> "Vai tomar banho, Hiroki").
     */
    fun lookupExactPhrase(textEn: String): String? {
        val raw = textEn.trim()
        if (raw.isEmpty()) return null

        // Strip outer quotes if the entire bubble is quoted
        var working = raw
        if ((working.startsWith('"') && working.endsWith('"')) ||
            (working.startsWith('“') && working.endsWith('”')) ||
            (working.startsWith('\'') && working.endsWith('\''))
        ) {
            if (working.length >= 2) {
                working = working.substring(1, working.length - 1).trim()
            }
        }
        if (working.isEmpty()) return null

        // Preserve leading ellipsis ("..." or "…"), while stripping OCR noise single leading dot
        var leadingPrefix = ""
        working = working.replace("…", "...")
        if (working.startsWith("...")) {
            leadingPrefix = "..."
            working = working.removePrefix("...").trimStart()
        } else if (working.startsWith("..")) {
            leadingPrefix = "..."
            working = working.removePrefix("..").trimStart()
        } else if (working.startsWith(".") && working.length > 1 && working[1].isLetter()) {
            // Stray single dot OCR noise (e.g. ".SERIOUSLY...")
            working = working.substring(1).trimStart()
        }
        if (working.isEmpty()) return null

        // Extract trailing punctuation (?, !, ..., ?!, !?, .)
        val (body, trailingPunct) = splitTrailingPunctuation(working)
        if (body.isEmpty()) return null

        // Direct exact/apostrophe-tolerant lookup
        lookupNormalizedCore(body)?.let { match ->
            return leadingPrefix + combineWithTrailingPunctuation(match, trailingPunct)
        }

        // Handle vocative trailing name: e.g. "GO TAKE A BATH, HIROKI" or "AREN'T YOU GOING TO SAY GOODBYE? HIROKI"
        val isAllCapsInput = isMostlyAllCaps(body)
        TRAILING_VOCATIVE_REGEX.matchEntire(body)?.let { m ->
            val headRaw = m.groupValues[1].trim()
            val sep = m.groupValues[2]
            val candidateName = m.groupValues[3].trim()
            if (isLikelyVocativeName(candidateName)) {
                lookupNormalizedCore(headRaw)?.let { headPt ->
                    val formattedName = formatVocativeName(candidateName, isAllCapsInput)
                    val combined = when (sep) {
                        "," -> {
                            val cleanHead = headPt.trimEnd('?', '!', '.')
                            val headHasQuestion = headPt.endsWith("?")
                            val effectiveTrail = when {
                                trailingPunct.isNotEmpty() -> trailingPunct
                                headHasQuestion -> "?"
                                else -> ""
                            }
                            "$cleanHead, $formattedName$effectiveTrail"
                        }
                        "?" -> {
                            val headWithQ = if (headPt.endsWith("?")) headPt else "${headPt.trimEnd('.', '!')}?"
                            "$headWithQ $formattedName$trailingPunct"
                        }
                        "!" -> {
                            val headWithEx = if (headPt.endsWith("!")) headPt else "${headPt.trimEnd('.', '?')}!"
                            "$headWithEx $formattedName$trailingPunct"
                        }
                        else -> "$headPt$sep $formattedName$trailingPunct"
                    }
                    return leadingPrefix + combined
                }
            }
        }

        // Handle vocative leading name: e.g. "HIROKI, GO TAKE A BATH"
        LEADING_VOCATIVE_REGEX.matchEntire(body)?.let { m ->
            val candidateName = m.groupValues[1].trim()
            val tailRaw = m.groupValues[2].trim()
            if (isLikelyVocativeName(candidateName)) {
                lookupNormalizedCore(tailRaw)?.let { tailPt ->
                    val formattedName = formatVocativeName(candidateName, isAllCapsInput)
                    val lowerTail = tailPt.replaceFirstChar { it.lowercaseChar() }
                    return leadingPrefix + "$formattedName, " + combineWithTrailingPunctuation(lowerTail, trailingPunct)
                }
            }
        }

        return null
    }

    private fun lookupNormalizedCore(text: String): String? {
        val norm = text
            .replace('’', '\'')
            .replace('‘', '\'')
            .replace('`', '\'')
            .replace(WHITESPACE_REGEX, " ")
            .replace(SPACE_BEFORE_COMMA_REGEX, ",")
            .replace(COMMA_MISSING_SPACE_REGEX, ", ")
            .trim()
            .lowercase(Locale.ROOT)
        if (norm.isEmpty()) return null
        EXACT_PHRASES[norm]?.let { return it }
        val noApos = norm.replace("'", "")
        EXACT_PHRASES_NO_APOSTROPHE[noApos]?.let { return it }
        return null
    }

    private fun splitTrailingPunctuation(text: String): Pair<String, String> {
        val normalized = text.replace("…", "...")
        var end = normalized.length
        while (end > 0) {
            val ch = normalized[end - 1]
            if (ch == '?' || ch == '!' || ch == '.') {
                end--
            } else {
                break
            }
        }
        val body = normalized.substring(0, end).trim()
        val punct = normalized.substring(end)
        return body to punct
    }

    private fun combineWithTrailingPunctuation(pt: String, trailingPunct: String): String {
        if (trailingPunct.isEmpty()) return pt
        // Keep exact multi-char punctuation like "?!" or "..."
        if (trailingPunct == "?!" || trailingPunct == "!?") {
            return pt.trimEnd('?', '!', '.') + trailingPunct
        }
        if (trailingPunct.startsWith("..")) {
            return pt.trimEnd('.') + "..."
        }
        val lastPt = pt.lastOrNull()
        if (trailingPunct == "?" && lastPt == '?') return pt
        if (trailingPunct == "!" && lastPt == '!') return pt
        if (trailingPunct == "." && (lastPt == '.' || lastPt == '?' || lastPt == '!')) return pt
        if ((trailingPunct == "!" || trailingPunct == "?") && (lastPt == '?' || lastPt == '!' || lastPt == '.')) {
            return pt.trimEnd('.', '?', '!') + trailingPunct
        }
        return pt + trailingPunct
    }

    private fun isLikelyVocativeName(word: String): Boolean {
        if (PLACEHOLDER_REGEX.matches(word)) return true
        val clean = word.lowercase(Locale.ROOT)
        if (clean.length < 3) return false
        if (clean in NON_VOCATIVE_NAME_WORDS) return false
        return word.all { it.isLetter() || it == '-' || it == '\'' }
    }

    private fun formatVocativeName(word: String, fromAllCaps: Boolean): String {
        if (PLACEHOLDER_REGEX.matches(word)) return word
        if (fromAllCaps || word.all { it.isUpperCase() }) {
            return word.lowercase(Locale.ROOT).replaceFirstChar { it.uppercaseChar() }
        }
        return word
    }

    private fun isMostlyAllCaps(text: String): Boolean {
        var letters = 0
        var upper = 0
        for (ch in text) {
            if (ch.isLetter()) {
                letters++
                if (ch.isUpperCase()) upper++
            }
        }
        return letters >= 4 && upper * 4 >= letters * 3
    }

    // -------------------------------------------------------------------------
    // Layer 2: Precompiled literal-mistranslation fixer for ML Kit PT outputs
    // -------------------------------------------------------------------------

    private data class LiteralRule(
        val regex: Regex,
        val replacement: String,
        val requiresOriginalHint: Regex? = null,
        val skipIfOriginalMatches: Regex? = null
    )

    private val LITERAL_PT_RULES: List<LiteralRule> = listOf(
        // "Seriosamente" is never valid PT-BR; casual sentence-start "Seriamente" -> "Sério"
        LiteralRule(
            Regex("\\bSeriosamente\\b", RegexOption.IGNORE_CASE),
            "Sério"
        ),
        LiteralRule(
            Regex("(^|\\.\\.\\.\\s*)Seriamente(?=[,!?\\.]|\\s|$)", RegexOption.IGNORE_CASE),
            "\$1Sério"
        ),
        // Hard idiom literal blunders
        LiteralRule(
            Regex("\\b(?:Quebrar|Quebre|Quebra) uma perna\\b", RegexOption.IGNORE_CASE),
            "Boa sorte"
        ),
        LiteralRule(
            Regex("\\bÉ (?:um pedaço|uma peça) de bolo\\b", RegexOption.IGNORE_CASE),
            "É moleza"
        ),
        LiteralRule(
            Regex("\\b(?:Um )?(?:pedaço|peça) de bolo\\b", RegexOption.IGNORE_CASE),
            "Moleza"
        ),
        LiteralRule(
            Regex("\\b(?:Me dê|Dê-me) (?:uma pausa|um intervalo|uma folga)\\b", RegexOption.IGNORE_CASE),
            "Me dá um tempo"
        ),
        LiteralRule(
            Regex("\\bNunca se importe\\b", RegexOption.IGNORE_CASE),
            "Deixa pra lá"
        ),
        LiteralRule(
            Regex("\\b(?:Meu mau|Minha culpa ruim|Meu erro ruim)\\b", RegexOption.IGNORE_CASE),
            "Foi mal"
        ),
        LiteralRule(
            Regex("\\b(?:Ir|Vá|Vai) tomar um banho\\b", RegexOption.IGNORE_CASE),
            "Vai tomar banho"
        ),
        LiteralRule(
            Regex("\\bDizer adeus\\b", RegexOption.IGNORE_CASE),
            "Dar tchau",
            skipIfOriginalMatches = Regex("\\b(farewell|forever)\\b", RegexOption.IGNORE_CASE)
        ),
        LiteralRule(
            Regex("\\b(?:Eu sou|Estou) batido\\b", RegexOption.IGNORE_CASE),
            "Tô exausto"
        ),
        LiteralRule(
            Regex("\\b(?:Sob|Debaixo d)o tempo\\b", RegexOption.IGNORE_CASE),
            "Meio mal"
        ),
        LiteralRule(
            Regex("\\bDerramar os feijões\\b", RegexOption.IGNORE_CASE),
            "Abrir o bico"
        ),
        LiteralRule(
            Regex("\\bDerrame os feijões\\b", RegexOption.IGNORE_CASE),
            "Abre o bico"
        ),
        LiteralRule(
            Regex("\\bDerramou os feijões\\b", RegexOption.IGNORE_CASE),
            "Abriu o bico"
        ),
        LiteralRule(
            Regex("\\b(?:Morder|Morda) a bala\\b", RegexOption.IGNORE_CASE),
            "Encarar de vez"
        ),
        LiteralRule(
            Regex("\\b(?:Bater|Bata|Acertar) no saco\\b", RegexOption.IGNORE_CASE),
            "Ir dormir"
        ),
        LiteralRule(
            Regex("\\bNa mesma página\\b", RegexOption.IGNORE_CASE),
            "Na mesma sintonia"
        ),
        LiteralRule(
            Regex("\\bFora do azul\\b", RegexOption.IGNORE_CASE),
            "Do nada"
        ),
        LiteralRule(
            Regex("\\b(?:Puxe-se junto|Se puxe junto|Puxe-se para cima)\\b", RegexOption.IGNORE_CASE),
            "Se recompõe"
        ),
        LiteralRule(
            Regex("\\b(?:Isso )?me bate\\b", RegexOption.IGNORE_CASE),
            "Sei lá",
            requiresOriginalHint = Regex("\\bbeats me\\b", RegexOption.IGNORE_CASE)
        ),
        LiteralRule(
            Regex("\\b(?:Vá|Ir) descobrir\\b", RegexOption.IGNORE_CASE),
            "Vai entender",
            requiresOriginalHint = Regex("\\bgo figure\\b", RegexOption.IGNORE_CASE)
        ),
        LiteralRule(
            Regex("\\bRapidamente agora\\b", RegexOption.IGNORE_CASE),
            "Rápido agora"
        ),
        LiteralRule(
            Regex("\\bUma vez em uma lua azul\\b", RegexOption.IGNORE_CASE),
            "De vez em nunca"
        ),
        LiteralRule(
            Regex("\\bChovendo gatos e cachorros\\b", RegexOption.IGNORE_CASE),
            "Chovendo canivete"
        ),
        LiteralRule(
            Regex("\\bCusta um braço e uma perna\\b", RegexOption.IGNORE_CASE),
            "Custa os olhos da cara"
        ),
        LiteralRule(
            Regex("\\bO gato saiu da bolsa\\b", RegexOption.IGNORE_CASE),
            "O segredo vazou"
        ),
        LiteralRule(
            Regex("\\b(?:Muito tempo|Longa hora) sem ver\\b", RegexOption.IGNORE_CASE),
            "Quanto tempo"
        ),
        LiteralRule(
            Regex("\\b(?:Pendure-se|Segure-se) aí\\b", RegexOption.IGNORE_CASE),
            "Aguenta firme"
        ),
        LiteralRule(
            Regex("\\bAté agora tão bom\\b", RegexOption.IGNORE_CASE),
            "Até agora tudo bem"
        ),
        LiteralRule(
            Regex("\\b(?:Faça|Decida) sua mente\\b", RegexOption.IGNORE_CASE),
            "Se decide"
        ),
        LiteralRule(
            Regex("\\b(?:Mantenha|Manter) um olho em\\b", RegexOption.IGNORE_CASE),
            "Fica de olho em"
        ),
        LiteralRule(
            Regex("\\bVocê não tem que fazer isso\\b", RegexOption.IGNORE_CASE),
            "Você não precisa fazer isso"
        ),
        LiteralRule(
            Regex("\\b(?:Tenha cuidado|Seja cuidadoso) com os carros\\b", RegexOption.IGNORE_CASE),
            "Toma cuidado com os carros"
        ),
        LiteralRule(
            Regex("\\bNão é de admirar\\b", RegexOption.IGNORE_CASE),
            "Não é à toa"
        )
    )

    /**
     * Layer 2: Fixes common ML Kit literal Portuguese mistranslations and OCR stray leading dot.
     */
    fun fixLiteralPortugueseMistakes(originalEn: String, translatedPt: String): String {
        if (translatedPt.isBlank()) return translatedPt
        var result = translatedPt.trim()

        // Strip stray single leading dot before a word (".Sério" -> "Sério"), preserving "..."
        result = LEADING_STRAY_DOT_REGEX.replace(result, "")

        for (rule in LITERAL_PT_RULES) {
            if (rule.requiresOriginalHint != null && !rule.requiresOriginalHint.containsMatchIn(originalEn)) {
                continue
            }
            if (rule.skipIfOriginalMatches != null && rule.skipIfOriginalMatches.containsMatchIn(originalEn)) {
                continue
            }
            if (rule.replacement.startsWith("\$1")) {
                val tail = rule.replacement.removePrefix("\$1")
                result = rule.regex.replace(result) { match ->
                    val prefix = match.groupValues[1]
                    val wordPart = match.value.removePrefix(prefix)
                    prefix + matchCase(wordPart, tail)
                }
            } else {
                result = rule.regex.replace(result) { match ->
                    matchCase(match.value, rule.replacement)
                }
            }
        }

        return result.trim()
    }

    private fun matchCase(template: String, replacement: String): String {
        val firstLetter = template.firstOrNull { it.isLetter() }
        return when {
            template.length > 2 && template.filter { it.isLetter() }.all { it.isUpperCase() } ->
                replacement.uppercase(Locale.ROOT)
            firstLetter?.isUpperCase() == true ->
                replacement.replaceFirstChar { it.uppercaseChar() }
            else ->
                replacement.replaceFirstChar { it.lowercaseChar() }
        }
    }
}
