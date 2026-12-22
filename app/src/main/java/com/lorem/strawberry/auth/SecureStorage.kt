package com.lorem.strawberry.auth

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import java.security.KeyStore
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Secure storage for sensitive API keys using EncryptedSharedPreferences.
 * Keys are encrypted using Android Keystore, with self-healing recovery if
 * keystore material is invalidated (e.g. after device transfer or OS upgrade).
 */
@Singleton
class SecureStorage internal constructor(
    private val securePrefs: SharedPreferences
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(createOrRecoverPrefs(context))

    /** Monotonically increasing counter incremented on every sign-in / sign-out transition. */
    private val authGeneration = AtomicLong(0L)
    val currentAuthGeneration: Long
        get() = authGeneration.get()

    companion object {
        private const val TAG = "SecureStorage"
        private const val PREFS_FILE_NAME = "strawberry_secure_prefs"

        private const val KEY_OPENROUTER_API_KEY = "openrouter_api_key"
        private const val KEY_CARTESIA_TOKEN = "cartesia_token"
        private const val KEY_CARTESIA_EXPIRES_AT = "cartesia_expires_at"
        private const val KEY_SESSION_TOKEN = "session_token"
        private const val KEY_SESSION_EXPIRES_AT = "session_expires_at"
        private const val KEY_GOOGLE_CLOUD_API_KEY = "google_cloud_api_key"
        private const val KEY_FEATURE_FLAGS = "feature_flags"
        private const val KEY_USER_EMAIL = "user_email"
        private const val KEY_USER_NAME = "user_name"
        private const val KEY_USER_PICTURE = "user_picture"
        private const val KEY_IS_SIGNED_IN = "is_signed_in"
        private const val KEY_IS_GUEST = "is_guest"
        private const val KEY_INSTALL_ID = "install_id"
        private const val KEY_IS_PRO = "is_pro"
        private const val KEY_PRO_EXPIRES_AT = "pro_expires_at"
        private const val KEY_PRO_SOURCE = "pro_source"
        private const val KEY_PROMO_CAMPAIGN = "promo_campaign"

        // Feature flag constants
        const val FLAG_GEMINI_SEARCH = "gemini-search"
        const val FLAG_CAR_MODE = "car-mode"
        const val FLAG_PRO = "pro"

        // Pro entitlement source constants
        const val PRO_SOURCE_PLAY = "play"
        const val PRO_SOURCE_PROMO = "promo"
        const val PRO_SOURCE_ADMIN = "admin"

        private fun createEncryptedPrefs(context: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                context,
                PREFS_FILE_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        }

        private fun createOrRecoverPrefs(context: Context): SharedPreferences {
            return try {
                createEncryptedPrefs(context)
            } catch (firstError: Throwable) {
                Log.w(TAG, "EncryptedSharedPreferences corrupted or keystore invalidated; resetting cleanly", firstError)
                runCatching { context.deleteSharedPreferences(PREFS_FILE_NAME) }
                runCatching {
                    val ks = KeyStore.getInstance("AndroidKeyStore")
                    ks.load(null)
                    if (ks.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
                        ks.deleteEntry(MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                    }
                }
                try {
                    createEncryptedPrefs(context)
                } catch (secondError: Throwable) {
                    // Absolute last-resort fallback so a broken vendor keystore never causes an infinite crash loop
                    Log.e(TAG, "Android Keystore unavailable; falling back to private SharedPreferences", secondError)
                    context.getSharedPreferences("${PREFS_FILE_NAME}_fallback", Context.MODE_PRIVATE)
                }
            }
        }
    }

    /**
     * Emits whenever any stored value changes (and once on collection start), so
     * dependents (EngineRegistry) can re-read keys after sign-in/sign-out.
     */
    val changes: Flow<Unit> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        securePrefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { securePrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    var openRouterApiKey: String?
        get() = securePrefs.getString(KEY_OPENROUTER_API_KEY, null)
        set(value) = securePrefs.edit().putString(KEY_OPENROUTER_API_KEY, value).apply()

    /** Short-lived Cartesia access token (minted server-side; refreshed via session token). */
    var cartesiaToken: String?
        get() = securePrefs.getString(KEY_CARTESIA_TOKEN, null)
        set(value) = securePrefs.edit().putString(KEY_CARTESIA_TOKEN, value).apply()

    /** ISO-8601 expiry of [cartesiaToken], as returned by the server. */
    var cartesiaExpiresAt: String?
        get() = securePrefs.getString(KEY_CARTESIA_EXPIRES_AT, null)
        set(value) = securePrefs.edit().putString(KEY_CARTESIA_EXPIRES_AT, value).apply()

    private fun parseIsoToEpochMs(raw: String?): Long? = raw?.let {
        try { OffsetDateTime.parse(it).toInstant().toEpochMilli() } catch (_: Exception) { null }
    }

    /** [cartesiaExpiresAt] parsed to epoch millis, or null if unset/unparseable. */
    val cartesiaExpiresAtMs: Long?
        get() = parseIsoToEpochMs(cartesiaExpiresAt)

    /** Write the Cartesia token and its expiry in a single commit so a reader never
     * observes a new token paired with an old expiry (or vice versa). */
    @Synchronized
    fun setCartesiaCredentials(token: String?, expiresAt: String?, expectedGeneration: Long? = null) {
        if (expectedGeneration != null && authGeneration.get() != expectedGeneration) return
        securePrefs.edit()
            .putString(KEY_CARTESIA_TOKEN, token)
            .putString(KEY_CARTESIA_EXPIRES_AT, expiresAt)
            .apply()
    }

    /** Opaque session token used to refresh Cartesia tokens and authenticate usage logs. */
    var sessionToken: String?
        get() = securePrefs.getString(KEY_SESSION_TOKEN, null)
        set(value) = securePrefs.edit().putString(KEY_SESSION_TOKEN, value).apply()

    var googleCloudApiKey: String?
        get() = securePrefs.getString(KEY_GOOGLE_CLOUD_API_KEY, null)
        set(value) = securePrefs.edit().putString(KEY_GOOGLE_CLOUD_API_KEY, value).apply()

    var featureFlags: Set<String>
        get() = securePrefs.getStringSet(KEY_FEATURE_FLAGS, emptySet()) ?: emptySet()
        set(value) = securePrefs.edit().putStringSet(KEY_FEATURE_FLAGS, value).apply()

    fun hasFeatureFlag(flag: String): Boolean = featureFlags.contains(flag)

    var userEmail: String?
        get() = securePrefs.getString(KEY_USER_EMAIL, null)
        set(value) = securePrefs.edit().putString(KEY_USER_EMAIL, value).apply()

    var userName: String?
        get() = securePrefs.getString(KEY_USER_NAME, null)
        set(value) = securePrefs.edit().putString(KEY_USER_NAME, value).apply()

    var userPicture: String?
        get() = securePrefs.getString(KEY_USER_PICTURE, null)
        set(value) = securePrefs.edit().putString(KEY_USER_PICTURE, value).apply()

    var isSignedIn: Boolean
        get() = securePrefs.getBoolean(KEY_IS_SIGNED_IN, false)
        set(value) = securePrefs.edit().putBoolean(KEY_IS_SIGNED_IN, value).apply()

    var isGuest: Boolean
        get() = securePrefs.getBoolean(KEY_IS_GUEST, false) && !isSignedIn
        set(value) = securePrefs.edit().putBoolean(KEY_IS_GUEST, value).apply()

    var isPro: Boolean
        get() {
            if (!isSignedIn) return false
            val expMs = parseIsoToEpochMs(proExpiresAt)
            if (expMs != null) {
                // Expiry timestamp is authoritative whenever present — expired Pro must never linger
                return expMs > System.currentTimeMillis() &&
                    (securePrefs.getBoolean(KEY_IS_PRO, false) || hasFeatureFlag(FLAG_PRO))
            }
            return securePrefs.getBoolean(KEY_IS_PRO, false) || hasFeatureFlag(FLAG_PRO)
        }
        set(value) = securePrefs.edit().putBoolean(KEY_IS_PRO, value).apply()

    var proExpiresAt: String?
        get() = securePrefs.getString(KEY_PRO_EXPIRES_AT, null)
        set(value) = securePrefs.edit().putString(KEY_PRO_EXPIRES_AT, value).apply()

    /** Source of Pro entitlement: "play", "promo", "admin", or null. */
    var proSource: String?
        get() = securePrefs.getString(KEY_PRO_SOURCE, null)
        set(value) = securePrefs.edit().putString(KEY_PRO_SOURCE, value).apply()

    /** Optional campaign identifier for promo Pro grants (e.g. "founding-2026"). */
    var promoCampaign: String?
        get() = securePrefs.getString(KEY_PROMO_CAMPAIGN, null)
        set(value) = securePrefs.edit().putString(KEY_PROMO_CAMPAIGN, value).apply()

    var sessionExpiresAt: String?
        get() = securePrefs.getString(KEY_SESSION_EXPIRES_AT, null)
        set(value) = securePrefs.edit().putString(KEY_SESSION_EXPIRES_AT, value).apply()

    /**
     * True when the signed-in session token is missing, has no recorded expiry (legacy install),
     * or is within [bufferMs] (default 3 days) of expiring.
     */
    fun isSessionExpiringSoon(bufferMs: Long = 3L * 24 * 60 * 60 * 1000): Boolean {
        if (!isSignedIn) return false
        if (sessionToken.isNullOrBlank()) return true
        val expMs = parseIsoToEpochMs(sessionExpiresAt) ?: return true
        return System.currentTimeMillis() >= expMs - bufferMs
    }

    /**
     * Atomically updates Pro entitlement fields from server responses (/api/me or /api/cartesia-token).
     * Guarded by [expectedGeneration] so stale in-flight requests never overwrite a newer session.
     */
    @Synchronized
    fun updateEntitlement(
        tier: String?,
        proSource: String?,
        promoCampaign: String?,
        proExpiresAt: String?,
        featureFlags: List<String>?,
        expectedGeneration: Long? = null
    ): Boolean {
        if (expectedGeneration != null && authGeneration.get() != expectedGeneration) return false
        if (!isSignedIn) return false
        val normalizedTier = tier?.trim()?.lowercase()
        val isProNow = when {
            normalizedTier == "pro" -> true
            normalizedTier == "free" -> false
            featureFlags != null -> featureFlags.contains(FLAG_PRO)
            else -> securePrefs.getBoolean(KEY_IS_PRO, false) || hasFeatureFlag(FLAG_PRO)
        }
        val normalizedSource = proSource?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normalizedCampaign = promoCampaign?.trim()?.takeIf { it.isNotEmpty() }

        val editor = securePrefs.edit()
            .putBoolean(KEY_IS_PRO, isProNow)

        if (isProNow) {
            editor.putString(KEY_PRO_EXPIRES_AT, proExpiresAt)
            if (normalizedSource != null) {
                editor.putString(KEY_PRO_SOURCE, normalizedSource)
            }
            if (normalizedCampaign != null) {
                editor.putString(KEY_PROMO_CAMPAIGN, normalizedCampaign)
            } else if (normalizedSource != null && normalizedSource != PRO_SOURCE_PROMO) {
                editor.remove(KEY_PROMO_CAMPAIGN)
            }
        } else {
            editor.remove(KEY_PRO_EXPIRES_AT)
            editor.remove(KEY_PRO_SOURCE)
            editor.remove(KEY_PROMO_CAMPAIGN)
        }

        if (featureFlags != null) {
            editor.putStringSet(KEY_FEATURE_FLAGS, featureFlags.toSet())
        } else if (!isProNow) {
            editor.putStringSet(KEY_FEATURE_FLAGS, featureFlagsSnapshotWithoutPro())
        }
        editor.apply()
        return true
    }

    @Synchronized
    fun saveProStatus(
        isPro: Boolean,
        proExpiresAt: String? = null,
        proSource: String? = null,
        promoCampaign: String? = null,
        openRouterKey: String? = null,
        cartesiaToken: String? = null,
        cartesiaExpiresAt: String? = null,
        featureFlags: List<String>? = null,
        expectedGeneration: Long? = null
    ) {
        if (expectedGeneration != null && authGeneration.get() != expectedGeneration) return
        val normalizedSource = proSource?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normalizedCampaign = promoCampaign?.trim()?.takeIf { it.isNotEmpty() }
        val editor = securePrefs.edit()
            .putBoolean(KEY_IS_PRO, isPro)
            .putString(KEY_PRO_EXPIRES_AT, if (isPro) proExpiresAt else null)
        if (isPro) {
            if (normalizedSource != null) {
                editor.putString(KEY_PRO_SOURCE, normalizedSource)
            }
            if (normalizedCampaign != null) {
                editor.putString(KEY_PROMO_CAMPAIGN, normalizedCampaign)
            } else if (normalizedSource != null && normalizedSource != PRO_SOURCE_PROMO) {
                editor.remove(KEY_PROMO_CAMPAIGN)
            }
        } else {
            editor.remove(KEY_PRO_SOURCE)
            editor.remove(KEY_PROMO_CAMPAIGN)
        }
        if (!openRouterKey.isNullOrBlank()) {
            editor.putString(KEY_OPENROUTER_API_KEY, openRouterKey)
        }
        if (!cartesiaToken.isNullOrBlank() && !cartesiaExpiresAt.isNullOrBlank()) {
            editor.putString(KEY_CARTESIA_TOKEN, cartesiaToken)
            editor.putString(KEY_CARTESIA_EXPIRES_AT, cartesiaExpiresAt)
        }
        if (featureFlags != null) {
            editor.putStringSet(KEY_FEATURE_FLAGS, featureFlags.toSet())
        } else if (!isPro) {
            // Strip derived Pro flags on downgrade so stale flags never override expiry
            val stripped = featureFlagsSnapshotWithoutPro()
            editor.putStringSet(KEY_FEATURE_FLAGS, stripped)
        }
        editor.apply()
    }

    private fun featureFlagsSnapshotWithoutPro(): Set<String> {
        return featureFlags.filterNot { it == FLAG_PRO || it == FLAG_GEMINI_SEARCH }.toSet()
    }

    /** Stable random UUID for this app install, used only to provision a free Guest Mode key. */
    fun getOrCreateInstallId(): String {
        val existing = securePrefs.getString(KEY_INSTALL_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        securePrefs.edit().putString(KEY_INSTALL_ID, created).apply()
        return created
    }

    /**
     * Save free Guest Mode credentials. Refuses to overwrite an active signed-in session
     * or a stale auth generation (prevents late in-flight guest calls from signing the user out).
     */
    @Synchronized
    fun saveGuestCredentials(openRouterKey: String, expectedGeneration: Long? = null): Boolean {
        if (openRouterKey.isBlank()) return false
        if (isSignedIn) return false
        if (expectedGeneration != null && authGeneration.get() != expectedGeneration) return false
        securePrefs.edit()
            .putString(KEY_OPENROUTER_API_KEY, openRouterKey)
            .putBoolean(KEY_IS_GUEST, true)
            .putBoolean(KEY_IS_SIGNED_IN, false)
            .apply()
        return true
    }

    /**
     * Atomically writes the authenticated session in a single editor commit.
     * Returns false without modifying storage if [expectedGeneration] is stale or
     * [response.openRouterKey] is missing.
     */
    @Synchronized
    fun saveAuthResponse(response: AuthResponse, expectedGeneration: Long? = null): Boolean {
        if (expectedGeneration != null && authGeneration.get() != expectedGeneration) return false
        val apiKey = response.openRouterKey
        if (apiKey.isNullOrBlank()) {
            Log.e(TAG, "Refusing to save auth response with missing API key")
            return false
        }
        authGeneration.incrementAndGet()
        val isProNow = response.tier == "pro" || (response.featureFlags?.contains(FLAG_PRO) == true)
        val normalizedSource = response.proSource?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normalizedCampaign = response.promoCampaign?.trim()?.takeIf { it.isNotEmpty() }
        val editor = securePrefs.edit()
            .putString(KEY_OPENROUTER_API_KEY, apiKey)
            .putString(KEY_CARTESIA_TOKEN, response.cartesiaToken)
            .putString(KEY_CARTESIA_EXPIRES_AT, response.cartesiaExpiresAt)
            .putString(KEY_GOOGLE_CLOUD_API_KEY, response.googleCloudKey)
            .putStringSet(KEY_FEATURE_FLAGS, response.featureFlags?.toSet() ?: emptySet())
            .putBoolean(KEY_IS_GUEST, false)
            .putBoolean(KEY_IS_SIGNED_IN, true)
            .putBoolean(KEY_IS_PRO, isProNow)
            .putString(KEY_PRO_EXPIRES_AT, if (isProNow) response.proExpiresAt else null)
            .putString(KEY_PRO_SOURCE, if (isProNow) normalizedSource else null)
            .putString(KEY_PROMO_CAMPAIGN, if (isProNow) normalizedCampaign else null)

        val previousEmail = securePrefs.getString(KEY_USER_EMAIL, null)?.trim()?.lowercase()
        val newEmail = response.user?.email?.trim()?.lowercase()
        val switchingAccount = newEmail != null && previousEmail != newEmail

        // sessionToken may be absent on a partial re-auth; only preserve when staying on the same account
        val newSessionToken = response.sessionToken?.takeIf { it.isNotBlank() }
        if (newSessionToken != null) {
            editor.putString(KEY_SESSION_TOKEN, newSessionToken)
            editor.putString(KEY_SESSION_EXPIRES_AT, response.sessionExpiresAt)
        } else if (switchingAccount) {
            editor.remove(KEY_SESSION_TOKEN)
            editor.remove(KEY_SESSION_EXPIRES_AT)
        }
        response.user?.let { user ->
            editor.putString(KEY_USER_EMAIL, user.email)
            editor.putString(KEY_USER_NAME, user.name)
            editor.putString(KEY_USER_PICTURE, user.picture)
        }
        editor.apply()
        return true
    }

    @Synchronized
    fun clearAll(keepInstallId: Boolean = true) {
        authGeneration.incrementAndGet()
        val preservedInstallId = if (keepInstallId) securePrefs.getString(KEY_INSTALL_ID, null) else null
        val editor = securePrefs.edit().clear()
        if (preservedInstallId != null) {
            editor.putString(KEY_INSTALL_ID, preservedInstallId)
        }
        // Explicitly write is_signed_in=false so EncryptedSharedPreferences always notifies listeners
        editor.putBoolean(KEY_IS_SIGNED_IN, false)
        editor.putBoolean(KEY_IS_GUEST, false)
        editor.apply()
    }

    /** True when the user has completed Google Sign-In and has an API key. */
    fun hasValidCredentials(): Boolean {
        return isSignedIn && !openRouterApiKey.isNullOrEmpty()
    }

    /** True when either signed in OR provisioned for free Guest Mode. */
    fun hasAnyCredentials(): Boolean {
        return !openRouterApiKey.isNullOrBlank()
    }
}
