package com.lorem.strawberry.telemetry

import android.os.Build
import com.lorem.strawberry.BuildConfig
import com.lorem.strawberry.actions.VoiceAction
import com.lorem.strawberry.auth.SecureStorage
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.settings.SettingsDataStore
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class ActivationEventRequest(
    val event: String,
    val installId: String,
    val appVersion: String,
    val sdkInt: Int,
    val oem: String,
    val tier: String,
    val utmSource: String,
    val utmMedium: String,
    val utmCampaign: String,
    val meta: Map<String, String>? = null
)

/**
 * Minimal, privacy-safe activation telemetry client.
 *
 * Strictly ZERO PII:
 * - Never sends email, conversation text, user prompts, auth tokens, or purchase tokens.
 * - Uses an anonymous local DataStore UUID (reset on reinstall) and low-cardinality metadata only.
 * - Always fire-and-forget on [Dispatchers.IO]; never blocks or crashes the UI.
 */
@Singleton
class ActivationTelemetry @Inject constructor(
    private val settingsDataStore: SettingsDataStore,
    private val secureStorage: SecureStorage,
    private val installReferrerTracker: InstallReferrerTracker,
    private val logger: AppLogger,
    private val appScope: CoroutineScope
) {
    companion object {
        private const val TAG = "ActivationTelemetry"

        const val EVENT_APP_FIRST_OPEN = "app_first_open"
        const val EVENT_APP_OPEN_RETURNING = "app_open_returning"
        const val EVENT_GUEST_PROVISION_RESULT = "guest_provision_result"
        const val EVENT_MIC_PERMISSION_RESULT = "mic_permission_result"
        const val EVENT_FIRST_TURN_COMPLETED = "first_turn_completed"
        const val EVENT_DEVICE_ACTION_COMPLETED = "device_action_completed"
        const val EVENT_SESSION_RETURNED = "session_returned"
        const val EVENT_SHORTCUT_SETUP_COMPLETED = "shortcut_setup_completed"
        const val EVENT_VOICE_NOTE_SAVED = "voice_note_saved"
        const val EVENT_WIDGET_PINNED = "widget_pinned"
        const val EVENT_CAR_BT_NOTIFICATION_TAPPED = "car_bt_notification_tapped"
        const val EVENT_GOOGLE_SIGN_IN_COMPLETED = "google_sign_in_completed"
        const val EVENT_PAYWALL_VIEWED = "paywall_viewed"
        const val EVENT_PURCHASE_STARTED = "purchase_started"
        const val EVENT_REVIEW_FLOW_REQUESTED = "review_flow_requested"

        private val SAFE_TOKEN = Regex("[^a-zA-Z0-9_-]")
    }

    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            })
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 8_000
            requestTimeoutMillis = 10_000
            socketTimeoutMillis = 10_000
        }
    }

    /**
     * Captures Play Install Referrer (with a short timeout) and emits `app_first_open`
     * strictly once per install.
     */
    fun trackAppFirstOpenIfNeeded(entryPoint: String = "launcher") {
        appScope.launch(Dispatchers.IO) {
            try {
                if (settingsDataStore.isFirstOpenSent()) {
                    // Opportunistically capture attribution if a previous launch had a transient Play error
                    installReferrerTracker.captureIfNeeded()
                    return@launch
                }
                val attribution = installReferrerTracker.captureIfNeeded(timeoutMs = 2_500L)
                if (!settingsDataStore.markFirstOpenSentIfNeeded()) return@launch
                val meta = buildMap {
                    put("entry_point", entryPoint)
                    attribution.placement?.let { put("placement", it) }
                }
                sendEventInternal(
                    event = EVENT_APP_FIRST_OPEN,
                    attributionOverride = attribution,
                    meta = meta
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.d(TAG, "Skipped app_first_open telemetry: ${e.message}")
            }
        }
    }

    fun trackGuestProvisionResult(status: String, errorKind: String? = null) {
        val meta = buildMap {
            put("status", status)
            if (!errorKind.isNullOrBlank()) put("error_kind", errorKind)
        }
        track(EVENT_GUEST_PROVISION_RESULT, meta)
    }

    fun trackMicPermissionResult(granted: Boolean) {
        track(
            EVENT_MIC_PERMISSION_RESULT,
            mapOf("status" to if (granted) "granted" else "denied")
        )
    }

    fun trackFirstTurnCompletedIfNeeded() {
        appScope.launch(Dispatchers.IO) {
            try {
                if (settingsDataStore.markFirstTurnSentIfNeeded()) {
                    sendEventInternal(event = EVENT_FIRST_TURN_COMPLETED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    fun trackDeviceActionCompleted(action: VoiceAction) {
        val actionType = when (action) {
            is VoiceAction.SetTimer -> "timer"
            is VoiceAction.SetAlarm -> "alarm"
            is VoiceAction.Navigate -> "navigate"
            is VoiceAction.MediaControl -> "media"
            is VoiceAction.OpenApp -> "open_app"
        }
        track(EVENT_DEVICE_ACTION_COMPLETED, mapOf("action_type" to actionType))
    }

    fun trackAppOpenReturningIfNeeded() {
        appScope.launch(Dispatchers.IO) {
            try {
                if (settingsDataStore.markReturningOpenIfNeeded()) {
                    sendEventInternal(event = EVENT_APP_OPEN_RETURNING)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    fun trackVoiceNoteSaved(durationMs: Long) {
        val bucket = when {
            durationMs < 15_000L -> "short"
            durationMs < 60_000L -> "medium"
            else -> "long"
        }
        track(EVENT_VOICE_NOTE_SAVED, mapOf("duration_bucket" to bucket))
    }

    fun trackWidgetPinned(entryPoint: String) {
        track(EVENT_WIDGET_PINNED, mapOf("entry_point" to entryPoint))
    }

    fun trackCarBtNotificationTapped(action: String) {
        track(EVENT_CAR_BT_NOTIFICATION_TAPPED, mapOf("action" to action))
    }

    fun trackSessionReturnedIfNeeded() {
        appScope.launch(Dispatchers.IO) {
            try {
                if (settingsDataStore.markSessionReturnedIfNeeded()) {
                    sendEventInternal(event = EVENT_SESSION_RETURNED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    fun trackShortcutSetupCompleted(entryPoint: String) {
        track(EVENT_SHORTCUT_SETUP_COMPLETED, mapOf("entry_point" to entryPoint))
    }

    fun trackGoogleSignInCompleted() {
        track(EVENT_GOOGLE_SIGN_IN_COMPLETED)
    }

    fun trackPaywallViewed() {
        track(EVENT_PAYWALL_VIEWED)
    }

    fun trackPurchaseStarted(planId: String) {
        track(EVENT_PURCHASE_STARTED, mapOf("plan" to planId))
    }

    fun trackReviewFlowRequested() {
        track(EVENT_REVIEW_FLOW_REQUESTED)
    }

    fun track(event: String, meta: Map<String, String>? = null) {
        appScope.launch(Dispatchers.IO) {
            try {
                sendEventInternal(event = event, meta = meta)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun sendEventInternal(
        event: String,
        attributionOverride: InstallAttribution? = null,
        meta: Map<String, String>? = null
    ) {
        val installId = settingsDataStore.getOrCreateTelemetryInstallId()
        val stored = if (attributionOverride == null) {
            settingsDataStore.getStoredAttribution()
        } else null

        val sanitizedMeta = meta
            ?.entries
            ?.mapNotNull { (k, v) ->
                val cleanK = k.replace(SAFE_TOKEN, "").take(32)
                val cleanV = v.replace(SAFE_TOKEN, "").take(48)
                if (cleanK.isNotEmpty() && cleanV.isNotEmpty()) cleanK to cleanV else null
            }
            ?.toMap()
            ?.takeIf { it.isNotEmpty() }

        val payload = ActivationEventRequest(
            event = event.replace(SAFE_TOKEN, "").take(48),
            installId = installId,
            appVersion = BuildConfig.VERSION_NAME,
            sdkInt = Build.VERSION.SDK_INT,
            oem = (Build.MANUFACTURER ?: "unknown").trim().take(32).ifBlank { "unknown" },
            tier = currentTier(),
            utmSource = attributionOverride?.utmSource ?: stored?.utmSource ?: InstallReferrerParser.DEFAULT_SOURCE,
            utmMedium = attributionOverride?.utmMedium ?: stored?.utmMedium ?: InstallReferrerParser.DEFAULT_MEDIUM,
            utmCampaign = attributionOverride?.utmCampaign ?: stored?.utmCampaign ?: InstallReferrerParser.DEFAULT_CAMPAIGN,
            meta = sanitizedMeta
        )

        val response = client.post("${BuildConfig.AUTH_SERVER_URL}/api/events") {
            contentType(ContentType.Application.Json)
            setBody(payload)
        }
        if (response.status.isSuccess()) {
            logger.d(TAG, "Sent telemetry event: ${payload.event}")
        } else {
            logger.d(TAG, "Telemetry event ${payload.event} ignored: HTTP ${response.status.value}")
        }
    }

    private fun currentTier(): String = when {
        !secureStorage.isSignedIn -> "guest"
        secureStorage.isPro -> if (secureStorage.hasFeatureFlag("promo")) "promo" else "pro"
        else -> "free"
    }
}
