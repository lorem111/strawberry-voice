package com.lorem.strawberry.auth

import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.lorem.strawberry.settings.OledPillTopBar

private const val TAG = "SignInScreen"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SignInScreen(
    onSignInComplete: () -> Unit,
    onContinueAsGuest: () -> Unit,
    viewModel: SignInViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val googleSignInManager = remember(appContext) { GoogleSignInManager(appContext) }
    val uiState by viewModel.uiState.collectAsState()
    var hasDeliveredSuccess by remember { mutableStateOf(false) }

    val signInLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        Log.d(TAG, "Sign-in result received: ${result.resultCode}")
        googleSignInManager.handleSignInResult(result.data).fold(
            onSuccess = { idToken ->
                viewModel.authenticateWithIdToken(idToken)
            },
            onFailure = { e ->
                viewModel.onGoogleSignInFailed(e)
            }
        )
    }

    LaunchedEffect(viewModel) {
        viewModel.launchIntentEvent.collect { signInIntent ->
            runCatching {
                viewModel.onGooglePickerLaunched()
                signInLauncher.launch(signInIntent)
            }.onFailure { e ->
                Log.e(TAG, "Failed to launch Google Sign-In intent", e)
                viewModel.onLaunchFailed("Google Sign-In isn't available on this device.")
            }
        }
    }

    LaunchedEffect(uiState) {
        if (uiState is SignInUiState.Success && !hasDeliveredSuccess) {
            hasDeliveredSuccess = true
            onSignInComplete()
        }
    }

    val isBusy = uiState is SignInUiState.PreparingPicker ||
        uiState is SignInUiState.AwaitingGoogle ||
        uiState is SignInUiState.Authenticating ||
        uiState is SignInUiState.Success

    val statusText = when (uiState) {
        SignInUiState.PreparingPicker, SignInUiState.AwaitingGoogle -> "Opening Google Sign-In…"
        SignInUiState.Authenticating, SignInUiState.Success -> "Signing in…"
        else -> ""
    }

    val errorMessage = (uiState as? SignInUiState.Error)?.message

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

            if (isBusy) {
                CircularProgressIndicator()
                Spacer(modifier = Modifier.height(16.dp))
                Text(
                    text = statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Button(
                    onClick = { viewModel.prepareAccountPicker(googleSignInManager) },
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

                errorMessage?.let { message ->
                    Spacer(modifier = Modifier.height(16.dp))
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = message,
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
