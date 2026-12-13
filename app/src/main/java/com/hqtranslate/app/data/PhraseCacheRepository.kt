package com.hqtranslate.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Ideia 3: Cache persistente em disco (LRU, max 1000 frases) para frases repetidas em HQs/mangás.
 * Garante tradução em 0ms para expressões recorrentes sem consumir RAM extra.
 */
class PhraseCacheRepository(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    // accessOrder = true moves accessed entries to the tail (most recently used)
    private val cache = LinkedHashMap<String, String>(MAX_ENTRIES + 1, 0.75f, true)
    private var dirty = false

    private val _entryCount = MutableStateFlow(0)
    val entryCount: StateFlow<Int> = _entryCount.asStateFlow()

    init {
        synchronized(lock) {
            loadFromDiskLocked()
            _entryCount.value = cache.size
        }
    }

    fun get(sourceLangCode: String, originalText: String): String? {
        if (originalText.isBlank()) return null
        val key = normalizeKey(sourceLangCode, originalText)
        return synchronized(lock) {
            cache[key]
        }
    }

    fun put(
        sourceLangCode: String,
        originalText: String,
        translatedText: String,
        flushNow: Boolean = false
    ) {
        if (originalText.isBlank() || translatedText.isBlank()) return
        val key = normalizeKey(sourceLangCode, originalText)
        val cleanTranslation = translatedText.trim()
        synchronized(lock) {
            cache[key] = cleanTranslation
            while (cache.size > MAX_ENTRIES) {
                val eldestKey = cache.entries.iterator().next().key
                cache.remove(eldestKey)
            }
            _entryCount.value = cache.size
            dirty = true
            if (flushNow) {
                persistLocked()
                dirty = false
            }
        }
    }

    fun flush() {
        synchronized(lock) {
            if (!dirty) return
            persistLocked()
            dirty = false
        }
    }

    fun clear() {
        synchronized(lock) {
            cache.clear()
            _entryCount.value = 0
            dirty = false
            prefs.edit().remove(KEY_CACHE_JSON).apply()
        }
    }

    private fun loadFromDiskLocked() {
        val raw = prefs.getString(KEY_CACHE_JSON, null)
        if (raw.isNullOrBlank()) return
        runCatching {
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val key = obj.optString("k", "")
                val value = obj.optString("v", "")
                if (key.isNotBlank() && value.isNotBlank()) {
                    cache[key] = value
                }
            }
            while (cache.size > MAX_ENTRIES) {
                val eldestKey = cache.entries.iterator().next().key
                cache.remove(eldestKey)
            }
        }
    }

    private fun persistLocked() {
        val array = JSONArray()
        for ((k, v) in cache.entries) {
            array.put(
                JSONObject().apply {
                    put("k", k)
                    put("v", v)
                }
            )
        }
        prefs.edit().putString(KEY_CACHE_JSON, array.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "hqtranslate_phrase_cache"
        private const val KEY_CACHE_JSON = "phrase_cache_lru_v1"
        const val MAX_ENTRIES = 1000
        private val WHITESPACE_REGEX = Regex("\\s+")

        internal fun normalizeKey(sourceLangCode: String, originalText: String): String {
            val normalizedText = originalText.trim().lowercase().replace(WHITESPACE_REGEX, " ")
            return "${sourceLangCode.lowercase()}|$normalizedText"
        }
    }
}
