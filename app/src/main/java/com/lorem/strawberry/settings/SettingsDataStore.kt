package com.lorem.strawberry.settings

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.lorem.strawberry.tts.CartesiaVoices
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Versioned settings schema. Bump [CURRENT_SETTINGS_VERSION] and add a step to
 * [SettingsMigration.migrate] whenever a key is renamed or its values change shape —
 * users then upgrade in place instead of silently losing settings.
 */
const val CURRENT_SETTINGS_VERSION = 1
private val SETTINGS_VERSION = intPreferencesKey("settings_version")

object SettingsMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        (currentData[SETTINGS_VERSION] ?: 0) < CURRENT_SETTINGS_VERSION

    override suspend fun migrate(currentData: Preferences): Preferences {
        val prefs = currentData.toMutablePreferences()
        var version = prefs[SETTINGS_VERSION] ?: 0
        while (version < CURRENT_SETTINGS_VERSION) {
            when (version) {
                // v0 -> v1: stamp the schema version; keys already match the v1 layout.
                // Future steps transform keys here, e.g.:
                // 1 -> prefs[NEW_KEY] = prefs[OLD_KEY] ...; prefs.remove(OLD_KEY)
                0 -> Unit
            }
            version++
        }
        prefs[SETTINGS_VERSION] = version
        return prefs.toPreferences()
    }

    override suspend fun cleanUp() {}
}

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "settings",
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
    produceMigrations = { listOf(SettingsMigration) }
)

