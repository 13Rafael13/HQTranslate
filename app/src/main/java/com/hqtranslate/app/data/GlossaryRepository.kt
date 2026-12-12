package com.hqtranslate.app.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

enum class GenderHint(val labelPt: String) {
    NEUTRO("Neutro"),
    MASCULINO("Ele (Masc.)"),
    FEMININO("Ela (Fem.)")
}

data class GlossaryEntry(
    val id: String,
    val originalTerm: String,
    val translatedTerm: String,
    val genderHint: GenderHint = GenderHint.NEUTRO,
    val keepOriginal: Boolean = false
) {
    val effectiveTarget: String
        get() = if (keepOriginal) originalTerm else translatedTerm.ifBlank { originalTerm }
}

data class ComicGlossary(
    val comicTitle: String,
    val entries: List<GlossaryEntry> = emptyList()
)

/**
 * Ideia 5: Mini-glossário da HQ atual.
 * Persists lightweight per-comic glossaries (character names, genders, fixed terms) in JSON
 * via SharedPreferences to keep RAM footprint tiny on 4GB devices.
 */
class GlossaryRepository(context: Context) {

    private val prefs = context.getSharedPreferences("hqtranslate_glossary", Context.MODE_PRIVATE)

    private val _glossaries = MutableStateFlow(loadAll())
    val glossaries: StateFlow<List<ComicGlossary>> = _glossaries.asStateFlow()

    fun getEntriesForComic(comicTitle: String): List<GlossaryEntry> {
        return _glossaries.value.firstOrNull {
            it.comicTitle.equals(comicTitle, ignoreCase = true)
        }?.entries ?: emptyList()
    }

    fun ensureComicExists(comicTitle: String) {
        val clean = comicTitle.trim()
        if (clean.isEmpty()) return
        val current = _glossaries.value
        if (current.none { it.comicTitle.equals(clean, ignoreCase = true) }) {
            saveAll(current + ComicGlossary(clean, emptyList()))
        }
    }

    fun addOrUpdateEntry(comicTitle: String, entry: GlossaryEntry) {
        val cleanTitle = comicTitle.trim().ifEmpty { "Geral" }
        val current = _glossaries.value.toMutableList()
        val idx = current.indexOfFirst { it.comicTitle.equals(cleanTitle, ignoreCase = true) }
        if (idx >= 0) {
            val existing = current[idx]
            val updatedEntries = existing.entries.filterNot { it.id == entry.id } + entry
            current[idx] = existing.copy(entries = updatedEntries)
        } else {
            current.add(ComicGlossary(cleanTitle, listOf(entry)))
        }
        saveAll(current)
    }

    fun removeEntry(comicTitle: String, entryId: String) {
        val current = _glossaries.value.map { comic ->
            if (comic.comicTitle.equals(comicTitle, ignoreCase = true)) {
                comic.copy(entries = comic.entries.filterNot { it.id == entryId })
            } else {
                comic
            }
        }
        saveAll(current)
    }

    fun deleteComic(comicTitle: String) {
        if (comicTitle.equals("Geral", ignoreCase = true)) return
        saveAll(_glossaries.value.filterNot { it.comicTitle.equals(comicTitle, ignoreCase = true) })
    }

    private fun loadAll(): List<ComicGlossary> {
        val raw = prefs.getString(KEY_GLOSSARIES_JSON, null)
        if (raw.isNullOrBlank()) {
            return listOf(
                ComicGlossary(
                    comicTitle = "Geral",
                    entries = listOf(
                        GlossaryEntry(
                            id = "default_1",
                            originalTerm = "Sensei",
                            translatedTerm = "Sensei",
                            genderHint = GenderHint.NEUTRO,
                            keepOriginal = true
                        )
                    )
                )
            )
        }
        return runCatching {
            val root = JSONArray(raw)
            buildList {
                for (i in 0 until root.length()) {
                    val obj = root.getJSONObject(i)
                    val title = obj.optString("title", "Geral")
                    val arr = obj.optJSONArray("entries") ?: JSONArray()
                    val entries = buildList {
                        for (j in 0 until arr.length()) {
                            val e = arr.getJSONObject(j)
                            val hint = runCatching {
                                GenderHint.valueOf(e.optString("gender", GenderHint.NEUTRO.name))
                            }.getOrDefault(GenderHint.NEUTRO)
                            add(
                                GlossaryEntry(
                                    id = e.optString("id", "e_${i}_$j"),
                                    originalTerm = e.optString("orig", ""),
                                    translatedTerm = e.optString("trans", ""),
                                    genderHint = hint,
                                    keepOriginal = e.optBoolean("keep", false)
                                )
                            )
                        }
                    }
                    add(ComicGlossary(title, entries))
                }
            }
        }.getOrElse { listOf(ComicGlossary("Geral", emptyList())) }
    }

    private fun saveAll(list: List<ComicGlossary>) {
        _glossaries.value = list
        val root = JSONArray()
        for (comic in list) {
            val obj = JSONObject()
            obj.put("title", comic.comicTitle)
            val arr = JSONArray()
            for (e in comic.entries) {
                arr.put(
                    JSONObject().apply {
                        put("id", e.id)
                        put("orig", e.originalTerm)
                        put("trans", e.translatedTerm)
                        put("gender", e.genderHint.name)
                        put("keep", e.keepOriginal)
                    }
                )
            }
            obj.put("entries", arr)
            root.put(obj)
        }
        prefs.edit().putString(KEY_GLOSSARIES_JSON, root.toString()).apply()
    }

    companion object {
        private const val KEY_GLOSSARIES_JSON = "glossaries_v1"
    }
}
