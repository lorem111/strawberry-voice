package com.lorem.strawberry.auth

import android.content.Context
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.telemetry.UsageLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single owner of the short-lived Cartesia access token.
 *
 * Cartesia tokens expire (<=1h), so this refreshes them on demand via the auth
 * server's /api/cartesia-token endpoint using the opaque session token.
 *
 * Callers pass the token that just failed (if any) as [invalidToken]:
 *  - null  → normal pre-request fetch; returns a cached token if still fresh.
 *  - non-null → the token 401'd; force a refresh that must return a *different* token.
 *
 * Refreshes are mutex-serialized and coalesced: if several requests fail on the
 * same token, only the first mints a new one; the rest observe the fresh token
 * under the lock and reuse it. A refusal (over cap / blocked) clears the stored
 * token and returns null, which callers treat as "Cartesia unavailable".
 */
@Singleton
class CartesiaTokenProvider @Inject constructor(
    @ApplicationContext private val context: Context,
    private val secureStorage: SecureStorage,
    private val authService: AuthService,
    private val logger: AppLogger
) {
    private val mutex = Mutex()
    private var blockedUntilMs: Long = 0L
    private var blockedGeneration: Long = -1L

    companion object {
        private const val TAG = "CartesiaToken"
        // Refresh this far before actual expiry so a request never races the deadline.
        private const val EXPIRY_BUFFER_MS = 60_000L
        // Avoid spamming the auth server on every sentence after over_cap / blocked
        private const val REFUSAL_COOLDOWN_MS = 120_000L
    }

    /** Stored token if it is valid for at least [bufferMs] more; else null. */
    private fun tokenValidFor(bufferMs: Long): String? {
        val token = secureStorage.cartesiaToken ?: return null
        val expiresAt = secureStorage.cartesiaExpiresAtMs ?: return null
        return if (System.currentTimeMillis() < expiresAt - bufferMs) token else null
    }

    /**
     * Return a usable Cartesia token, refreshing when needed. Pass the token that
     * just returned 401 as [invalidToken] to force a refresh to a different token.
     * Returns null when none can be obtained (not signed in, over cap, refresh failed).
     */
    suspend fun getToken(invalidToken: String? = null): String? {
        val generation = secureStorage.currentAuthGeneration
        if (blockedGeneration == generation && System.currentTimeMillis() < blockedUntilMs) {
            return null
        }

        // Fast path only for non-forced fetches.
        if (invalidToken == null) tokenValidFor(EXPIRY_BUFFER_MS)?.let { return it }

        return mutex.withLock {
            val lockedGen = secureStorage.currentAuthGeneration
            if (blockedGeneration == lockedGen && System.currentTimeMillis() < blockedUntilMs) {
                return@withLock null
            }

            // Coalesce: another coroutine may have already refreshed while we waited.
            // Accept the stored token if it's fresh and isn't the one that just failed.
            val fresh = tokenValidFor(EXPIRY_BUFFER_MS)
            if (fresh != null && fresh != invalidToken) return@withLock fresh

            val session = secureStorage.sessionToken
            if (session.isNullOrBlank()) {
                logger.w(TAG, "No session token; cannot obtain Cartesia token")
                return@withLock null
            }

            fetchOrRenewSession(session, lockedGen, invalidToken)
        }
    }

    private suspend fun fetchOrRenewSession(
        session: String,
        lockedGen: Long,
        invalidToken: String?,
        allowSessionRenew: Boolean = true
    ): String? {
        return authService.refreshCartesiaToken(session).fold(
            onSuccess = { resp ->
                when {
                    resp.success && resp.cartesiaToken != null && isParseableExpiry(resp.cartesiaExpiresAt) -> {
                        secureStorage.setCartesiaCredentials(
                            resp.cartesiaToken,
                            resp.cartesiaExpiresAt,
                            expectedGeneration = lockedGen
                        )
                        if (resp.tier != null ||
                            resp.featureFlags != null ||
                            resp.proSource != null ||
                            resp.proExpiresAt != null
                        ) {
                            secureStorage.updateEntitlement(
                                tier = resp.tier,
                                proSource = resp.proSource,
                                promoCampaign = resp.promoCampaign,
                                proExpiresAt = resp.proExpiresAt,
                                featureFlags = resp.featureFlags,
                                expectedGeneration = lockedGen
                            )
                        }
                        logger.d(TAG, "Refreshed Cartesia token (usage ${resp.usage}/${resp.cap})")
                        resp.cartesiaToken
                    }
                    resp.error == "over_cap" || resp.error == "blocked" -> {
                        logger.w(TAG, "Cartesia refused: ${resp.error} (usage ${resp.usage}/${resp.cap})")
                        blockedGeneration = lockedGen
                        blockedUntilMs = System.currentTimeMillis() + REFUSAL_COOLDOWN_MS
                        secureStorage.setCartesiaCredentials(null, null, expectedGeneration = lockedGen)
                        null
                    }
                    allowSessionRenew && isSessionExpiredError(resp.error) -> {
                        logger.w(TAG, "Session expired during Cartesia refresh — attempting silent re-auth")
                        val renewedToken = trySilentSessionRenewal()
                        if (renewedToken != null) {
                            // saveAuthResponse may already include a fresh Cartesia token
                            tokenValidFor(EXPIRY_BUFFER_MS)?.takeIf { it != invalidToken }
                                ?: fetchOrRenewSession(
                                    renewedToken,
                                    secureStorage.currentAuthGeneration,
                                    invalidToken,
                                    allowSessionRenew = false
                                )
                        } else {
                            null
                        }
                    }
                    else -> {
                        logger.w(TAG, "Cartesia refresh not granted: ${resp.error}")
                        null
                    }
                }
            },
            onFailure = { ex ->
                logger.e(TAG, "Cartesia refresh failed", ex)
                if (invalidToken == null) tokenValidFor(0) else null
            }
        )
    }

    private fun isSessionExpiredError(error: String?): Boolean {
        if (error.isNullOrBlank()) return false
        val e = error.lowercase()
        return e.contains("session") || e.contains("expired") || e.contains("unauthorized")
    }

    private suspend fun trySilentSessionRenewal(): String? {
        val gen = secureStorage.currentAuthGeneration
        if (!secureStorage.isSignedIn) return null
        val expectedEmail = secureStorage.userEmail?.trim()?.lowercase() ?: return null
        val idToken = GoogleSignInManager(context).silentSignIn().getOrNull() ?: return null
        val authResp = authService.authenticate(idToken).getOrNull() ?: return null
        val respEmail = authResp.user?.email?.trim()?.lowercase()
        if (respEmail == null || respEmail != expectedEmail) {
            logger.w(TAG, "Silent renewal returned missing or mismatched account; aborting")
            return null
        }
        if (!secureStorage.saveAuthResponse(authResp, expectedGeneration = gen)) return null
        UsageLogger.setUserEmail(authResp.user?.email)
        UsageLogger.setSessionToken(secureStorage.sessionToken)
        return secureStorage.sessionToken
    }

    private fun isParseableExpiry(expiresAt: String?): Boolean {
        if (expiresAt == null) return false
        return try { java.time.Instant.parse(expiresAt); true } catch (_: Exception) { false }
    }
}
