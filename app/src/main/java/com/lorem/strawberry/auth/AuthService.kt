package com.lorem.strawberry.auth

import com.lorem.strawberry.BuildConfig
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.okhttp.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class AuthRequest(
    val idToken: String
)

@Serializable
data class AuthUser(
    val email: String,
    val name: String = "",
    val picture: String? = null
)

@Serializable
data class AuthResponse(
    val success: Boolean,
    val openRouterKey: String? = null,
    val cartesiaToken: String? = null,      // short-lived (<=1h) Cartesia access token
    val cartesiaExpiresAt: String? = null,  // ISO-8601 expiry of the token above
    val sessionToken: String? = null,       // opaque token for refresh + usage logging
    val sessionExpiresAt: String? = null,   // ISO-8601 expiry of the session token above
    val googleCloudKey: String? = null,
    val featureFlags: List<String>? = null,
    val tier: String? = null,               // "free" | "pro"
    @SerialName("proSource") val proSource: String? = null, // "play" | "promo" | "admin"
    val promoCampaign: String? = null,
    val proExpiresAt: String? = null,       // ISO-8601 expiry when Pro
    val user: AuthUser? = null,
    val error: String? = null
)

@Serializable
data class VerifyPurchaseRequest(
    val purchaseToken: String,
    val productId: String
)

@Serializable
data class VerifyPurchaseResponse(
    val success: Boolean,
    val tier: String = "free",
    @SerialName("proSource") val proSource: String? = null,
    val promoCampaign: String? = null,
    val proExpiresAt: String? = null,
    val openRouterKey: String? = null,
    val cartesiaToken: String? = null,
    val cartesiaExpiresAt: String? = null,
    val featureFlags: List<String>? = null,
    val error: String? = null
)

@Serializable
data class GuestAuthRequest(
    val installId: String
)

@Serializable
data class GuestAuthResponse(
    val success: Boolean,
    val openRouterKey: String? = null,
    val defaultModel: String? = null,
    val isGuest: Boolean = true,
    val error: String? = null
)

enum class GuestProvisionErrorKind(val telemetryStatus: String) {
    RATE_LIMITED("rate_limited"),
    SERVER_BUSY("server_busy"),
    OFFLINE("offline")
}

class GuestProvisionException(
    val kind: GuestProvisionErrorKind,
    val httpStatus: Int? = null,
    val userMessage: String,
    detail: String = userMessage
) : Exception(detail)

@Serializable
data class CartesiaTokenResponse(
    val success: Boolean,
    val cartesiaToken: String? = null,
    val cartesiaExpiresAt: String? = null,
    val usage: Int? = null,
    val cap: Int? = null,
    val tier: String? = null,
    @SerialName("proSource") val proSource: String? = null,
    val promoCampaign: String? = null,
    val proExpiresAt: String? = null,
    val featureFlags: List<String>? = null,
    val error: String? = null               // "over_cap" | "blocked" | "no_user" | ...
)

@Serializable
data class EntitlementResponse(
    val success: Boolean = true,
    val tier: String? = null,               // "free" | "pro"
    @SerialName("proSource") val proSource: String? = null, // "play" | "promo" | "admin"
    val promoCampaign: String? = null,
    val proExpiresAt: String? = null,
    val featureFlags: List<String>? = null,
    val error: String? = null
)

@Serializable
data class DeleteAccountResponse(
    val success: Boolean = false,
    val error: String? = null
)

