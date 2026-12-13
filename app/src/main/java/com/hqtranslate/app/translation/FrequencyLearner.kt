package com.hqtranslate.app.translation

import android.content.Context
import android.content.SharedPreferences
import com.hqtranslate.app.core.PhraseCacheMode
import com.hqtranslate.app.data.GenderHint
import com.hqtranslate.app.data.GlossaryEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class ObservationStats(
    val phraseCount: Int,
    val isRepeatedPhrase: Boolean,
    val hasRepeatedNgram: Boolean,
    val detectedNames: List<String>
)

/**
 * Smart per-comic frequency learner (1,000-phrase & 1,000-n-gram LRU cap) + automatic character
 * name detector. Pure JVM-testable when constructed with `context = null`.
 */
class FrequencyLearner(context: Context? = null) {

    private data class NameCandidate(
        var displayName: String,
        var count: Int
    )

    private class ComicMemory {
        // accessOrder = true -> LRU eviction once size exceeds MAX_TRACKED_*
        val phrases = LinkedHashMap<String, Int>(MAX_TRACKED_PHRASES + 1, 0.75f, true)
        val ngrams = LinkedHashMap<String, Int>(MAX_TRACKED_NGRAMS + 1, 0.75f, true)
        val nameCandidates = LinkedHashMap<String, NameCandidate>(MAX_TRACKED_NAMES + 1, 0.75f, true)
    }

    private val prefs: SharedPreferences? =
        context?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val comics = LinkedHashMap<String, ComicMemory>()
    private var activeComicKey: String = normalizeComicKey("Geral")
    private var unsavedUpdates: Int = 0

    private val _trackedPhrasesCount = MutableStateFlow(0)
    val trackedPhrasesCount: StateFlow<Int> = _trackedPhrasesCount.asStateFlow()

    private val _repeatedPhrasesCount = MutableStateFlow(0)
    val repeatedPhrasesCount: StateFlow<Int> = _repeatedPhrasesCount.asStateFlow()

    private val _autoDetectedNamesCount = MutableStateFlow(0)
    val autoDetectedNamesCount: StateFlow<Int> = _autoDetectedNamesCount.asStateFlow()

    init {
        if (prefs != null) {
            synchronized(lock) {
                loadFromDiskLocked()
                updateFlowsLocked(comics[activeComicKey])
            }
        }
    }

    fun recordObservation(
        comicTitle: String,
        sourceLang: String,
        originalText: String
    ): ObservationStats {
        val raw = originalText.trim()
        if (raw.isEmpty()) {
            return ObservationStats(
                phraseCount = 0,
                isRepeatedPhrase = false,
                hasRepeatedNgram = false,
                detectedNames = emptyList()
            )
        }

        val comicKey = normalizeComicKey(comicTitle)
        val lang = sourceLang.trim().lowercase(Locale.ROOT).ifEmpty { "en" }
        val phraseKey = "$lang|${normalizePhraseKey(raw)}"

        return synchronized(lock) {
            activeComicKey = comicKey
            val mem = comics.getOrPut(comicKey) { ComicMemory() }

            // 1) Track normalized phrase frequency with 1,000-item LRU cap
            val newPhraseCount = (mem.phrases[phraseKey] ?: 0) + 1
            mem.phrases[phraseKey] = newPhraseCount
            evictLruLocked(mem.phrases, MAX_TRACKED_PHRASES)

            // 2) Track 2-word and 3-word n-grams (plus significant domain words) with 1,000-item LRU cap
            var hasRepeatedNgram = false
            val ngrams = extractMeaningfulNgrams(raw)
            for (ng in ngrams) {
                val ngKey = "$lang|$ng"
                val newNgCount = (mem.ngrams[ngKey] ?: 0) + 1
                mem.ngrams[ngKey] = newNgCount
                if (newNgCount >= 2) {
                    hasRepeatedNgram = true
                }
            }
            evictLruLocked(mem.ngrams, MAX_TRACKED_NGRAMS)

            // 3) Track proper-noun character name candidates (count once per bubble observation)
            val confirmedInBubble = mutableListOf<String>()
            var newlyConfirmedName = false
            val candidatesInBubble = extractProperNameCandidates(raw)
            for ((nameKey, displayName) in candidatesInBubble) {
                val existing = mem.nameCandidates[nameKey]
                if (existing != null) {
                    existing.count += 1
                    if (existing.count == NAME_PROMOTION_THRESHOLD) {
                        newlyConfirmedName = true
                    }
                    if (existing.count >= NAME_PROMOTION_THRESHOLD) {
                        confirmedInBubble.add(existing.displayName)
                    }
                } else {
                    mem.nameCandidates[nameKey] = NameCandidate(displayName = displayName, count = 1)
                }
            }
            evictLruLocked(mem.nameCandidates, MAX_TRACKED_NAMES)

            updateFlowsLocked(mem)

            unsavedUpdates++
            if (prefs != null && (newlyConfirmedName || unsavedUpdates >= PERSIST_BATCH_SIZE)) {
                persistLocked()
                unsavedUpdates = 0
            }

            ObservationStats(
                phraseCount = newPhraseCount,
                isRepeatedPhrase = newPhraseCount >= 2,
                hasRepeatedNgram = hasRepeatedNgram,
                detectedNames = confirmedInBubble
            )
        }
    }