@Singleton
class SettingsDataStore @Inject constructor(
    @ApplicationContext private val context: Context
) {

    private object Keys {
        val OPENROUTER_API_KEY = stringPreferencesKey("openrouter_api_key")
        val GOOGLE_CLOUD_API_KEY = stringPreferencesKey("google_cloud_api_key")
        val LLM_MODEL = stringPreferencesKey("llm_model")
        val TTS_ENGINE = stringPreferencesKey("tts_engine")
        val CARTESIA_VOICE = stringPreferencesKey("cartesia_voice")
        val SPEECH_RATE = floatPreferencesKey("speech_rate")
        val CONTINUOUS_LISTENING = booleanPreferencesKey("continuous_listening")
        val CAR_MODE = booleanPreferencesKey("car_mode")
        val GEMINI_SEARCH = booleanPreferencesKey("gemini_search")
        val BARGE_IN = booleanPreferencesKey("barge_in")
        val COMPLETED_TURNS = intPreferencesKey("completed_turns")
        val LAST_REVIEW_PROMPT_MS = longPreferencesKey("last_review_prompt_ms")
        val ACTIVE_DAYS_COUNT = intPreferencesKey("active_days_count")
        val LAST_ACTIVE_DAY_EPOCH = longPreferencesKey("last_active_day_epoch")
        val REVIEW_PROMPT_COUNT = intPreferencesKey("review_prompt_count")
        val REFERRER_CAPTURED = booleanPreferencesKey("referrer_captured")
        val UTM_SOURCE = stringPreferencesKey("utm_source")
        val UTM_MEDIUM = stringPreferencesKey("utm_medium")
        val UTM_CAMPAIGN = stringPreferencesKey("utm_campaign")
        val TELEMETRY_INSTALL_ID = stringPreferencesKey("telemetry_install_id")
        val FIRST_OPEN_SENT = booleanPreferencesKey("telemetry_first_open_sent")
        val FIRST_TURN_SENT = booleanPreferencesKey("telemetry_first_turn_sent")
        val LAST_SESSION_RETURNED_DAY_EPOCH = longPreferencesKey("telemetry_last_session_returned_day_epoch")
        val HABIT_PROMPT_DISMISSED = booleanPreferencesKey("habit_prompt_dismissed")
    }

    val settings: Flow<AppSettings> = context.dataStore.data
        .catch { ex ->
            if (ex is IOException) emit(emptyPreferences()) else throw ex
        }
        .map { prefs ->
        AppSettings(
            openRouterApiKey = prefs[Keys.OPENROUTER_API_KEY] ?: "",
            googleCloudApiKey = prefs[Keys.GOOGLE_CLOUD_API_KEY] ?: "",
            llmModel = prefs[Keys.LLM_MODEL] ?: LlmModelId.GUEST_FREE,
            // Migrate users off the removed Chirp engine onto the default.
            ttsEngine = (prefs[Keys.TTS_ENGINE] ?: TtsEngineId.CARTESIA)
                .let { if (it == "chirp") TtsEngineId.CARTESIA else it },
            cartesiaVoice = CartesiaVoices.resolveValid(prefs[Keys.CARTESIA_VOICE]),
            speechRate = (prefs[Keys.SPEECH_RATE] ?: 1.0f).coerceIn(0.75f, 1.5f),
            continuousListening = prefs[Keys.CONTINUOUS_LISTENING] ?: false,
            carMode = prefs[Keys.CAR_MODE] ?: false,
            geminiSearch = prefs[Keys.GEMINI_SEARCH] ?: false,
            bargeIn = prefs[Keys.BARGE_IN] ?: false
        )
    }

    suspend fun updateOpenRouterApiKey(key: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.OPENROUTER_API_KEY] = key
        }
    }

    suspend fun updateGoogleCloudApiKey(key: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.GOOGLE_CLOUD_API_KEY] = key
        }
    }

    suspend fun updateLlmModel(model: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.LLM_MODEL] = model
        }
    }

    suspend fun updateTtsEngine(engine: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.TTS_ENGINE] = engine
        }
    }

    suspend fun updateCartesiaVoice(voice: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.CARTESIA_VOICE] = voice
        }
    }

    suspend fun updateSpeechRate(rate: Float) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SPEECH_RATE] = rate.coerceIn(0.75f, 1.5f)
        }
    }

    data class ReviewEngagementStats(
        val completedTurns: Int,
        val distinctActiveDays: Int,
        val lastPromptMs: Long,
        val promptCount: Int
    )

    suspend fun incrementCompletedTurns(todayEpochDay: Long = java.time.LocalDate.now().toEpochDay()): ReviewEngagementStats {
        var result = ReviewEngagementStats(0, 0, 0L, 0)
        context.dataStore.edit { prefs ->
            val nextTurns = (prefs[Keys.COMPLETED_TURNS] ?: 0) + 1
            prefs[Keys.COMPLETED_TURNS] = nextTurns

            val prevDay = prefs[Keys.LAST_ACTIVE_DAY_EPOCH] ?: Long.MIN_VALUE
            val prevDaysCount = prefs[Keys.ACTIVE_DAYS_COUNT] ?: 0
            val nextDaysCount = if (prevDay != todayEpochDay) {
                prefs[Keys.LAST_ACTIVE_DAY_EPOCH] = todayEpochDay
                val updated = prevDaysCount + 1
                prefs[Keys.ACTIVE_DAYS_COUNT] = updated
                updated
            } else {
                prevDaysCount.coerceAtLeast(1)
            }

            result = ReviewEngagementStats(
                completedTurns = nextTurns,
                distinctActiveDays = nextDaysCount,
                lastPromptMs = prefs[Keys.LAST_REVIEW_PROMPT_MS] ?: 0L,
                promptCount = prefs[Keys.REVIEW_PROMPT_COUNT] ?: 0
            )
        }
        return result
    }

    suspend fun getReviewStats(): ReviewEngagementStats {
        val prefs = context.dataStore.data.first()
        return ReviewEngagementStats(
            completedTurns = prefs[Keys.COMPLETED_TURNS] ?: 0,
            distinctActiveDays = prefs[Keys.ACTIVE_DAYS_COUNT] ?: 0,
            lastPromptMs = prefs[Keys.LAST_REVIEW_PROMPT_MS] ?: 0L,
            promptCount = prefs[Keys.REVIEW_PROMPT_COUNT] ?: 0
        )
    }

    suspend fun markReviewPrompted(nowMs: Long = System.currentTimeMillis()) {
        context.dataStore.edit { prefs ->
            prefs[Keys.LAST_REVIEW_PROMPT_MS] = nowMs
            prefs[Keys.REVIEW_PROMPT_COUNT] = (prefs[Keys.REVIEW_PROMPT_COUNT] ?: 0) + 1
        }
    }

    suspend fun updateContinuousListening(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.CONTINUOUS_LISTENING] = enabled
        }
    }

    suspend fun updateCarMode(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.CAR_MODE] = enabled
        }
    }

    suspend fun updateGeminiSearch(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.GEMINI_SEARCH] = enabled
        }
    }

    suspend fun updateBargeIn(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.BARGE_IN] = enabled
        }
    }

    /** True once the user has completed at least 2 turns, is not in Car Mode, and hasn't dismissed/completed setup. */
    val showHabitPrompt: Flow<Boolean> = context.dataStore.data
        .catch { ex ->
            if (ex is IOException) emit(emptyPreferences()) else throw ex
        }
        .map { prefs ->
            val turns = prefs[Keys.COMPLETED_TURNS] ?: 0
            val carMode = prefs[Keys.CAR_MODE] ?: false
            val dismissed = prefs[Keys.HABIT_PROMPT_DISMISSED] ?: false
            turns >= 2 && !carMode && !dismissed
        }

    suspend fun dismissHabitPrompt() {
        context.dataStore.edit { prefs ->
            prefs[Keys.HABIT_PROMPT_DISMISSED] = true
        }
    }

    data class StoredAttribution(
        val captured: Boolean,
        val utmSource: String,
        val utmMedium: String,
        val utmCampaign: String
    )

    suspend fun getStoredAttribution(): StoredAttribution {
        val prefs = context.dataStore.data
            .catch { ex -> if (ex is IOException) emit(emptyPreferences()) else throw ex }
            .first()
        return StoredAttribution(
            captured = prefs[Keys.REFERRER_CAPTURED] ?: false,
            utmSource = prefs[Keys.UTM_SOURCE] ?: "organic",
            utmMedium = prefs[Keys.UTM_MEDIUM] ?: "unknown",
            utmCampaign = prefs[Keys.UTM_CAMPAIGN] ?: "unknown"
        )
    }

    suspend fun saveInstallAttribution(
        utmSource: String,
        utmMedium: String,
        utmCampaign: String
    ) {
        context.dataStore.edit { prefs ->
            if (prefs[Keys.REFERRER_CAPTURED] == true) return@edit
            prefs[Keys.REFERRER_CAPTURED] = true
            prefs[Keys.UTM_SOURCE] = utmSource
            prefs[Keys.UTM_MEDIUM] = utmMedium
            prefs[Keys.UTM_CAMPAIGN] = utmCampaign
        }
    }

    /** Local random UUID stored in DataStore for privacy-safe activation telemetry (reset on reinstall). */
    suspend fun getOrCreateTelemetryInstallId(): String {
        var resolved = ""
        context.dataStore.edit { prefs ->
            val existing = prefs[Keys.TELEMETRY_INSTALL_ID]
            if (!existing.isNullOrBlank()) {
                resolved = existing
            } else {
                val created = java.util.UUID.randomUUID().toString()
                prefs[Keys.TELEMETRY_INSTALL_ID] = created
                resolved = created
            }
        }
        return resolved
    }

    suspend fun markFirstOpenSentIfNeeded(): Boolean {
        var shouldSend = false
        context.dataStore.edit { prefs ->
            if (prefs[Keys.FIRST_OPEN_SENT] != true) {
                prefs[Keys.FIRST_OPEN_SENT] = true
                shouldSend = true
            }
        }
        return shouldSend
    }

    suspend fun isFirstOpenSent(): Boolean {
        val prefs = context.dataStore.data
            .catch { ex -> if (ex is IOException) emit(emptyPreferences()) else throw ex }
            .first()
        return prefs[Keys.FIRST_OPEN_SENT] ?: false
    }

    suspend fun markFirstTurnSentIfNeeded(): Boolean {
        var shouldSend = false
        context.dataStore.edit { prefs ->
            if (prefs[Keys.FIRST_TURN_SENT] != true) {
                prefs[Keys.FIRST_TURN_SENT] = true
                shouldSend = true
            }
        }
        return shouldSend
    }

    suspend fun markSessionReturnedIfNeeded(
        todayEpochDay: Long = java.time.LocalDate.now().toEpochDay()
    ): Boolean {
        var shouldSend = false
        context.dataStore.edit { prefs ->
            val lastDay = prefs[Keys.LAST_SESSION_RETURNED_DAY_EPOCH] ?: Long.MIN_VALUE
            if (lastDay != todayEpochDay) {
                prefs[Keys.LAST_SESSION_RETURNED_DAY_EPOCH] = todayEpochDay
                shouldSend = true
            }
        }
        return shouldSend
    }
}
