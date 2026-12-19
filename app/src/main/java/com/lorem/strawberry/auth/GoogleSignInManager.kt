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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

private const val TAG = "GoogleSignInManager"

/** Thrown when the user dismisses or backs out of the Google account picker. */
class SignInCancelledException : Exception("Sign-in cancelled")

class GoogleSignInManager(context: Context) {

    private val googleSignInClient: GoogleSignInClient

    init {
        val gso = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestIdToken(BuildConfig.GOOGLE_WEB_CLIENT_ID)
            .requestEmail()
            .build()

        googleSignInClient = GoogleSignIn.getClient(context, gso)
    }

    fun getSignInIntent(): Intent {
        return googleSignInClient.signInIntent
    }

    fun handleSignInResult(data: Intent?): Result<String> {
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
                Log.e(TAG, "Google sign-in failed with status code ${e.statusCode}")
                val friendly = when (e.statusCode) {
                    CommonStatusCodes.NETWORK_ERROR -> "Network error — please check your connection and try again."
                    else -> "Couldn't sign in with Google. Please try again."
                }
                Result.failure(Exception(friendly))
            }
        }
    }

    /**
     * Silently obtain a fresh ID token for the already-signed-in Google account,
     * without showing UI.
     */
    suspend fun silentSignIn(): Result<String> = suspendCancellableCoroutine { cont ->
        googleSignInClient.silentSignIn().addOnCompleteListener { task ->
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

    /**
     * Clears the cached default account in Google Play Services and awaits completion
     * so the next sign-in intent always opens the account picker.
     */
    suspend fun signOutForAccountPicker() = suspendCancellableCoroutine { cont ->
        googleSignInClient.signOut().addOnCompleteListener {
            if (cont.isActive) cont.resume(Unit)
        }
    }

    fun signOut() {
        googleSignInClient.signOut()
    }
}
