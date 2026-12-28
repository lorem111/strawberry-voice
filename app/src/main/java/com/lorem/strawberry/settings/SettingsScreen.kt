package com.lorem.strawberry.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Assistant
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Policy
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.lorem.strawberry.BuildConfig
import com.lorem.strawberry.auth.SecureStorage
import com.lorem.strawberry.billing.ProEntitlementCopy
import com.lorem.strawberry.tts.availableCartesiaVoices
import com.lorem.strawberry.widget.WidgetPinHelper
import kotlinx.coroutines.launch
import java.util.Locale

private const val PRIVACY_POLICY_URL = "https://strawberry.li/privacy"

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
    proSource: String? = secureStorage.proSource,
    proExpiresAt: String? = secureStorage.proExpiresAt,
    showUpgradeBanner: Boolean = false,
    monthlyPriceLabel: String = "",
    memories: List<String> = emptyList(),
    onAddMemory: (String) -> Unit = {},
    onRemoveMemory: (String) -> Unit = {},
    onClearMemories: () -> Unit = {},
    onNavigateBack: () -> Unit,
    onNavigateToSignIn: () -> Unit,
    onNavigateToPaywall: () -> Unit,
    onUpdateTtsEngine: (String) -> Unit,
    onUpdateCartesiaVoice: (String) -> Unit,
    onUpdateSpeechRate: (Float) -> Unit,
    onPreviewVoice: (String?) -> Unit,
    onStopPreview: () -> Unit = {},
    onUpdateVoiceFollowUpLoop: (Boolean) -> Unit = {},
    onUpdateContinuousListening: (Boolean) -> Unit,
    onUpdateCarMode: (Boolean) -> Unit,
    onUpdateCarBluetoothPrompt: (Boolean) -> Unit = {},
    onUpdateGeminiSearch: (Boolean) -> Unit,
    onUpdateBargeIn: (Boolean) -> Unit,
    onUpdateSpeakTypedReplies: (Boolean) -> Unit = {},
    onPinHomeScreenWidget: () -> Unit = {},
    onNavigateToDebugLog: () -> Unit,
    onOpenDefaultAssistantSetup: () -> Unit = {},
    onDeleteAccount: suspend () -> Result<Unit> = { Result.failure(Exception("Unavailable")) },
    onSignOut: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var showCartesiaVoiceDialog by remember { mutableStateOf(false) }
    var showTtsEngineDialog by remember { mutableStateOf(false) }
    var showSignOutDialog by remember { mutableStateOf(false) }
    var showDeleteAccountDialog by remember { mutableStateOf(false) }
    var deletingAccount by remember { mutableStateOf(false) }
    var showAddMemoryDialog by remember { mutableStateOf(false) }
    var newMemoryText by remember { mutableStateOf("") }

    BackHandler(enabled = deletingAccount) {}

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

    val carBtPromptPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val allGranted = results.values.all { it }
        if (allGranted) {
            onUpdateCarBluetoothPrompt(true)
        } else {
            scope.launch {
                val res = snackbarHostState.showSnackbar(
                    message = "Bluetooth & notification permissions are needed for Car Bluetooth prompts",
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

    fun toggleCarBluetoothPrompt(enabled: Boolean) {
        if (!enabled) {
            onUpdateCarBluetoothPrompt(false)
            return
        }
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing += Manifest.permission.POST_NOTIFICATIONS
        }
        if (missing.isNotEmpty()) {
            carBtPromptPermissionLauncher.launch(missing.toTypedArray())
            return
        }
        onUpdateCarBluetoothPrompt(true)
    }

    val transparentItemColors = ListItemDefaults.colors(containerColor = Color.Transparent)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            OledPillTopBar(
                title = "Settings",
                onNavigateBack = onNavigateBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Strawberry Pro Banner Card (auto-shown once Play Store products are live, or when already Pro)
            if (showUpgradeBanner || isPro) {
                Surface(
                    onClick = onNavigateToPaywall,
                    shape = RoundedCornerShape(20.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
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
                            modifier = Modifier.size(26.dp)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (isPro) "Strawberry Pro Active" else "Upgrade to Strawberry Pro",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = ProEntitlementCopy.settingsBannerSubtitle(
                                    isPro = isPro,
                                    proSource = proSource,
                                    proExpiresAt = proExpiresAt,
                                    monthlyPriceLabel = monthlyPriceLabel
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            // Account Section
            SectionHeader("Account")
            SettingsGroupCard {
                if (isSignedIn) {
                    ListItem(
                        colors = transparentItemColors,
                        headlineContent = { Text(secureStorage.userName ?: "User") },
                        supportingContent = { Text(secureStorage.userEmail ?: "") }
                    )
                    GroupDivider()
                    ListItem(
                        colors = transparentItemColors,
                        headlineContent = { Text("Sign Out") },
                        supportingContent = { Text("Return to Free Guest Mode") },
                        leadingContent = {
                            Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null)
                        },
                        modifier = Modifier.clickable { showSignOutDialog = true }
                    )
                    GroupDivider()
                    ListItem(
                        colors = transparentItemColors,
                        headlineContent = {
                            Text(
                                "Delete Account",
                                color = MaterialTheme.colorScheme.error
                            )
                        },
                        supportingContent = { Text("Permanently remove your account and local data") },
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
                        colors = transparentItemColors,
                        headlineContent = { Text("Guest Mode (Free)") },
                        supportingContent = {
                            Text("Using free-tier AI and device voice. Sign in to unlock HD streaming voices & smarter AI.")
                        }
                    )
                    GroupDivider()
                    ListItem(
                        colors = transparentItemColors,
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
            }

            // Shortcuts Section (near top for 1-tap Home Screen widget pinning)
            SectionHeader("Shortcuts")
            SettingsGroupCard {
                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Pin Home Screen Widget") },
                    supportingContent = { Text("1-tap Ask Strawberry & Voice Note from your Home screen") },
                    leadingContent = {
                        Icon(
                            Icons.Default.Widgets,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    },
                    modifier = Modifier.clickable {
                        WidgetPinHelper.requestPinWidget(context) {
                            onPinHomeScreenWidget()
                        }
                    }
                )
            }

            // Voice Section
            SectionHeader("Voice")
            SettingsGroupCard {
                val currentTtsEngineName = availableTtsEngines.find { it.first == effectiveTtsEngine }?.second
                    ?: effectiveTtsEngine

                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Voice Quality") },
                    supportingContent = {
                        Text(
                            if (!isSignedIn) "$currentTtsEngineName (Sign in for HD voices)"
                            else currentTtsEngineName
                        )
                    },
                    modifier = Modifier.clickable { showTtsEngineDialog = true }
                )

                GroupDivider()

                if (isSignedIn && settings.ttsEngine == TtsEngineId.CARTESIA) {
                    val currentCartesiaVoiceName = availableCartesiaVoices.find { it.first == settings.cartesiaVoice }?.second
                        ?: settings.cartesiaVoice

                    ListItem(
                        colors = transparentItemColors,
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
                        colors = transparentItemColors,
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

                GroupDivider()

                // Voice speed slider (0.75x .. 1.50x)
                var sliderRate by remember(settings.speechRate) { mutableFloatStateOf(settings.speechRate) }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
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
            }

            // Voice & Hands-Free Section
            SectionHeader("Voice & Hands-Free")
            SettingsGroupCard {
                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Hands-free follow-up") },
                    supportingContent = { Text("Keep listening briefly after Strawberry replies to voice") },
                    trailingContent = {
                        Switch(
                            checked = settings.voiceFollowUpLoop,
                            onCheckedChange = { onUpdateVoiceFollowUpLoop(it) }
                        )
                    }
                )
                GroupDivider()
                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Continuous Listening") },
                    supportingContent = { Text("Keep listening after silence (for long sessions)") },
                    trailingContent = {
                        Switch(
                            checked = settings.continuousListening,
                            onCheckedChange = { onUpdateContinuousListening(it) }
                        )
                    }
                )
                GroupDivider()
                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Voice Interruption") },
                    supportingContent = { Text("Talk over the assistant to interrupt it (experimental)") },
                    trailingContent = {
                        Switch(
                            checked = settings.bargeIn,
                            onCheckedChange = { onUpdateBargeIn(it) }
                        )
                    }
                )
                GroupDivider()
                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Car Mode") },
                    supportingContent = { Text("Automatically route audio through Bluetooth hands-free when connected") },
                    trailingContent = {
                        Switch(
                            checked = settings.carMode,
                            onCheckedChange = { toggleCarMode(it) }
                        )
                    }
                )
                GroupDivider()
                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Car Bluetooth prompt") },
                    supportingContent = { Text("Quiet Talk & Voice Note notification when car Bluetooth connects") },
                    trailingContent = {
                        Switch(
                            checked = settings.carBluetoothPrompt,
                            onCheckedChange = { toggleCarBluetoothPrompt(it) }
                        )
                    }
                )

                GroupDivider()
                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Read typed replies aloud") },
                    supportingContent = { Text("Speak answers automatically when you type instead of talking") },
                    trailingContent = {
                        Switch(
                            checked = settings.speakTypedReplies,
                            onCheckedChange = { onUpdateSpeakTypedReplies(it) }
                        )
                    }
                )

                val hasGeminiSearch = isSignedIn && secureStorage.hasFeatureFlag(SecureStorage.FLAG_GEMINI_SEARCH)
                if (hasGeminiSearch) {
                    val effectiveWebSearch = if (!settings.webSearchUserOverridden) true else settings.geminiSearch
                    GroupDivider()
                    ListItem(
                        colors = transparentItemColors,
                        headlineContent = { Text("Live Web Search") },
                        supportingContent = { Text("Search the web for up-to-date answers") },
                        trailingContent = {
                            Switch(
                                checked = effectiveWebSearch,
                                onCheckedChange = { onUpdateGeminiSearch(it) }
                            )
                        }
                    )
                }
            }

            // Personal Memory Section
            SectionHeader("Memory")
            SettingsGroupCard {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = if (memories.isEmpty()) {
                            "Say \"Remember that...\" in chat or add preferences here. Saved locally on this device."
                        } else {
                            "Strawberry uses these saved facts to personalize answers. Stored locally on this device."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    memories.forEach { fact ->
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = fact,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = { onRemoveMemory(fact) },
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = "Forget",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = { showAddMemoryDialog = true },
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Add memory")
                        }
                        if (memories.isNotEmpty()) {
                            TextButton(onClick = onClearMemories) {
                                Text("Clear all", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            // System & About Section
            SectionHeader("Assistant & About")
            SettingsGroupCard {
                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Set as Default Assistant") },
                    supportingContent = { Text("Launch Strawberry from your power button or home gesture") },
                    leadingContent = {
                        Icon(Icons.Default.Assistant, contentDescription = null)
                    },
                    modifier = Modifier.clickable {
                        onOpenDefaultAssistantSetup()
                        try {
                            context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                        } catch (_: Exception) {
                            context.startActivity(Intent(Settings.ACTION_SETTINGS))
                        }
                    }
                )
                GroupDivider()
                ListItem(
                    colors = transparentItemColors,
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
                GroupDivider()
                ListItem(
                    colors = transparentItemColors,
                    headlineContent = { Text("Version") },
                    supportingContent = { Text("Strawberry ${BuildConfig.VERSION_NAME}") }
                )
            }

            // Developer section - only for admin accounts
            if (isAdminUser(secureStorage.userEmail)) {
                SectionHeader("Developer")
                SettingsGroupCard {
                    ListItem(
                        colors = transparentItemColors,
                        headlineContent = { Text("Debug Log") },
                        supportingContent = { Text("In-app log of recent activity and errors") },
                        leadingContent = {
                            Icon(Icons.Default.BugReport, contentDescription = null)
                        },
                        modifier = Modifier.clickable { onNavigateToDebugLog() }
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }

    // Add Memory Dialog
    if (showAddMemoryDialog) {
        AlertDialog(
            onDismissRequest = {
                showAddMemoryDialog = false
                newMemoryText = ""
            },
            title = { Text("Add memory") },
            text = {
                OutlinedTextField(
                    value = newMemoryText,
                    onValueChange = { if (it.length <= 160) newMemoryText = it },
                    placeholder = { Text("e.g., I prefer metric units") },
                    singleLine = false,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    enabled = newMemoryText.trim().length >= 3,
                    onClick = {
                        onAddMemory(newMemoryText.trim())
                        newMemoryText = ""
                        showAddMemoryDialog = false
                    }
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    showAddMemoryDialog = false
                    newMemoryText = ""
                }) {
                    Text("Cancel")
                }
            }
        )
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

    // In-App Delete Account Confirmation Dialog (authenticated instant deletion)
    if (showDeleteAccountDialog) {
        AlertDialog(
            onDismissRequest = { if (!deletingAccount) showDeleteAccountDialog = false },
            title = { Text("Delete Account") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "This permanently deletes your Strawberry account, revokes your credentials, and clears your chats and memories on this device. This cannot be undone."
                    )
                    if (deletingAccount) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                            Text("Deleting account…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !deletingAccount,
                    onClick = {
                        deletingAccount = true
                        scope.launch {
                            val result = onDeleteAccount()
                            deletingAccount = false
                            if (result.isSuccess) {
                                showDeleteAccountDialog = false
                            } else {
                                showDeleteAccountDialog = false
                                snackbarHostState.showSnackbar(
                                    result.exceptionOrNull()?.message ?: "Could not delete account right now"
                                )
                            }
                        }
                    }
                ) {
                    Text("Delete Forever", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !deletingAccount,
                    onClick = { showDeleteAccountDialog = false }
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
fun OledPillTopBar(
    title: String,
    onNavigateBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Surface(
            onClick = onNavigateBack,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier
                .size(42.dp)
                .align(Alignment.CenterStart)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        if (title.isNotEmpty()) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        Row(
            modifier = Modifier.align(Alignment.CenterEnd),
            verticalAlignment = Alignment.CenterVertically,
            content = actions
        )
    }
}

@Composable
private fun SettingsGroupCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(content = content)
    }
}

@Composable
private fun GroupDivider() {
    HorizontalDivider(
        color = MaterialTheme.colorScheme.outlineVariant,
        modifier = Modifier.padding(horizontal = 16.dp)
    )
}

@Composable
fun SectionHeader(title: String) {
    Text(
        text = title.uppercase(Locale.US),
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 6.dp, top = 6.dp, bottom = 2.dp)
    )
}
