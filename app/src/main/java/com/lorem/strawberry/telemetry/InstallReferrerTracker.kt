package com.lorem.strawberry.telemetry

import android.content.Context
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.settings.SettingsDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URLDecoder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

data class InstallAttribution(
    val utmSource: String = InstallReferrerParser.DEFAULT_SOURCE,
    val utmMedium: String = InstallReferrerParser.DEFAULT_MEDIUM,
    val utmCampaign: String = InstallReferrerParser.DEFAULT_CAMPAIGN,
    val placement: String? = null
)

/**
 * Pure, unit-testable parser for Google Play Install Referrer query strings.
 * Extracts UTM parameters + optional landing_page / placement and sanitizes every
 * token to `[a-zA-Z0-9_-]{1,48}`, defaulting to `"organic"` / `"unknown"` when absent.
 */
object InstallReferrerParser {
    const val DEFAULT_SOURCE = "organic"
    const val DEFAULT_MEDIUM = "unknown"
    const val DEFAULT_CAMPAIGN = "unknown"
    const val MAX_VALUE_LENGTH = 48

    private val WHITESPACE = Regex("\\s+")
    private val DISALLOWED_CHARS = Regex("[^a-zA-Z0-9_-]")

    fun parse(rawReferrer: String?): InstallAttribution {
        if (rawReferrer.isNullOrBlank()) {
            return InstallAttribution()
        }

        val query = rawReferrer.trim().removePrefix("?")
        if (query.isEmpty()) {
            return InstallAttribution()
        }

        val params = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val eqIdx = pair.indexOf('=')
            if (eqIdx <= 0) continue
            val key = decodeSafely(pair.substring(0, eqIdx)).trim().lowercase()
            if (key.isEmpty() || params.containsKey(key)) continue
            val value = pair.substring(eqIdx + 1)
            val sanitized = sanitizeValue(value)
            if (sanitized != null) {
                params[key] = sanitized
            }
        }

        val source = params["utm_source"] ?: DEFAULT_SOURCE
        val medium = params["utm_medium"] ?: DEFAULT_MEDIUM
        val campaign = params["utm_campaign"] ?: DEFAULT_CAMPAIGN
        val placement = params["landing_page"] ?: params["placement"]

        return InstallAttribution(
            utmSource = source,
            utmMedium = medium,
            utmCampaign = campaign,
            placement = placement
        )
    }

    internal fun sanitizeValue(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val decoded = decodeSafely(raw).trim()
        if (decoded.isEmpty() ||
            decoded.equals("(not set)", ignoreCase = true) ||
            decoded.equals("(none)", ignoreCase = true) ||
            decoded.equals("none", ignoreCase = true)
        ) {
            return null
        }
        val cleaned = decoded
            .replace(WHITESPACE, "_")
            .replace(DISALLOWED_CHARS, "")
            .take(MAX_VALUE_LENGTH)
        if (cleaned.isEmpty() || cleaned.none { it.isLetterOrDigit() }) {
            return null
        }
        return cleaned
    }

    private fun decodeSafely(raw: String): String = try {
        URLDecoder.decode(raw, "UTF-8")
    } catch (_: Exception) {
        raw
    }
}

/**
 * Captures Google Play Install Referrer attribution once per install and persists it in
 * [SettingsDataStore]. Always bounded by a short timeout and never crashes on devices
 * without Play Services.
 */
@Singleton
class InstallReferrerTracker @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settingsDataStore: SettingsDataStore,
    private val logger: AppLogger
) {
    companion object {
        private const val TAG = "InstallReferrerTracker"
        private const val DEFAULT_TIMEOUT_MS = 2_500L
    }

    suspend fun captureIfNeeded(timeoutMs: Long = DEFAULT_TIMEOUT_MS): InstallAttribution {
        val stored = settingsDataStore.getStoredAttribution()
        if (stored.captured) {
            return InstallAttribution(
                utmSource = stored.utmSource,
                utmMedium = stored.utmMedium,
                utmCampaign = stored.utmCampaign
            )
        }

        val fetched = try {
            withTimeoutOrNull(timeoutMs) { fetchFromPlayStore() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.d(TAG, "Install referrer fetch skipped: ${e.message}")
            null
        }

        if (fetched != null) {
            settingsDataStore.saveInstallAttribution(
                utmSource = fetched.attribution.utmSource,
                utmMedium = fetched.attribution.utmMedium,
                utmCampaign = fetched.attribution.utmCampaign
            )
            return fetched.attribution
        }

        return InstallAttribution(
            utmSource = stored.utmSource,
            utmMedium = stored.utmMedium,
            utmCampaign = stored.utmCampaign
        )
    }

    private data class FetchOutcome(
        val attribution: InstallAttribution,
        val terminal: Boolean
    )

    private suspend fun fetchFromPlayStore(): FetchOutcome? = suspendCancellableCoroutine { cont ->
        val client = try {
            InstallReferrerClient.newBuilder(context).build()
        } catch (e: Exception) {
            logger.d(TAG, "InstallReferrerClient unavailable: ${e.message}")
            if (cont.isActive) cont.resume(FetchOutcome(InstallAttribution(), terminal = true))
            return@suspendCancellableCoroutine
        }

        fun finish(outcome: FetchOutcome?) {
            runCatching { client.endConnection() }
            if (cont.isActive) cont.resume(outcome)
        }

        cont.invokeOnCancellation {
            runCatching { client.endConnection() }
        }

        try {
            client.startConnection(object : InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(responseCode: Int) {
                    when (responseCode) {
                        InstallReferrerClient.InstallReferrerResponse.OK -> {
                            val raw = runCatching { client.installReferrer?.installReferrer }.getOrNull()
                            val parsed = InstallReferrerParser.parse(raw)
                            logger.d(
                                TAG,
                                "Captured install attribution (source=${parsed.utmSource}, medium=${parsed.utmMedium})"
                            )
                            finish(FetchOutcome(parsed, terminal = true))
                        }
                        InstallReferrerClient.InstallReferrerResponse.FEATURE_NOT_SUPPORTED,
                        InstallReferrerClient.InstallReferrerResponse.DEVELOPER_ERROR,
                        InstallReferrerClient.InstallReferrerResponse.PERMISSION_ERROR -> {
                            logger.d(TAG, "Install referrer unsupported ($responseCode); defaulting to organic")
                            finish(FetchOutcome(InstallAttribution(), terminal = true))
                        }
                        else -> {
                            // Transient (e.g. SERVICE_UNAVAILABLE): return null so next launch can retry
                            logger.d(TAG, "Install referrer transiently unavailable ($responseCode)")
                            finish(null)
                        }
                    }
                }

                override fun onInstallReferrerServiceDisconnected() {
                    finish(null)
                }
            })
        } catch (e: Exception) {
            logger.d(TAG, "Install referrer connection failed: ${e.message}")
            finish(null)
        }
    }
}