    fun shouldSaveToCache(mode: PhraseCacheMode, stats: ObservationStats): Boolean {
        return when (mode) {
            PhraseCacheMode.OFF -> false
            PhraseCacheMode.SAVE_ALL -> true
            PhraseCacheMode.SMART_REPEATED -> stats.isRepeatedPhrase || stats.hasRepeatedNgram
        }
    }

    fun getAutoDetectedNames(comicTitle: String): List<GlossaryEntry> {
        val comicKey = normalizeComicKey(comicTitle)
        return synchronized(lock) {
            val mem = comics[comicKey] ?: return@synchronized emptyList()
            mem.nameCandidates.entries
                .filter { it.value.count >= NAME_PROMOTION_THRESHOLD }
                .sortedByDescending { it.value.count }
                .map { (key, candidate) ->
                    GlossaryEntry(
                        id = "auto_name_$key",
                        originalTerm = candidate.displayName,
                        translatedTerm = candidate.displayName,
                        genderHint = GenderHint.NEUTRO,
                        keepOriginal = true
                    )
                }
        }
    }

    fun flush() {
        if (prefs == null) return
        synchronized(lock) {
            if (unsavedUpdates > 0) {
                persistLocked()
                unsavedUpdates = 0
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            comics.clear()
            unsavedUpdates = 0
            _trackedPhrasesCount.value = 0
            _repeatedPhrasesCount.value = 0
            _autoDetectedNamesCount.value = 0
            prefs?.edit()?.remove(KEY_STATE_JSON)?.apply()
        }
    }

    private fun updateFlowsLocked(mem: ComicMemory?) {
        if (mem == null) {
            _trackedPhrasesCount.value = 0
            _repeatedPhrasesCount.value = 0
            _autoDetectedNamesCount.value = 0
            return
        }
        _trackedPhrasesCount.value = mem.phrases.size
        _repeatedPhrasesCount.value = mem.phrases.values.count { it >= 2 }
        _autoDetectedNamesCount.value = mem.nameCandidates.values.count { it.count >= NAME_PROMOTION_THRESHOLD }
    }

    private fun <V> evictLruLocked(map: LinkedHashMap<String, V>, maxEntries: Int) {
        while (map.size > maxEntries) {
            val eldestKey = map.entries.iterator().next().key
            map.remove(eldestKey)
        }
    }

    private fun loadFromDiskLocked() {
        val raw = prefs?.getString(KEY_STATE_JSON, null) ?: return
        if (raw.isBlank()) return
        runCatching {
            val root = JSONObject(raw)
            activeComicKey = root.optString("active", activeComicKey)
            val comicArr = root.optJSONArray("comics") ?: return
            for (i in 0 until comicArr.length()) {
                val cObj = comicArr.optJSONObject(i) ?: continue
                val key = cObj.optString("key", "")
                if (key.isBlank()) continue
                val mem = ComicMemory()
                val pArr = cObj.optJSONArray("p")
                if (pArr != null) {
                    for (j in 0 until pArr.length()) {
                        val entry = pArr.optJSONObject(j) ?: continue
                        val k = entry.optString("k", "")
                        val c = entry.optInt("c", 1)
                        if (k.isNotBlank() && c > 0) mem.phrases[k] = c
                    }
                    evictLruLocked(mem.phrases, MAX_TRACKED_PHRASES)
                }
                val nArr = cObj.optJSONArray("n")
                if (nArr != null) {
                    for (j in 0 until nArr.length()) {
                        val entry = nArr.optJSONObject(j) ?: continue
                        val k = entry.optString("k", "")
                        val c = entry.optInt("c", 1)
                        if (k.isNotBlank() && c > 0) mem.ngrams[k] = c
                    }
                    evictLruLocked(mem.ngrams, MAX_TRACKED_NGRAMS)
                }
                val namesArr = cObj.optJSONArray("names")
                if (namesArr != null) {
                    for (j in 0 until namesArr.length()) {
                        val entry = namesArr.optJSONObject(j) ?: continue
                        val k = entry.optString("k", "")
                        val d = entry.optString("d", "")
                        val c = entry.optInt("c", 1)
                        if (k.isNotBlank() && d.isNotBlank() && c > 0) {
                            mem.nameCandidates[k] = NameCandidate(d, c)
                        }
                    }
                    evictLruLocked(mem.nameCandidates, MAX_TRACKED_NAMES)
                }
                comics[key] = mem
            }
        }
    }

    private fun persistLocked() {
        val sp = prefs ?: return
        runCatching {
            val root = JSONObject()
            root.put("active", activeComicKey)
            val comicArr = JSONArray()
            // Keep at most 8 most recent comics persisted so SharedPreferences stays tiny
            val recentComics = comics.entries.toList().takeLast(8)
            for ((comicKey, mem) in recentComics) {
                val cObj = JSONObject()
                cObj.put("key", comicKey)
                val pArr = JSONArray()
                for ((k, c) in mem.phrases) {
                    pArr.put(JSONObject().put("k", k).put("c", c))
                }
                cObj.put("p", pArr)
                val nArr = JSONArray()
                for ((k, c) in mem.ngrams) {
                    nArr.put(JSONObject().put("k", k).put("c", c))
                }
                cObj.put("n", nArr)
                val namesArr = JSONArray()
                for ((k, cand) in mem.nameCandidates) {
                    namesArr.put(JSONObject().put("k", k).put("d", cand.displayName).put("c", cand.count))
                }
                cObj.put("names", namesArr)
                comicArr.put(cObj)
            }
            root.put("comics", comicArr)
            sp.edit().putString(KEY_STATE_JSON, root.toString()).apply()
        }
    }

    companion object {
        const val MAX_TRACKED_PHRASES = 1000
        const val MAX_TRACKED_NGRAMS = 1000
        const val MAX_TRACKED_NAMES = 200
        private const val NAME_PROMOTION_THRESHOLD = 2
        private const val PERSIST_BATCH_SIZE = 10
        private const val PREFS_NAME = "hqtranslate_frequency_learner"
        private const val KEY_STATE_JSON = "freq_learner_v1"

        private val WHITESPACE_REGEX = Regex("\\s+")
        private val TOKEN_SPLIT_REGEX = Regex("[^\\p{L}\\p{N}']+")
        private val MIXED_CASE_NAME_REGEX = Regex("^[\\p{Lu}][\\p{Ll}]{2,17}$")
        private val ALL_CAPS_NAME_REGEX = Regex("^[A-Z]{3,18}$")
        private val WORD_SPAN_REGEX = Regex("[\\p{L}][\\p{L}'-]*")

        private val STOPWORDS: Set<String> = setOf(
            "a", "an", "the", "and", "or", "but", "if", "of", "in", "on", "at", "to", "for",
            "by", "with", "from", "as", "is", "am", "are", "was", "were", "be", "been",
            "being", "do", "does", "did", "have", "has", "had", "i", "you", "he", "she",
            "it", "we", "they", "me", "him", "her", "us", "them", "my", "your", "his",
            "its", "our", "their", "this", "that", "these", "those", "not", "no", "so",
            "up", "out", "off", "into", "over", "then", "than", "too", "very", "just",
            "i'm", "you're", "he's", "she's", "it's", "we're", "they're", "don't", "can't",
            "won't", "didn't", "doesn't", "isn't", "aren't", "wasn't", "weren't"
        )

        private val COMMON_NON_NAME_WORDS: Set<String> = setOf(
            // Pronouns, conjunctions, prepositions, auxiliaries, common verbs & adjectives
            "the", "and", "but", "for", "not", "are", "was", "were", "have", "has", "had",
            "that", "this", "these", "those", "then", "now", "here", "there", "yes", "nope",
            "yep", "yeah", "nah", "okay", "hey", "hello", "bye", "goodbye", "sorry", "please",
            "thanks", "thank", "wait", "stop", "come", "take", "bath", "shower", "cars", "car",
            "careful", "seriously", "quickly", "tired", "club", "activities", "activity",
            "right", "left", "what", "who", "where", "when", "why", "how", "well", "just",
            "really", "never", "always", "again", "still", "maybe", "perhaps", "sure", "fine",
            "good", "great", "nice", "cool", "bad", "man", "bro", "dude", "guy", "girl", "boy",
            "mom", "dad", "sir", "miss", "boss", "lord", "king", "queen", "master", "captain",
            "sensei", "senpai", "san", "kun", "chan", "sama", "let", "got", "get", "say",
            "said", "tell", "told", "know", "knew", "think", "thought", "look", "see", "saw",
            "want", "need", "make", "made", "did", "done", "going", "working", "doing",
            "being", "having", "saying", "taking", "coming", "leaving", "back", "out", "off",
            "away", "down", "over", "under", "into", "onto", "about", "after", "before",
            "while", "until", "since", "because", "though", "even", "only", "also", "very",
            "too", "much", "more", "most", "some", "any", "all", "both", "each", "every",
            "other", "another", "such", "same", "own", "one", "two", "three", "four", "five",
            "six", "seven", "eight", "nine", "ten", "first", "last", "next", "new", "old",
            "big", "small", "little", "long", "short", "high", "low", "fast", "slow", "hard",
            "easy", "true", "false", "real", "wrong", "home", "house", "school", "work",
            "room", "door", "time", "day", "night", "morning", "today", "tomorrow",
            "yesterday", "tonight", "year", "week", "way", "thing", "things", "place",
            "world", "life", "people", "person", "friend", "friends", "family", "mother",
            "father", "brother", "sister", "son", "daughter", "wife", "husband", "baby",
            "kid", "kids", "child", "children", "teacher", "student", "doctor", "police",
            "road", "street", "city", "town", "water", "food", "hand", "head", "eyes", "face",
            "heart", "mind", "body", "name", "help", "love", "hate", "like", "feel", "felt",
            "hear", "heard", "give", "gave", "keep", "kept", "put", "set", "run", "ran",
            "walk", "talk", "speak", "call", "ask", "try", "use", "find", "found", "leave",
            "stay", "live", "die", "kill", "fight", "win", "lose", "play", "read", "write",
            "eat", "drink", "sleep", "wake", "open", "close", "turn", "move", "hold", "bring",
            "start", "begin", "end", "finish", "happen", "mean", "seem", "become", "remember",
            "forget", "believe", "understand", "worry", "care", "hope", "wish", "promise",
            "check", "watch", "listen", "follow", "meet", "hurt", "save", "protect", "trust",
            "hurry", "calm", "relax", "quiet", "excuse", "welcome", "evening", "afternoon",
            "already", "almost", "enough", "quite", "pretty", "probably", "actually",
            "finally", "suddenly", "honestly", "literally", "completely", "definitely",
            "certainly", "exactly", "totally", "absolutely", "especially", "usually",
            "sometimes", "often", "soon", "later", "early", "late", "together", "alone",
            "inside", "outside", "around", "through", "between", "behind", "front", "near",
            "far", "anywhere", "somewhere", "nowhere", "everywhere", "someone", "anyone",
            "everyone", "something", "anything", "everything", "nothing", "nobody",
            "somebody", "anybody", "everybody", "myself", "yourself", "himself", "herself",
            "itself", "ourselves", "themselves", "mine", "yours", "his", "hers", "ours",
            "theirs", "whose", "which", "whom", "whatever", "whoever", "wherever", "whenever",
            "however", "damn", "hell", "crap", "shit", "fuck", "bitch", "idiot", "stupid",
            "fool", "crazy", "weird", "funny", "scary", "happy", "sad", "angry", "mad",
            "glad", "afraid", "scared", "bored", "busy", "free", "ready", "safe", "dead",
            "alive", "sick", "cold", "hot", "warm", "dark", "light", "clean", "dirty", "full",
            "empty", "rich", "poor", "strong", "weak", "young", "cute", "beautiful",
            "handsome", "ugly", "sweet", "kind", "rude", "loud", "silent", "quick", "slowly",
            "carefully", "easily", "hardly", "nearly", "simply", "truly", "badly", "clearly",
            "deeply", "directly", "silently", "softly", "gently", "immediately", "eventually",
            "obviously", "apparently", "shut", "whoa", "wow", "huh", "heh", "hmm", "ugh",
            "ahh", "ooh", "ouch", "phew", "yay", "tsk", "grr", "hahaha", "hehe", "lol", "omg",
            "wtf", "boom", "bang", "crash", "pow", "wham", "slam", "crack", "snap", "thud",
            "splash", "whoosh", "monday", "tuesday", "wednesday", "thursday", "friday",
            "saturday", "sunday", "january", "february", "march", "april", "june", "july",
            "august", "september", "october", "november", "december", "english", "japanese",
            "korean", "spanish", "portuguese", "brazilian", "american", "chinese", "french",
            "german", "god", "jesus", "christ", "christmas", "halloween", "super", "ultra",
            "mega", "hyper", "power", "magic", "attack", "defense", "punch", "kick", "drop",
            "step", "break", "piece", "cake", "leg", "beans", "bullet", "sack", "page", "blue",
            "moon", "weather", "figure", "beats", "fair", "kidding", "wonder", "meantime",
            "case", "away", "mind", "eye", "knock", "aside", "here", "there", "close",
            "you", "she", "they", "him", "her", "them", "our", "your", "their", "its", "can",
            "will", "would", "could", "should", "must", "may", "might", "shall"
        )

        internal fun normalizeComicKey(comicTitle: String): String {
            return comicTitle.trim().lowercase(Locale.ROOT).ifEmpty { "geral" }
        }

        internal fun normalizePhraseKey(text: String): String {
            return text.trim()
                .replace('’', '\'')
                .replace('‘', '\'')
                .lowercase(Locale.ROOT)
                .replace(WHITESPACE_REGEX, " ")
        }

        internal fun extractMeaningfulNgrams(text: String): Set<String> {
            val cleaned = text.replace('’', '\'').replace('‘', '\'').lowercase(Locale.ROOT)
            val tokens = cleaned.split(TOKEN_SPLIT_REGEX).filter { it.isNotBlank() }
            if (tokens.size < 2) return emptySet()

            val result = LinkedHashSet<String>()
            // 2-word n-grams (at least one token must be a non-stopword)
            for (i in 0 until tokens.size - 1) {
                val a = tokens[i]
                val b = tokens[i + 1]
                if (a !in STOPWORDS || b !in STOPWORDS) {
                    result.add("$a $b")
                }
            }
            // 3-word n-grams (at least one token must be a non-stopword)
            for (i in 0 until tokens.size - 2) {
                val a = tokens[i]
                val b = tokens[i + 1]
                val c = tokens[i + 2]
                if (a !in STOPWORDS || b !in STOPWORDS || c !in STOPWORDS) {
                    result.add("$a $b $c")
                }
            }
            return result
        }

        /**
         * Extracts candidate character proper names from either mixed-case or ALL CAPS comic bubbles.
         * Returns map of `lowercaseKey -> DisplayName` (deduplicated per bubble).
         */
        internal fun extractProperNameCandidates(text: String): Map<String, String> {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return emptyMap()

            val isAllCaps = isMostlyAllCaps(trimmed)
            val result = LinkedHashMap<String, String>()
            val matches = WORD_SPAN_REGEX.findAll(trimmed).toList()
            if (matches.isEmpty()) return emptyMap()

            if (!isAllCaps) {
                // Mixed-case text: capitalized words in non-sentence-start position, vocatives, or isolated single-word bubbles
                for ((idx, match) in matches.withIndex()) {
                    val word = match.value
                    if (!MIXED_CASE_NAME_REGEX.matches(word)) continue
                    val lower = word.lowercase(Locale.ROOT)
                    if (lower in COMMON_NON_NAME_WORDS) continue

                    val isSentenceStart = isAtSentenceStart(trimmed, match.range.first)
                    val isSoleWord = matches.size == 1
                    val isStandaloneTailClause = idx == matches.lastIndex && isAfterClauseBreak(trimmed, match.range.first)
                    val isAfterComma = isAfterChar(trimmed, match.range.first, ',')

                    if (!isSentenceStart || isSoleWord || isStandaloneTailClause || isAfterComma) {
                        result.putIfAbsent(lower, word)
                    }
                }
            } else {
                // ALL CAPS comic lettering:
                // 1) Isolated single-word bubble (e.g. "HIROKI!")
                if (matches.size == 1) {
                    val word = matches[0].value
                    val lower = word.lowercase(Locale.ROOT)
                    if (ALL_CAPS_NAME_REGEX.matches(word) && lower !in COMMON_NON_NAME_WORDS) {
                        result[lower] = lower.replaceFirstChar { it.uppercaseChar() }
                    }
                    return result
                }

                // 2) Trailing vocative or isolated single-word clause after ",", "?", "!", or "."
                //    e.g. "GO TAKE A BATH, HIROKI" or "AREN'T YOU GOING TO SAY GOODBYE? HIROKI"
                val lastMatch = matches.last()
                val lastWord = lastMatch.value
                val lastLower = lastWord.lowercase(Locale.ROOT)
                if (ALL_CAPS_NAME_REGEX.matches(lastWord) &&
                    lastLower !in COMMON_NON_NAME_WORDS &&
                    (isAfterChar(trimmed, lastMatch.range.first, ',') ||
                        isAfterClauseBreak(trimmed, lastMatch.range.first))
                ) {
                    result[lastLower] = lastLower.replaceFirstChar { it.uppercaseChar() }
                }

                // 3) Leading vocative before comma: e.g. "HIROKI, COME HERE!"
                val firstMatch = matches.first()
                val firstWord = firstMatch.value
                val firstLower = firstWord.lowercase(Locale.ROOT)
                if (ALL_CAPS_NAME_REGEX.matches(firstWord) &&
                    firstLower !in COMMON_NON_NAME_WORDS &&
                    isFollowedByChar(trimmed, firstMatch.range.last, ',')
                ) {
                    result[firstLower] = firstLower.replaceFirstChar { it.uppercaseChar() }
                }
            }

            return result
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
            return letters >= 3 && upper * 4 >= letters * 3
        }

        private fun isAtSentenceStart(text: String, wordStart: Int): Boolean {
            var i = wordStart - 1
            while (i >= 0 && (text[i].isWhitespace() || text[i] == '"' || text[i] == '\'' || text[i] == '“')) {
                i--
            }
            if (i < 0) return true
            val prev = text[i]
            return prev == '.' || prev == '!' || prev == '?' || prev == '\n'
        }

        private fun isAfterClauseBreak(text: String, wordStart: Int): Boolean {
            var i = wordStart - 1
            while (i >= 0 && text[i].isWhitespace()) i--
            if (i < 0) return false
            val prev = text[i]
            return prev == '?' || prev == '!' || prev == '.' || prev == '\n'
        }

        private fun isAfterChar(text: String, wordStart: Int, target: Char): Boolean {
            var i = wordStart - 1
            while (i >= 0 && text[i].isWhitespace()) i--
            return i >= 0 && text[i] == target
        }

        private fun isFollowedByChar(text: String, wordEnd: Int, target: Char): Boolean {
            var i = wordEnd + 1
            while (i < text.length && text[i].isWhitespace()) i++
            return i < text.length && text[i] == target
        }
    }
}
