package com.lorem.strawberry.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Assistant
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Policy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.lorem.strawberry.BuildConfig
import com.lorem.strawberry.auth.SecureStorage
import com.lorem.strawberry.tts.availableCartesiaVoices
import kotlinx.coroutines.launch
import java.util.Locale

private const val PRIVACY_POLICY_URL = "https://lorem111.github.io/strawberry-voice/privacy.html"

val availableTtsEngines = listOf(
    TtsEngineId.CARTESIA to "HD Voice (Streaming)",
    TtsEngineId.LOCAL to "Device Voice (Offline)",
)

/** True when the signed-in user may see developer tooling (in-app debug log). */
fun isAdminUser(email: String?): Boolean {
    if (email.isNullOrBlank()) return false
    return BuildConfig.ADMIN_EMAILS.split(",")
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .contains(email.trim().lowercase())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: AppSettings,
    secureStorage: SecureStorage,
    isSignedIn: Boolean,
    isPro: Boolean = false,
    showUpgradeBanner: Boolean = false,
    monthlyPriceLabel: String = "",
    onNavigateBack: () -> Unit,
    onNavigateToSignIn: () -> Unit,
    onNavigateToPaywall: () -> Unit,
    onUpdateTtsEngine: (String) -> Unit,
    onUpdateCartesiaVoice: (String) -> Unit,
    onUpdateSpeechRate: (Float) -> Unit,
    onPreviewVoice: (String?) -> Unit,
    onStopPreview: () -> Unit = {},
    onUpdateContinuousListening: (Boolean) -> Unit,
    onUpdateCarMode: (Boolean) -> Unit,
    onUpdateGeminiSearch: (Boolean) -> Unit,
    onUpdateBargeIn: (Boolean) -> Unit,
    onNavigateToDebugLog: () -> Unit,
    onSignOut: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var showCartesiaVoiceDialog by remember { mutableStateOf(false) }
    var showTtsEngineDialog by remember { mutableStateOf(false) }
    var showSignOutDialog by remember { mutableStateOf(false) }
    var showDeleteAccountDialog by remember { mutableStateOf(false) }

    // Stop any playing voice preview when leaving Settings
    DisposableEffect(Unit) {
        onDispose { onStopPreview() }
    }

    val effectiveTtsEngine = if (!isSignedIn && settings.ttsEngine == TtsEngineId.CARTESIA) {
        TtsEngineId.LOCAL
    } else {
        settings.ttsEngine
    }

    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            onUpdateCarMode(true)
        } else {
            scope.launch {
                val res = snackbarHostState.showSnackbar(
                    message = "Bluetooth permission is needed for Car Mode",
                    actionLabel = "Settings",
                    duration = SnackbarDuration.Short
                )
                if (res == SnackbarResult.ActionPerformed) {
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                data = Uri.fromParts("package", context.packageName, null)
                            }
                        )
                    }
                }
            }
        }
    }

    fun toggleCarMode(enabled: Boolean) {
        if (!enabled) {
            onUpdateCarMode(false)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                return
            }
        }
        onUpdateCarMode(true)
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
        ) {
            // Strawberry Pro Banner Card (auto-shown once Play Store products are live, or when already Pro)
            if (showUpgradeBanner || isPro) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                    ),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                        .clickable { onNavigateToPaywall() }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(28.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isPro) "Strawberry Pro Active" else "Upgrade to Strawberry Pro",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (isPro) {
                                    "Manage your Google Play subscription"
                                } else if (monthlyPriceLabel.isNotBlank()) {
                                    "Higher HD voice limits & faster AI • $monthlyPriceLabel/mo"
                                } else {
                                    "Higher HD voice limits & faster flagship AI"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Account Section
            SectionHeader("Account")

            if (isSignedIn) {
                ListItem(
                    headlineContent = { Text(secureStorage.userName ?: "User") },
                    supportingContent = { Text(secureStorage.userEmail ?: "") }
                )

                ListItem(
                    headlineContent = { Text("Sign Out") },
                    supportingContent = { Text("Return to Free Guest Mode") },
                    leadingContent = {
                        Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null)
                    },
                    modifier = Modifier.clickable { showSignOutDialog = true }
                )

                ListItem(
                    headlineContent = {
                        Text(
                            "Delete Account",
                            color = MaterialTheme.colorScheme.error
                        )
                    },
                    supportingContent = { Text("Request deletion of your account and associated data") },
                    leadingContent = {
                        Icon(
                            Icons.Default.DeleteForever,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error
                        )
                    },
                    modifier = Modifier.clickable { showDeleteAccountDialog = true }
                )
            } else {
                ListItem(
                    headlineContent = { Text("Guest Mode (Free)") },
                    supportingContent = {
                        Text("Using free-tier AI and device voice. Sign in to unlock HD streaming voices & smarter AI.")
                    }
                )

                ListItem(
                    headlineContent = {
                        Text(
                            "Sign in with Google",
                            color = MaterialTheme.colorScheme.primary
                        )
                    },
                    supportingContent = { Text("Unlock HD streaming voices & smarter AI") },
                    leadingContent = {
                        Icon(
                            Icons.AutoMirrored.Filled.Login,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    },
                    modifier = Modifier.clickable { onNavigateToSignIn() }
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // Voice Section
            SectionHeader("Voice")

            val currentTtsEngineName = availableTtsEngines.find { it.first == effectiveTtsEngine }?.second
                ?: effectiveTtsEngine

            ListItem(
                headlineContent = { Text("Voice Quality") },
                supportingContent = {
                    Text(
                        if (!isSignedIn) "$currentTtsEngineName (Sign in for HD voices)"
                        else currentTtsEngineName
                    )
                },
                modifier = Modifier.clickable { showTtsEngineDialog = true }
            )

            // Show Cartesia voice selection when signed in and Cartesia is selected
            if (isSignedIn && settings.ttsEngine == TtsEngineId.CARTESIA) {
                val currentCartesiaVoiceName = availableCartesiaVoices.find { it.first == settings.cartesiaVoice }?.second
                    ?: settings.cartesiaVoice

                ListItem(
                    headlineContent = { Text("Voice") },
                    supportingContent = { Text(currentCartesiaVoiceName) },
                    trailingContent = {
                        IconButton(onClick = { onPreviewVoice(settings.cartesiaVoice) }) {
                            Icon(
                                Icons.Default.PlayArrow,
                                contentDescription = "Preview voice",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    },
                    modifier = Modifier.clickable { showCartesiaVoiceDialog = true }
                )
            } else {
                ListItem(
                    headlineContent = { Text("Test Device Voice") },
                    supportingContent = { Text("Play a quick sample at your current speed") },
                    trailingContent = {
                        IconButton(onClick = { onPreviewVoice(null) }) {
                            Icon(
                                Icons.Default.PlayArrow,
                                contentDescription = "Test device voice",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    },
                    modifier = Modifier.clickable { onPreviewVoice(null) }
                )
            }

            // Voice speed slider (0.75x .. 1.50x) — smooth local drag, persists on release
            var sliderRate by remember(settings.speechRate) { mutableFloatStateOf(settings.speechRate) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Voice Speed",
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Text(
                        text = String.format(Locale.US, "%.2fx", sliderRate),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = sliderRate,
                    onValueChange = { raw ->
                        sliderRate = (kotlin.math.round(raw * 20f) / 20f).coerceIn(0.75f, 1.5f)
                    },
                    onValueChangeFinished = {
                        onUpdateSpeechRate(sliderRate)
                    },
                    valueRange = 0.75f..1.5f,
                    steps = 14
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // Voice & Hands-Free Section
            SectionHeader("Voice & Hands-Free")

            ListItem(
                headlineContent = { Text("Continuous Listening") },
                supportingContent = { Text("Keep listening after silence (for long sessions)") },
                trailingContent = {
                    Switch(
                        checked = settings.continuousListening,
                        onCheckedChange = { onUpdateContinuousListening(it) }
                    )
                }
            )

            ListItem(
                headlineContent = { Text("Voice Interruption") },
                supportingContent = { Text("Talk over the assistant to interrupt it (experimental)") },
                trailingContent = {
                    Switch(
                        checked = settings.bargeIn,
                        onCheckedChange = { onUpdateBargeIn(it) }
                    )
                }
            )

            // Car Mode - enabled by default for all users
            ListItem(
                headlineContent = { Text("Car Mode") },
                supportingContent = { Text("Route audio through Bluetooth hands-free (HFP)") },
                trailingContent = {
                    Switch(
                        checked = settings.carMode,
                        onCheckedChange = { toggleCarMode(it) }
                    )
                }
            )

            // Live Web Search - only shown when enabled via per-user feature flag
            val hasGeminiSearch = isSignedIn && secureStorage.hasFeatureFlag(SecureStorage.FLAG_GEMINI_SEARCH)
            if (hasGeminiSearch) {
                ListItem(
                    headlineContent = { Text("Live Web Search") },
                    supportingContent = { Text("Search the web for up-to-date answers") },
                    trailingContent = {
                        Switch(
                            checked = settings.geminiSearch,
                            onCheckedChange = { onUpdateGeminiSearch(it) }
                        )
                    }
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // System & About Section
            SectionHeader("Assistant & About")

            ListItem(
                headlineContent = { Text("Set as Default Assistant") },
                supportingContent = { Text("Launch Strawberry from your power button or home gesture") },
                leadingContent = {
                    Icon(Icons.Default.Assistant, contentDescription = null)
                },
                modifier = Modifier.clickable {
                    try {
                        context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                    } catch (_: Exception) {
                        context.startActivity(Intent(Settings.ACTION_SETTINGS))
                    }
                }
            )

            ListItem(
                headlineContent = { Text("Privacy Policy") },
                supportingContent = { Text("View how Strawberry handles your data") },
                leadingContent = {
                    Icon(Icons.Default.Policy, contentDescription = null)
                },
                modifier = Modifier.clickable {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY_URL)))
                    } catch (_: Exception) {
                    }
                }
            )

            ListItem(
                headlineContent = { Text("Version") },
                supportingContent = { Text("Strawberry ${BuildConfig.VERSION_NAME}") }
            )

            // Developer section - only for admin accounts
            if (isAdminUser(secureStorage.userEmail)) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                SectionHeader("Developer")

                ListItem(
                    headlineContent = { Text("Debug Log") },
                    supportingContent = { Text("In-app log of recent activity and errors") },
                    leadingContent = {
                        Icon(Icons.Default.BugReport, contentDescription = null)
                    },
                    modifier = Modifier.clickable { onNavigateToDebugLog() }
                )
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    // Voice Quality Selection Dialog
    if (showTtsEngineDialog) {
        AlertDialog(
            onDismissRequest = { showTtsEngineDialog = false },
            title = { Text("Voice Quality") },
            text = {
                Column {
                    availableTtsEngines.forEach { (engineId, engineName) ->
                        val locked = !isSignedIn && engineId == TtsEngineId.CARTESIA
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    showTtsEngineDialog = false
                                    if (locked) {
                                        onNavigateToSignIn()
                                    } else {
                                        onUpdateTtsEngine(engineId)
                                    }
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = engineId == effectiveTtsEngine,
                                enabled = !locked,
                                onClick = {
                                    showTtsEngineDialog = false
                                    if (locked) {
                                        onNavigateToSignIn()
                                    } else {
                                        onUpdateTtsEngine(engineId)
                                    }
                                }
                            )
                            Column(modifier = Modifier.padding(start = 8.dp)) {
                                Text(
                                    engineName,
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = if (locked) {
                                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f)
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                                if (locked) {
                                    Text(
                                        "Sign in with Google to unlock",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showTtsEngineDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    // Voice Selection Dialog
    if (showCartesiaVoiceDialog) {
        DisposableEffect(Unit) {
            onDispose { onStopPreview() }
        }
        AlertDialog(
            onDismissRequest = {
                onStopPreview()
                showCartesiaVoiceDialog = false
            },
            title = { Text("Select Voice") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState())
                ) {
                    availableCartesiaVoices.forEach { (voiceId, voiceName) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    onStopPreview()
                                    onUpdateCartesiaVoice(voiceId)
                                    showCartesiaVoiceDialog = false
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = voiceId == settings.cartesiaVoice,
                                onClick = {
                                    onStopPreview()
                                    onUpdateCartesiaVoice(voiceId)
                                    showCartesiaVoiceDialog = false
                                }
                            )
                            Text(
                                voiceName,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 8.dp)
                            )
                            IconButton(
                                onClick = { onPreviewVoice(voiceId) },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    Icons.Default.PlayArrow,
                                    contentDescription = "Preview $voiceName",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onStopPreview()
                    showCartesiaVoiceDialog = false
                }) {
                    Text("Close")
                }
            }
        )
    }

    // Sign Out Confirmation Dialog
    if (showSignOutDialog) {
        AlertDialog(
            onDismissRequest = { showSignOutDialog = false },
            title = { Text("Sign Out") },
            text = { Text("Sign out of your Google account? You can keep using Strawberry in Free Guest Mode.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSignOutDialog = false
                        onSignOut()
                    }
                ) {
                    Text("Sign Out")
                }
            },
            dismissButton = {
                TextButton(onClick = { showSignOutDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    // Delete Account Confirmation Dialog
    if (showDeleteAccountDialog) {
        AlertDialog(
            onDismissRequest = { showDeleteAccountDialog = false },
            title = { Text("Delete Account") },
            text = {
                Text("This opens our account deletion page to remove your account and associated data, and signs you out on this device.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteAccountDialog = false
                        try {
                            val deleteUrl = "${BuildConfig.AUTH_SERVER_URL}/api/delete-account"
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(deleteUrl)))
                        } catch (_: Exception) {
                        }
                        onSignOut()
                    }
                ) {
                    Text("Continue", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteAccountDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
fun SectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
    )
}
