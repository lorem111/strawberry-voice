package com.lorem.strawberry.auth

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lorem.strawberry.settings.OledPillTopBar
import com.lorem.strawberry.telemetry.UsageLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val TAG = "SignInScreen"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SignInScreen(
    secureStorage: SecureStorage,
    authService: AuthService,
    onSignInComplete: () -> Unit,
    onContinueAsGuest: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val googleSignInManager = remember { GoogleSignInManager(context) }

    var isLoading by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val signInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        Log.d(TAG, "Sign-in result received: ${result.resultCode}")

        val googleResult = googleSignInManager.handleSignInResult(result.data)

        googleResult.fold(
            onSuccess = { idToken ->
                Log.d(TAG, "Got ID token, calling auth server...")
                scope.launch {
                    try {
                        val authResult = authService.authenticate(idToken)
                        authResult.fold(
                            onSuccess = { response ->
                                if (secureStorage.saveAuthResponse(response)) {
                                    UsageLogger.setUserEmail(response.user?.email)
                                    UsageLogger.setSessionToken(secureStorage.sessionToken)
                                    isLoading = false
                                    onSignInComplete()
                                } else {
                                    error = "Sign-in succeeded, but your account couldn't be initialized. Please try again."
                                    isLoading = false
                                }
                            },
                            onFailure = { e ->
                                Log.e(TAG, "Auth server error: ${e.message}", e)
                                error = "Couldn't complete sign-in. Please check your connection and try again."
                                isLoading = false
                            }
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.e(TAG, "Auth request failed: ${e.message}", e)
                        error = "Couldn't complete sign-in. Please try again."
                        isLoading = false
                    }
                }
            },
            onFailure = { e ->
                isLoading = false
                if (e is SignInCancelledException) {
                    error = null
                } else {
                    Log.e(TAG, "Google sign-in failed: ${e.message}", e)
                    error = e.message?.takeIf { it.isNotBlank() } ?: "Couldn't sign in with Google. Please try again."
                }
            }
        )
    }

    fun performSignIn() {
        Log.d(TAG, "Starting sign-in (clearing cached Google account for account picker)...")
        isLoading = true
        error = null

        scope.launch {
            googleSignInManager.signOutForAccountPicker()
            val signInIntent = googleSignInManager.getSignInIntent()
            if (signInIntent == null) {
                isLoading = false
                error = "Google Sign-In isn't configured in this build."
                return@launch
            }
            runCatching {
                signInLauncher.launch(signInIntent)
            }.onFailure { e ->
                Log.e(TAG, "Failed to launch Google Sign-In intent", e)
                isLoading = false
                error = "Google Sign-In isn't available on this device."
            }
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            OledPillTopBar(
                title = "",
                onNavigateBack = onContinueAsGuest
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "Strawberry",
                style = MaterialTheme.typography.displaySmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = "Unlock the full voice assistant",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "• Natural HD streaming voices",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "• Faster, smarter AI responses",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "• Switch accounts anytime on this device",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(modifier = Modifier.height(28.dp))

            if (isLoading) {
                CircularProgressIndicator()
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = "Signing in…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Button(
                    onClick = { performSignIn() },
                    shape = RoundedCornerShape(999.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                ) {
                    Text("Sign in with Google", fontWeight = FontWeight.SemiBold)
                }

                Spacer(modifier = Modifier.height(12.dp))

                TextButton(
                    onClick = onContinueAsGuest,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Continue in Free Guest Mode")
                }

                error?.let { errorMessage ->
                    Spacer(modifier = Modifier.height(16.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = errorMessage,
                            modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                text = "Free Guest Mode works anytime — no account needed.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    }
}
