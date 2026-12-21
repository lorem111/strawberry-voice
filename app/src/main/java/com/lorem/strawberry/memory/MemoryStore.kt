package com.lorem.strawberry.memory

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private val Context.memoryDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "personal_memory",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

interface MemoryRepository {
    val memories: StateFlow<List<String>>
    suspend fun addMemory(fact: String): Boolean
    suspend fun removeMemory(fact: String)
    suspend fun clearAll()
}

/**
 * Lightweight, transparent local Personal Memory store.
 * Users can say "Remember that I'm vegetarian" or manage facts directly in Settings.
 */
@Singleton
class MemoryStore @Inject constructor(
    @ApplicationContext private val context: Context,
    appScope: CoroutineScope
) : MemoryRepository {

    companion object {
        private const val MAX_MEMORIES = 30
        private val KEY_MEMORIES_JSON = stringPreferencesKey("memories_json")
        private val MEMORY_TAG = Regex("\\[MEMORY:([^\\]]+)]", RegexOption.IGNORE_CASE)
        private val REMEMBER_PHRASE = Regex(
            """^(?:please\s+)?remember\s+that\s+(.+)$""",
            RegexOption.IGNORE_CASE
        )

        /** Extracts `[MEMORY:...]` tags from an assistant reply and returns cleaned text + extracted facts. */
        fun extractMemoryTags(rawText: String): Pair<String, List<String>> {
            val facts = mutableListOf<String>()
            val cleaned = MEMORY_TAG.replace(rawText) { m ->
                val fact = m.groupValues[1].trim()
                if (fact.length in 3..160) facts += fact
                ""
            }.replace(Regex("\n{3,}"), "\n\n").trim()
            return cleaned to facts
        }

        /** Strips partial/complete `[MEMORY:...]` tags during live streaming so raw tags never flash. */
        fun stripForStreaming(text: String): String {
            val withoutComplete = MEMORY_TAG.replace(text, "")
            val partialIdx = withoutComplete.lastIndexOf('[')
            if (partialIdx >= 0 && withoutComplete.indexOf(']', partialIdx) == -1) {
                val tail = withoutComplete.substring(partialIdx).uppercase()
                if (tail.startsWith("[MEMORY:") || "[MEMORY:".startsWith(tail)) {
                    return withoutComplete.substring(0, partialIdx).trimEnd()
                }
            }
            return withoutComplete.trimEnd()
        }

        /** Direct explicit "Remember that ..." user command extractor (ignores questions). */
        fun extractExplicitRemember(userText: String): String? {
            val trimmed = userText.trim()
            if (trimmed.endsWith("?")) return null
            val m = REMEMBER_PHRASE.matchEntire(trimmed.trimEnd('.', '!')) ?: return null
            val fact = m.groupValues[1].trim()
            return fact.takeIf { it.length in 3..160 }
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    override val memories: StateFlow<List<String>> = context.memoryDataStore.data
        .catch { ex -> if (ex is IOException) emit(emptyPreferences()) else throw ex }
        .map { prefs ->
            val raw = prefs[KEY_MEMORIES_JSON] ?: return@map emptyList()
            runCatching { json.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())
        }
        .stateIn(appScope, SharingStarted.Eagerly, emptyList())

    override suspend fun addMemory(fact: String): Boolean {
        val clean = fact.trim().replace(Regex("\\s+"), " ")
        if (clean.length < 3 || clean.length > 160) return false
        var added = false
        context.memoryDataStore.edit { prefs ->
            val current = prefs[KEY_MEMORIES_JSON]?.let {
                runCatching { json.decodeFromString<List<String>>(it) }.getOrDefault(emptyList())
            } ?: emptyList()
            if (current.none { it.equals(clean, ignoreCase = true) }) {
                val updated = (listOf(clean) + current).take(MAX_MEMORIES)
                prefs[KEY_MEMORIES_JSON] = json.encodeToString(updated)
                added = true
            }
        }
        return added
    }

    override suspend fun removeMemory(fact: String) {
        context.memoryDataStore.edit { prefs ->
            val current = prefs[KEY_MEMORIES_JSON]?.let {
                runCatching { json.decodeFromString<List<String>>(it) }.getOrDefault(emptyList())
            } ?: emptyList()
            val updated = current.filterNot { it == fact }
            prefs[KEY_MEMORIES_JSON] = json.encodeToString(updated)
        }
    }

    override suspend fun clearAll() {
        context.memoryDataStore.edit { prefs ->
            prefs.remove(KEY_MEMORIES_JSON)
        }
    }
}
