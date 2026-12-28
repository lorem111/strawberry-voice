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

/**
 * Pure, unit-testable gating policy for the default-assistant habit prompt.
 * Shown only to genuinely engaged returning users (6+ turns across 2+ sessions),
 * never in Car Mode, never after dismissal, and never when already default assistant.
 */
object HabitPromptPolicy {
    const val MIN_COMPLETED_TURNS = 6
    const val MIN_SESSIONS = 2

    fun shouldShow(
        completedTurns: Int,
        sessionsCount: Int,
        isCarMode: Boolean,
        isDismissed: Boolean,
        isDefaultAssistant: Boolean = false
    ): Boolean {
        return completedTurns >= MIN_COMPLETED_TURNS &&
            sessionsCount >= MIN_SESSIONS &&
            !isCarMode &&
            !isDismissed &&
            !isDefaultAssistant
    }
}

/**
 * Pure, unit-testable Day-2+ returning open policy (deduped once per UTC day).
 */
object ReturningOpenPolicy {
    fun shouldEmitReturningOpen(
        firstOpenDayEpoch: Long?,
        lastReturningOpenDayEpoch: Long?,
        todayEpochDay: Long
    ): Boolean {
        if (firstOpenDayEpoch == null) return false
        if (todayEpochDay <= firstOpenDayEpoch) return false
        return lastReturningOpenDayEpoch != todayEpochDay
    }
}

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
        val VOICE_FOLLOW_UP_LOOP = booleanPreferencesKey("voice_follow_up_loop")
        val CONTINUOUS_LISTENING = booleanPreferencesKey("continuous_listening")
        val CAR_MODE = booleanPreferencesKey("car_mode")
        val CAR_BLUETOOTH_PROMPT = booleanPreferencesKey("car_bluetooth_prompt")
        val CAR_BT_DEVICE_NAME = stringPreferencesKey("car_bt_device_name")
        val CAR_BT_LAST_NOTIFY_MS = longPreferencesKey("car_bt_last_notify_ms")
        val GEMINI_SEARCH = booleanPreferencesKey("gemini_search")
        val WEB_SEARCH_USER_OVERRIDDEN = booleanPreferencesKey("web_search_user_overridden")
        val BARGE_IN = booleanPreferencesKey("barge_in")
        val SPEAK_TYPED_REPLIES = booleanPreferencesKey("speak_typed_replies")
        val COMPLETED_TURNS = intPreferencesKey("completed_turns")
        val HABIT_SESSIONS_COUNT = intPreferencesKey("habit_sessions_count")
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
        val FIRST_OPEN_DAY_EPOCH = longPreferencesKey("telemetry_first_open_day_epoch")
        val LAST_RETURNING_OPEN_DAY_EPOCH = longPreferencesKey("telemetry_last_returning_open_day_epoch")
        val FIRST_TURN_SENT = booleanPreferencesKey("telemetry_first_turn_sent")
        val LAST_SESSION_RETURNED_DAY_EPOCH = longPreferencesKey("telemetry_last_session_returned_day_epoch")
        val HABIT_PROMPT_DISMISSED = booleanPreferencesKey("habit_prompt_dismissed")
    }

    val settings: Flow<AppSettings> = context.dataStore.data
        .catch { ex ->
            if (ex is IOException) emit(emptyPreferences()) else throw ex
        }
        .map { prefs ->
        val carModeEnabled = prefs[Keys.CAR_MODE] ?: false
        AppSettings(
            openRouterApiKey = prefs[Keys.OPENROUTER_API_KEY] ?: "",
            googleCloudApiKey = prefs[Keys.GOOGLE_CLOUD_API_KEY] ?: "",
            llmModel = prefs[Keys.LLM_MODEL] ?: LlmModelId.GUEST_FREE,
            // Migrate users off the removed Chirp engine onto the default.
            ttsEngine = (prefs[Keys.TTS_ENGINE] ?: TtsEngineId.CARTESIA)
                .let { if (it == "chirp") TtsEngineId.CARTESIA else it },
            cartesiaVoice = CartesiaVoices.resolveValid(prefs[Keys.CARTESIA_VOICE]),
            speechRate = (prefs[Keys.SPEECH_RATE] ?: 1.0f).coerceIn(0.75f, 1.5f),
            voiceFollowUpLoop = prefs[Keys.VOICE_FOLLOW_UP_LOOP] ?: true,
            continuousListening = prefs[Keys.CONTINUOUS_LISTENING] ?: false,
            carMode = carModeEnabled,
            carBluetoothPrompt = prefs[Keys.CAR_BLUETOOTH_PROMPT] ?: carModeEnabled,
            carBluetoothDeviceName = prefs[Keys.CAR_BT_DEVICE_NAME] ?: "",
            geminiSearch = prefs[Keys.GEMINI_SEARCH] ?: false,
            webSearchUserOverridden = prefs[Keys.WEB_SEARCH_USER_OVERRIDDEN] ?: false,
            bargeIn = prefs[Keys.BARGE_IN] ?: false,
            speakTypedReplies = prefs[Keys.SPEAK_TYPED_REPLIES] ?: false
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

    suspend fun updateVoiceFollowUpLoop(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.VOICE_FOLLOW_UP_LOOP] = enabled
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

    suspend fun updateCarBluetoothPrompt(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.CAR_BLUETOOTH_PROMPT] = enabled
        }
    }

    data class CarBluetoothPromptState(
        val enabled: Boolean,
        val savedDeviceName: String,
        val lastNotifyMs: Long
    )

    suspend fun getCarBluetoothPromptState(): CarBluetoothPromptState {
        val prefs = context.dataStore.data
            .catch { ex -> if (ex is IOException) emit(emptyPreferences()) else throw ex }
            .first()
        val carMode = prefs[Keys.CAR_MODE] ?: false
        return CarBluetoothPromptState(
            enabled = prefs[Keys.CAR_BLUETOOTH_PROMPT] ?: carMode,
            savedDeviceName = prefs[Keys.CAR_BT_DEVICE_NAME] ?: "",
            lastNotifyMs = prefs[Keys.CAR_BT_LAST_NOTIFY_MS] ?: 0L
        )
    }

    suspend fun recordCarBluetoothPromptShown(nowMs: Long = System.currentTimeMillis()) {
        context.dataStore.edit { prefs ->
            prefs[Keys.CAR_BT_LAST_NOTIFY_MS] = nowMs
        }
    }

    suspend fun updateGeminiSearch(enabled: Boolean, userInitiated: Boolean = true) {
        context.dataStore.edit { prefs ->
            prefs[Keys.GEMINI_SEARCH] = enabled
            if (userInitiated) {
                prefs[Keys.WEB_SEARCH_USER_OVERRIDDEN] = true
            }
        }
    }

    /**
     * Auto-enables Live Web Search when a user gains Pro (`gemini-search` flag) unless
     * they previously turned it off manually in Settings.
     */
    suspend fun enableWebSearchIfNotOverridden(): Boolean {
        var changed = false
        context.dataStore.edit { prefs ->
            val overridden = prefs[Keys.WEB_SEARCH_USER_OVERRIDDEN] ?: false
            if (!overridden && prefs[Keys.GEMINI_SEARCH] != true) {
                prefs[Keys.GEMINI_SEARCH] = true
                changed = true
            }
        }
        return changed
    }

    suspend fun resetWebSearchForSignOut() {
        context.dataStore.edit { prefs ->
            prefs[Keys.GEMINI_SEARCH] = false
            prefs[Keys.WEB_SEARCH_USER_OVERRIDDEN] = false
        }
    }

    suspend fun updateBargeIn(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.BARGE_IN] = enabled
        }
    }

    suspend fun updateSpeakTypedReplies(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.SPEAK_TYPED_REPLIES] = enabled
        }
    }

    suspend fun recordSessionStart() {
        context.dataStore.edit { prefs ->
            prefs[Keys.HABIT_SESSIONS_COUNT] = (prefs[Keys.HABIT_SESSIONS_COUNT] ?: 0) + 1
        }
    }

    /** True once the user has completed at least 6 turns across 2+ sessions, is not in Car Mode, and hasn't dismissed setup. */
    val showHabitPrompt: Flow<Boolean> = context.dataStore.data
        .catch { ex ->
            if (ex is IOException) emit(emptyPreferences()) else throw ex
        }
        .map { prefs ->
            HabitPromptPolicy.shouldShow(
                completedTurns = prefs[Keys.COMPLETED_TURNS] ?: 0,
                sessionsCount = prefs[Keys.HABIT_SESSIONS_COUNT] ?: 0,
                isCarMode = prefs[Keys.CAR_MODE] ?: false,
                isDismissed = prefs[Keys.HABIT_PROMPT_DISMISSED] ?: false
            )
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

    suspend fun markFirstOpenSentIfNeeded(
        todayEpochDay: Long = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay()
    ): Boolean {
        var shouldSend = false
        context.dataStore.edit { prefs ->
            if (prefs[Keys.FIRST_OPEN_DAY_EPOCH] == null) {
                prefs[Keys.FIRST_OPEN_DAY_EPOCH] = todayEpochDay
            }
            if (prefs[Keys.FIRST_OPEN_SENT] != true) {
                prefs[Keys.FIRST_OPEN_SENT] = true
                shouldSend = true
            }
        }
        return shouldSend
    }

    suspend fun markReturningOpenIfNeeded(
        todayEpochDay: Long = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toEpochDay()
    ): Boolean {
        var shouldSend = false
        context.dataStore.edit { prefs ->
            var firstOpenDay = prefs[Keys.FIRST_OPEN_DAY_EPOCH]
            if (firstOpenDay == null) {
                // Backfill for upgraded v2.0.x installs that already had prior active days
                val lastActive = prefs[Keys.LAST_ACTIVE_DAY_EPOCH]
                firstOpenDay = if (prefs[Keys.FIRST_OPEN_SENT] == true && lastActive != null && lastActive < todayEpochDay) {
                    lastActive
                } else {
                    todayEpochDay
                }
                prefs[Keys.FIRST_OPEN_DAY_EPOCH] = firstOpenDay
            }
            val lastReturningDay = prefs[Keys.LAST_RETURNING_OPEN_DAY_EPOCH]
            if (ReturningOpenPolicy.shouldEmitReturningOpen(firstOpenDay, lastReturningDay, todayEpochDay)) {
                prefs[Keys.LAST_RETURNING_OPEN_DAY_EPOCH] = todayEpochDay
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