@Singleton
class AuthService @Inject constructor() {
    private val client = HttpClient(OkHttp) {
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                isLenient = true
                coerceInputValues = true
            })
        }
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 20_000
            socketTimeoutMillis = 20_000
        }
    }

    suspend fun provisionGuest(installId: String): Result<GuestAuthResponse> {
        val maxRetries = 2
        var lastException: GuestProvisionException? = null

        for (attempt in 0..maxRetries) {
            try {
                val response = client.post("${BuildConfig.AUTH_SERVER_URL}/api/guest") {
                    contentType(ContentType.Application.Json)
                    setBody(GuestAuthRequest(installId = installId))
                }

                val statusCode = response.status.value
                val guestResponse = runCatching { response.body<GuestAuthResponse>() }.getOrNull()

                if (response.status.isSuccess() &&
                    guestResponse != null &&
                    guestResponse.success &&
                    !guestResponse.openRouterKey.isNullOrBlank()
                ) {
                    return Result.success(guestResponse)
                }

                val serverMessage = guestResponse?.error
                val isProvisioningInProgress = statusCode == 503 ||
                    (serverMessage?.contains("in progress", ignoreCase = true) == true)

                if (isProvisioningInProgress && attempt < maxRetries) {
                    val retryAfterSec = response.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()
                    val delayMs = if (retryAfterSec != null) {
                        (retryAfterSec * 1_000L).coerceIn(500L, 3_000L)
                    } else {
                        1_000L * (attempt + 1)
                    }
                    delay(delayMs)
                    continue
                }

                val exception = when {
                    statusCode == 429 -> GuestProvisionException(
                        kind = GuestProvisionErrorKind.RATE_LIMITED,
                        httpStatus = statusCode,
                        userMessage = "Too many guest requests — sign in with Google or try again shortly.",
                        detail = serverMessage ?: "Guest rate limited (429)"
                    )
                    isProvisioningInProgress -> GuestProvisionException(
                        kind = GuestProvisionErrorKind.SERVER_BUSY,
                        httpStatus = statusCode,
                        userMessage = "Setting up Guest Mode is taking a moment — please tap Retry.",
                        detail = serverMessage ?: "Guest provisioning busy ($statusCode)"
                    )
                    statusCode in 500..599 -> GuestProvisionException(
                        kind = GuestProvisionErrorKind.SERVER_BUSY,
                        httpStatus = statusCode,
                        userMessage = "Strawberry is temporarily busy — please tap Retry.",
                        detail = serverMessage ?: "Guest server error ($statusCode)"
                    )
                    else -> GuestProvisionException(
                        kind = GuestProvisionErrorKind.SERVER_BUSY,
                        httpStatus = statusCode,
                        userMessage = "Unable to start Guest Mode right now — please tap Retry.",
                        detail = serverMessage ?: "Could not start Guest Mode ($statusCode)"
                    )
                }
                lastException = exception
                break
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastException = GuestProvisionException(
                    kind = GuestProvisionErrorKind.OFFLINE,
                    httpStatus = null,
                    userMessage = "You appear to be offline — check your internet connection.",
                    detail = e.message ?: "Network error during guest provisioning"
                )
                break
            }
        }

        return Result.failure(
            lastException ?: GuestProvisionException(
                kind = GuestProvisionErrorKind.SERVER_BUSY,
                userMessage = "Unable to start Guest Mode right now — please tap Retry."
            )
        )
    }

    suspend fun authenticate(googleIdToken: String): Result<AuthResponse> {
        return try {
            val response = client.post("${BuildConfig.AUTH_SERVER_URL}/api/auth") {
                contentType(ContentType.Application.Json)
                setBody(AuthRequest(idToken = googleIdToken))
            }

            val authResponse = runCatching { response.body<AuthResponse>() }.getOrNull()
            if (!response.status.isSuccess()) {
                return Result.failure(
                    Exception(authResponse?.error ?: "Authentication failed (${response.status.value})")
                )
            }
            if (authResponse != null && authResponse.success) {
                Result.success(authResponse)
            } else {
                Result.failure(Exception(authResponse?.error ?: "Authentication failed"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Mint a fresh Cartesia access token using the opaque session token.
     * A non-2xx with a parseable body (e.g. over_cap / blocked) is returned as a
     * success-wrapped response with `success=false` so the caller can branch on
     * `error`; only transport failures become Result.failure.
     */
    suspend fun refreshCartesiaToken(sessionToken: String): Result<CartesiaTokenResponse> {
        return try {
            val response = client.post("${BuildConfig.AUTH_SERVER_URL}/api/cartesia-token") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, "Bearer $sessionToken")
                // Valid (if empty) JSON body — an empty body labeled as JSON
                // trips Vercel's body parser if the handler ever reads req.body.
                setBody("{}")
            }
            val parsed = runCatching { response.body<CartesiaTokenResponse>() }.getOrNull()
            if (parsed != null) {
                Result.success(
                    if (response.status.value == 401 && parsed.error.isNullOrBlank()) {
                        parsed.copy(success = false, error = "session_expired")
                    } else parsed
                )
            } else if (response.status.value == 401) {
                Result.success(CartesiaTokenResponse(success = false, error = "session_expired"))
            } else {
                Result.failure(Exception("Unexpected Cartesia token response (${response.status.value})"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun verifyPurchase(
        sessionToken: String,
        purchaseToken: String,
        productId: String
    ): Result<VerifyPurchaseResponse> {
        return try {
            val response = client.post("${BuildConfig.AUTH_SERVER_URL}/api/verify-purchase") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, "Bearer $sessionToken")
                setBody(VerifyPurchaseRequest(purchaseToken = purchaseToken, productId = productId))
            }
            val body = runCatching { response.body<VerifyPurchaseResponse>() }.getOrNull()
            if (!response.status.isSuccess()) {
                return Result.failure(
                    Exception(body?.error ?: "Could not verify purchase (${response.status.value})")
                )
            }
            if (body == null) {
                return Result.failure(Exception("Unexpected response verifying purchase"))
            }
            Result.success(body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun fetchEntitlement(sessionToken: String): Result<EntitlementResponse> {
        return try {
            val response = client.get("${BuildConfig.AUTH_SERVER_URL}/api/me") {
                header(HttpHeaders.Authorization, "Bearer $sessionToken")
            }
            val body = runCatching { response.body<EntitlementResponse>() }.getOrNull()
            if (!response.status.isSuccess()) {
                return Result.failure(
                    Exception(body?.error ?: "Could not fetch entitlement (${response.status.value})")
                )
            }
            if (body != null && body.success) {
                Result.success(body)
            } else {
                Result.failure(Exception(body?.error ?: "Could not fetch entitlement"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Permanently deletes the signed-in user's account and revokes server-side
     * credentials using their authenticated session token.
     */
    suspend fun deleteAccount(sessionToken: String): Result<DeleteAccountResponse> {
        return try {
            val response = client.delete("${BuildConfig.AUTH_SERVER_URL}/api/delete-account") {
                header(HttpHeaders.Authorization, "Bearer $sessionToken")
            }
            val body = runCatching { response.body<DeleteAccountResponse>() }.getOrNull()
            if (response.status.isSuccess() && body?.success == true) {
                Result.success(body)
            } else {
                Result.failure(
                    Exception(body?.error ?: "Could not delete account (${response.status.value})")
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
