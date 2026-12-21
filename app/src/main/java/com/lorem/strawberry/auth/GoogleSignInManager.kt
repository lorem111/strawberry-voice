package com.lorem.strawberry.auth

import android.content.Context
import android.content.Intent
import android.util.Log
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInClient
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.auth.api.signin.GoogleSignInStatusCodes
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.lorem.strawberry.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

private const val TAG = "GoogleSignInManager"

/** Thrown when the user dismisses or backs out of the Google account picker. */
class SignInCancelledException : Exception("Sign-in cancelled")

class GoogleSignInManager(context: Context) {

    private val googleSignInClient: GoogleSignInClient? =
        if (BuildConfig.GOOGLE_WEB_CLIENT_ID.isBlank()) {
            Log.e(TAG, "GOOGLE_WEB_CLIENT_ID is blank — Google Sign-In is not configured")
            null
        } else {
            runCatching {
                val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
                    .requestIdToken(BuildConfig.GOOGLE_WEB_CLIENT_ID)
                    .requestEmail()
                    .build()
                GoogleSignIn.getClient(context, gso)
            }.onFailure { e ->
                Log.e(TAG, "Failed to initialize GoogleSignInClient", e)
            }.getOrNull()
        }

    fun getSignInIntent(): Intent? {
        return googleSignInClient?.signInIntent
    }

    fun handleSignInResult(data: Intent?): Result<String> {
        if (googleSignInClient == null) {
            return Result.failure(Exception("Google Sign-In isn't configured in this build."))
        }
        return try {
            val task = GoogleSignIn.getSignedInAccountFromIntent(data)
            val account = task.getResult(ApiException::class.java)
            val idToken = account?.idToken

            if (idToken != null) {
                Result.success(idToken)
            } else {
                Log.e(TAG, "Google sign-in returned null ID token")
                Result.failure(Exception("Could not verify your Google account. Please try again."))
            }
        } catch (e: ApiException) {
            val isCancel = e.statusCode == GoogleSignInStatusCodes.SIGN_IN_CANCELLED ||
                e.statusCode == CommonStatusCodes.CANCELED
            if (isCancel) {
                Log.d(TAG, "User cancelled Google account picker")
                Result.failure(SignInCancelledException())
            } else {
                Log.e(TAG, "Google sign-in failed with status code ${e.statusCode}", e)
                val friendly = when (e.statusCode) {
                    CommonStatusCodes.DEVELOPER_ERROR ->
                        "Google Sign-In configuration error. Please update the app or try again later (code 10)."
                    GoogleSignInStatusCodes.SIGN_IN_FAILED ->
                        "Google Sign-In failed on this device. Please check Google Play Services and try again (code 12500)."
                    GoogleSignInStatusCodes.SIGN_IN_CURRENTLY_IN_PROGRESS ->
                        "Sign-in is already in progress. Please wait a moment and try again (code 12502)."
                    CommonStatusCodes.NETWORK_ERROR ->
                        "Network error — please check your connection and try again."
                    CommonStatusCodes.INTERNAL_ERROR ->
                        "Google Sign-In hit a temporary error. Please try again (code 8)."
                    CommonStatusCodes.TIMEOUT ->
                        "Google Sign-In timed out. Please try again (code 15)."
                    else ->
                        "Couldn't sign in with Google. Please try again (code ${e.statusCode})."
                }
                Result.failure(Exception(friendly))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error handling Google sign-in result", e)
            Result.failure(Exception("Couldn't sign in with Google. Please try again."))
        }
    }

    /**
     * Silently obtain a fresh ID token for the already-signed-in Google account,
     * without showing UI.
     */
    suspend fun silentSignIn(): Result<String> {
        val client = googleSignInClient
            ?: return Result.failure(Exception("Google Sign-In isn't configured in this build."))
        return suspendCancellableCoroutine { cont ->
            client.silentSignIn().addOnCompleteListener { task ->
                try {
                    val account = task.getResult(ApiException::class.java)
                    val idToken = account?.idToken
                    if (idToken != null) {
                        if (cont.isActive) cont.resume(Result.success(idToken))
                    } else {
                        if (cont.isActive) cont.resume(Result.failure(Exception("Silent sign-in returned no ID token")))
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "Silent sign-in unavailable")
                    if (cont.isActive) cont.resume(Result.failure(e))
                }
            }
        }
    }

    /**
     * Clears the cached default account in Google Play Services and awaits completion
     * (bounded by a 3s timeout) so the next sign-in intent always opens the account picker
     * without hanging on GMS binder stalls.
     */
    suspend fun signOutForAccountPicker() {
        val client = googleSignInClient ?: return
        withTimeoutOrNull(3_000L) {
            runCatching {
                suspendCancellableCoroutine { cont ->
                    client.signOut().addOnCompleteListener {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
            }.onFailure { e ->
                if (e is CancellationException) throw e
                Log.w(TAG, "signOutForAccountPicker failed: ${e.message}")
            }
        }
    }

    fun signOut() {
        runCatching { googleSignInClient?.signOut() }
    }
}
