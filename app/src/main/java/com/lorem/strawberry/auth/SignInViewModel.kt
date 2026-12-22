package com.lorem.strawberry.auth

import android.content.Intent
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lorem.strawberry.telemetry.ActivationTelemetry
import com.lorem.strawberry.telemetry.UsageLogger
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface SignInUiState {
    data object Idle : SignInUiState
    data object PreparingPicker : SignInUiState
    data object AwaitingGoogle : SignInUiState
    data object Authenticating : SignInUiState
    data object Success : SignInUiState
    data class Error(val message: String) : SignInUiState
}

@HiltViewModel
class SignInViewModel @Inject constructor(
    private val authService: AuthService,
    private val secureStorage: SecureStorage,
    private val activationTelemetry: ActivationTelemetry
) : ViewModel() {

    companion object {
        private const val TAG = "SignInViewModel"
    }

    private val _uiState = MutableStateFlow<SignInUiState>(SignInUiState.Idle)
    val uiState: StateFlow<SignInUiState> = _uiState.asStateFlow()

    private val _launchIntentEvent = Channel<Intent>(Channel.BUFFERED)
    val launchIntentEvent: Flow<Intent> = _launchIntentEvent.receiveAsFlow()

    fun prepareAccountPicker(googleSignInManager: GoogleSignInManager) {
        val current = _uiState.value
        if (current is SignInUiState.PreparingPicker ||
            current is SignInUiState.AwaitingGoogle ||
            current is SignInUiState.Authenticating ||
            current is SignInUiState.Success
        ) {
            return
        }

        _uiState.value = SignInUiState.PreparingPicker
        viewModelScope.launch {
            Log.d(TAG, "Starting sign-in (clearing cached Google account for account picker)...")
            googleSignInManager.signOutForAccountPicker()
            val signInIntent = googleSignInManager.getSignInIntent()
            if (signInIntent == null) {
                _uiState.value = SignInUiState.Error("Google Sign-In isn't configured in this build.")
                return@launch
            }
            _launchIntentEvent.send(signInIntent)
        }
    }

    fun onGooglePickerLaunched() {
        if (_uiState.value is SignInUiState.PreparingPicker) {
            _uiState.value = SignInUiState.AwaitingGoogle
        }
    }

    fun onLaunchFailed(message: String) {
        _uiState.value = SignInUiState.Error(message)
    }

    fun onGoogleSignInFailed(error: Throwable) {
        if (error is SignInCancelledException) {
            _uiState.value = SignInUiState.Idle
        } else {
            Log.e(TAG, "Google sign-in failed: ${error.message}", error)
            val msg = error.message?.takeIf { it.isNotBlank() }
                ?: "Couldn't sign in with Google. Please try again."
            _uiState.value = SignInUiState.Error(msg)
        }
    }

    fun authenticateWithIdToken(idToken: String) {
        val current = _uiState.value
        if (current is SignInUiState.Authenticating || current is SignInUiState.Success) {
            return
        }

        _uiState.value = SignInUiState.Authenticating
        viewModelScope.launch {
            try {
                Log.d(TAG, "Got ID token, calling auth server...")
                val authResult = authService.authenticate(idToken)
                authResult.fold(
                    onSuccess = { response ->
                        if (secureStorage.saveAuthResponse(response)) {
                            UsageLogger.setUserEmail(response.user?.email)
                            UsageLogger.setSessionToken(secureStorage.sessionToken)
                            activationTelemetry.trackGoogleSignInCompleted()
                            _uiState.value = SignInUiState.Success
                        } else {
                            _uiState.value = SignInUiState.Error(
                                "Sign-in succeeded, but your account couldn't be initialized. Please try again."
                            )
                        }
                    },
                    onFailure = { e ->
                        Log.e(TAG, "Auth server error: ${e.message}", e)
                        _uiState.value = SignInUiState.Error(
                            "Couldn't complete sign-in. Please check your connection and try again."
                        )
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Auth request failed: ${e.message}", e)
                _uiState.value = SignInUiState.Error("Couldn't complete sign-in. Please try again.")
            }
        }
    }
}
