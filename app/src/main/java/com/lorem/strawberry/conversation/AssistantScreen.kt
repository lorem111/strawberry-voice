package com.lorem.strawberry.conversation

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.rememberAsyncImagePainter
import com.lorem.strawberry.core.ChatSummary
import com.lorem.strawberry.ui.components.MarkdownText
import com.lorem.strawberry.ui.components.VoiceButtonBars
import com.lorem.strawberry.ui.components.VoiceWaveform
import com.lorem.strawberry.widget.WidgetPinHelper
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private val STARTER_PROMPTS = listOf(
    "Explain something complicated in 20 seconds",
    "Set a timer for 10 minutes",
    "Help me plan my afternoon"
)

internal fun contextualTimeOfDayPrompt(hourOfDay: Int = java.time.LocalTime.now().hour): String = when (hourOfDay) {
    in 5..11 -> "Plan my morning priorities"
    in 12..16 -> "Help me focus this afternoon"
    in 17..21 -> "Unwind and recap my day"
    else -> "Brainstorm a quick idea"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssistantScreen(
    onNavigateToSettings: () -> Unit,
    onNavigateToSignIn: () -> Unit,
    onNavigateToNotes: (startRecording: Boolean) -> Unit = {},
    isSignedIn: Boolean = false,
    guestConnecting: Boolean = false,
    guestError: String? = null,
    onRetryGuestProvisioning: () -> Unit = {},
    onConnectivityRestored: () -> Unit = {},
    autoStartListening: Boolean = false,
    suppressInitialAutoListen: Boolean = false,
    listenTrigger: Int = 0,
    sharedText: String? = null,
    sharedImageUri: Uri? = null,
    onSharedContentConsumed: () -> Unit = {},
    viewModel: AssistantViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val audioLevel by viewModel.audioLevel.collectAsState()
    val chats by viewModel.chats.collectAsState()
    val voiceNotes by viewModel.voiceNotes.collectAsState()
    val activeChatId by viewModel.activeChatId.collectAsState()
    val composerDraft by viewModel.composerDraft.collectAsState()
    val isOnline by viewModel.isOnline.collectAsState()
    val showHabitPrompt by viewModel.showHabitPrompt.collectAsState()
    val context = LocalContext.current
    val activity = context as? Activity
    val lifecycleOwner = LocalLifecycleOwner.current
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val haptics = LocalHapticFeedback.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var composerText by rememberSaveable { mutableStateOf("") }
    var guestBannerDismissed by rememberSaveable { mutableStateOf(false) }
    var didInitialPermissionPrompt by rememberSaveable { mutableStateOf(false) }
    var didInitialAutoListen by rememberSaveable { mutableStateOf(false) }
    var wasEverOffline by remember { mutableStateOf(!isOnline) }

    fun checkMicPermission(): Boolean = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

    var hasPermission by remember { mutableStateOf(checkMicPermission()) }
    var hasPinnedWidget by remember { mutableStateOf(WidgetPinHelper.hasPinnedWidgets(context)) }
    var awaitingWidgetPinResult by rememberSaveable { mutableStateOf(false) }

    // Re-check mic permission and widget pin state whenever the user returns
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasPermission = checkMicPermission()
                val pinnedNow = WidgetPinHelper.hasPinnedWidgets(context)
                hasPinnedWidget = pinnedNow
                if (awaitingWidgetPinResult) {
                    awaitingWidgetPinResult = false
                    if (pinnedNow) {
                        viewModel.onHabitPromptWidgetPinned()
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                message = "Strawberry widget added to your Home screen",
                                duration = SnackbarDuration.Short
                            )
                        }
                    } else {
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                message = "To pin anytime: long-press Home screen → Widgets → Strawberry",
                                duration = SnackbarDuration.Short
                            )
                        }
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun showMicSettingsSnackbar() {
        scope.launch {
            val result = snackbarHostState.showSnackbar(
                message = "Microphone permission is turned off in Android Settings",
                actionLabel = "Settings",
                duration = SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) {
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

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPermission = granted
        viewModel.trackMicPermissionResult(granted)
        if (granted) {
            if (autoStartListening || listenTrigger > 0 || uiState.messages.isEmpty()) {
                didInitialAutoListen = true
                viewModel.startListening()
            }
        } else if (activity != null && !ActivityCompat.shouldShowRequestPermissionRationale(
                activity,
                Manifest.permission.RECORD_AUDIO
            )
        ) {
            showMicSettingsSnackbar()
        }
    }

    fun requestMicPermissionOrOpenSettings() {
        if (didInitialPermissionPrompt &&
            activity != null &&
            !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
        ) {
            showMicSettingsSnackbar()
        } else {
            didInitialPermissionPrompt = true
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Ask for microphone permission once on first fresh launch (not on rotation / settings return)
    LaunchedEffect(Unit) {
        if (!hasPermission && !didInitialPermissionPrompt) {
            didInitialPermissionPrompt = true
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // Handle incoming Android Share Sheet text / images cleanly
    LaunchedEffect(sharedText, sharedImageUri) {
        if (!sharedText.isNullOrBlank() || sharedImageUri != null) {
            if (uiState.isListening) viewModel.stopListening()
            sharedImageUri?.let { viewModel.attachImage(it) }
            sharedText?.trim()?.takeIf { it.isNotEmpty() }?.let { incoming ->
                composerText = if (composerText.isBlank()) incoming else "$composerText\n$incoming"
            }
            onSharedContentConsumed()
        }
    }

    // Auto-start listening once on fresh launch when empty (or explicit voice launch)
    LaunchedEffect(hasPermission, autoStartListening, suppressInitialAutoListen) {
        if (hasPermission && !didInitialAutoListen && !suppressInitialAutoListen && sharedText == null && sharedImageUri == null) {
            if (autoStartListening || (!uiState.isListening && uiState.messages.isEmpty())) {
                didInitialAutoListen = true
                viewModel.startListening()
            }
        }
    }

    // Trigger listening when invoked via ACTION_ASSIST, widget, tile, or singleTask onNewIntent
    LaunchedEffect(listenTrigger) {
        if (listenTrigger > 0) {
            if (hasPermission) {
                viewModel.startListening()
            } else {
                requestMicPermissionOrOpenSettings()
            }
        }
    }

    // Auto-retry guest provisioning & billing ONLY on an offline -> online edge transition
    // (never loops when already online and server fails)
    LaunchedEffect(isOnline) {
        if (!isOnline) {
            wasEverOffline = true
        } else if (wasEverOffline) {
            wasEverOffline = false
            if (guestError != null && !isSignedIn) {
                onRetryGuestProvisioning()
            }
            onConnectivityRestored()
        }
    }

    // Auto-dismiss action confirmation pill after 4 seconds
    LaunchedEffect(uiState.actionNotice) {
        if (uiState.actionNotice != null) {
            delay(4000)
            viewModel.clearActionNotice()
        }
    }

    // Clear focus & keyboard whenever the drawer closes
    LaunchedEffect(drawerState.isClosed) {
        if (drawerState.isClosed) {
            focusManager.clearFocus(force = true)
            keyboard?.hide()
        }
    }

    // Close navigation drawer on system back instead of exiting the app
    BackHandler(enabled = drawerState.isOpen) {
        scope.launch { drawerState.close() }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ChatDrawer(
                chats = chats,
                voiceNotesCount = voiceNotes.size,
                activeChatId = activeChatId,
                canExport = uiState.messages.any { !it.isLoading && !it.isStreaming },
                onNewChat = {
                    composerText = ""
                    viewModel.newChat()
                    scope.launch { drawerState.close() }
                },
                onOpenVoiceNotes = {
                    scope.launch { drawerState.close() }
                    onNavigateToNotes(false)
                },
                onSelectChat = {
                    composerText = ""
                    viewModel.selectChat(it)
                    scope.launch { drawerState.close() }
                },
                onDeleteChat = { viewModel.deleteChat(it) },
                onExportChat = {
                    viewModel.exportActiveChatMarkdown()?.let { exported ->
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, exported)
                        }
                        context.startActivity(Intent.createChooser(sendIntent, "Share conversation"))
                    }
                    scope.launch { drawerState.close() }
                }
            )
        }
    ) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            topBar = {
                FloatingPillTopBar(
                    onOpenDrawer = {
                        focusManager.clearFocus()
                        keyboard?.hide()
                        scope.launch { drawerState.open() }
                    },
                    onOpenNotes = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onNavigateToNotes(false)
                    },
                    onNewChat = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        composerText = ""
                        viewModel.newChat()
                    },
                    onOpenSettings = onNavigateToSettings
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .consumeWindowInsets(padding)
                    .imePadding()
            ) {
                // Offline banner
                AnimatedVisibility(visible = !isOnline) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "You're offline — responses won't work until you reconnect",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                        )
                    }
                }

                // Subtle Guest Mode / connection status banner
                AnimatedVisibility(
                    visible = !isSignedIn && (!guestBannerDismissed || guestConnecting || guestError != null)
                ) {
                    Surface(
                        color = if (guestError != null) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = when {
                                    guestError != null -> guestError
                                    guestConnecting -> "Starting Free Guest Mode…"
                                    else -> "Free Guest Mode"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = if (guestError != null) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = if (guestError != null) 2 else 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            when {
                                guestError != null -> {
                                    TextButton(
                                        onClick = onRetryGuestProvisioning,
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                    ) {
                                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Retry", style = MaterialTheme.typography.labelMedium)
                                    }
                                }
                                guestConnecting -> {
                                    CircularProgressIndicator(
                                        modifier = Modifier
                                            .padding(horizontal = 8.dp)
                                            .size(16.dp),
                                        strokeWidth = 2.dp
                                    )
                                }
                                else -> {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TextButton(
                                            onClick = onNavigateToSignIn,
                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                        ) {
                                            Text("Sign in", style = MaterialTheme.typography.labelMedium)
                                        }
                                        IconButton(
                                            onClick = { guestBannerDismissed = true },
                                            modifier = Modifier.size(28.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Close,
                                                contentDescription = "Dismiss",
                                                modifier = Modifier.size(15.dp),
                                                tint = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Messages list (editorial full-width prose + dark user pills + smart auto-scroll)
                MessagesList(
                    messages = uiState.messages,
                    activeChatId = activeChatId,
                    latestChat = chats.firstOrNull(),
                    voiceNotesCount = voiceNotes.size,
                    onSelectPrompt = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.sendMessage(it)
                    },
                    onContinueChat = { chatId ->
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        composerText = ""
                        viewModel.selectChat(chatId)
                    },
                    onOpenVoiceNotes = { startRecording ->
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onNavigateToNotes(startRecording)
                    },
                    onSpeakMessage = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.speakMessage(it)
                    },
                    onRegenerate = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.regenerateLastReply()
                    },
                    modifier = Modifier.weight(1f)
                )

                // Voice action confirmation pill (e.g. "Timer set for 5m")
                AnimatedVisibility(visible = uiState.actionNotice != null) {
                    uiState.actionNotice?.let { notice ->
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Surface(
                                color = MaterialTheme.colorScheme.primaryContainer,
                                shape = RoundedCornerShape(999.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Text(
                                        text = notice,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                        }
                    }
                }

                // Live voice listening / speaking bar with reactive waveform
                AnimatedVisibility(visible = uiState.isListening || uiState.isSpeaking) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = RoundedCornerShape(20.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            VoiceWaveform(
                                isListening = uiState.isListening,
                                isSpeaking = uiState.isSpeaking,
                                audioLevel = audioLevel,
                                maxHeight = 22.dp,
                                barWidth = 3.dp
                            )
                            Text(
                                text = when {
                                    uiState.partialSpeech.isNotBlank() -> uiState.partialSpeech
                                    uiState.isSpeaking -> "Speaking…"
                                    else -> "Listening…"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            uiState.ttsLatencyMs?.let { latency ->
                                Text(
                                    text = "${latency}ms",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    if (uiState.isSpeaking) viewModel.stopSpeaking()
                                    else viewModel.stopListening()
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    imageVector = if (uiState.isSpeaking) Icons.AutoMirrored.Filled.VolumeOff else Icons.Default.Stop,
                                    contentDescription = if (uiState.isSpeaking) "Stop speaking" else "Stop listening",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }

                // Error card (dismissible)
                uiState.error?.let { error ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        )
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = error,
                                modifier = Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                style = MaterialTheme.typography.bodySmall
                            )
                            IconButton(onClick = { viewModel.clearError() }) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "Dismiss error",
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }

                // Low-profile habit prompt pill for returning users (6+ turns across 2+ sessions,
                // hidden if widget already pinned, on empty chat, or while active)
                AnimatedVisibility(
                    visible = showHabitPrompt &&
                        !hasPinnedWidget &&
                        uiState.messages.isNotEmpty() &&
                        !uiState.isThinking &&
                        !uiState.isListening &&
                        !uiState.isSpeaking
                ) {
                    HabitPromptCard(
                        onPinWidget = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            val requested = WidgetPinHelper.requestPinWidget(context)
                            if (requested) {
                                awaitingWidgetPinResult = true
                            } else {
                                viewModel.onHabitPromptDismissed()
                            }
                        },
                        onDismiss = { viewModel.onHabitPromptDismissed() }
                    )
                }

                // Smart contextual follow-up chips (shown when idle after a reply)
                AnimatedVisibility(
                    visible = !uiState.isThinking &&
                        !uiState.isListening &&
                        !uiState.isSpeaking &&
                        uiState.followUpSuggestions.isNotEmpty()
                ) {
                    val chipScrollState = rememberScrollState()
                    val fadeBg = MaterialTheme.colorScheme.background
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Min)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(chipScrollState)
                                .padding(start = 16.dp, end = 28.dp, top = 4.dp, bottom = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            uiState.followUpSuggestions.forEach { chip ->
                                Surface(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        viewModel.sendMessage(chip)
                                    },
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                ) {
                                    Text(
                                        text = chip,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                                    )
                                }
                            }
                        }
                        if (chipScrollState.canScrollForward) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .width(32.dp)
                                    .fillMaxHeight()
                                    .background(
                                        Brush.horizontalGradient(
                                            colors = listOf(Color.Transparent, fadeBg)
                                        )
                                    )
                            )
                        }
                    }
                }

                // Floating Claude/ChatGPT/Gemini-style composer pill
                ComposerPillBar(
                    text = composerText,
                    onTextChange = { composerText = it },
                    isListening = uiState.isListening,
                    isThinking = uiState.isThinking,
                    audioLevel = audioLevel,
                    hasPermission = hasPermission,
                    pendingImagePaths = composerDraft.imagePaths,
                    importingImageCount = composerDraft.importingCount,
                    draftGeneration = composerDraft.generation,
                    onSendMessage = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.sendMessage(it)
                    },
                    onStopGenerating = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.stopGenerating()
                    },
                    onAttachImage = { viewModel.attachImage(it) },
                    onRemoveImage = { viewModel.removePendingImage(it) },
                    onStartListening = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        viewModel.startListening()
                    },
                    onFinishListening = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        viewModel.finishListening()
                    },
                    onStopListening = {
                        viewModel.stopListening()
                    },
                    onRequestPermission = { requestMicPermissionOrOpenSettings() }
                )
            }
        }
    }
}

@Composable
private fun HabitPromptCard(
    onPinWidget: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(999.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, top = 5.dp, bottom = 5.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "Add Strawberry to your Home screen",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            TextButton(
                onClick = onPinWidget,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.height(28.dp)
            ) {
                Text(
                    text = "Pin widget",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
            IconButton(
                onClick = onDismiss,
                modifier = Modifier.size(26.dp)
            ) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Dismiss",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp)
                )
            }
        }
    }
}

@Composable
private fun FloatingPillTopBar(
    onOpenDrawer: () -> Unit,
    onOpenNotes: () -> Unit,
    onNewChat: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        Surface(
            onClick = onOpenDrawer,
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier
                .size(42.dp)
                .align(Alignment.CenterStart)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Default.Menu,
                    contentDescription = "Chats",
                    tint = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Row(
            modifier = Modifier.align(Alignment.Center),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary)
            )
            Text(
                text = "Strawberry",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        }

        Surface(
            shape = RoundedCornerShape(999.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            modifier = Modifier.align(Alignment.CenterEnd)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onOpenNotes,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        Icons.Default.EditNote,
                        contentDescription = "Voice Notes",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp)
                    )
                }
                IconButton(
                    onClick = onNewChat,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        Icons.Default.Edit,
                        contentDescription = "New chat",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(18.dp)
                    )
                }
                IconButton(
                    onClick = onOpenSettings,
                    modifier = Modifier.size(40.dp)
                ) {
                    Icon(
                        Icons.Default.Settings,
                        contentDescription = "Settings",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ChatDrawer(
    chats: List<ChatSummary>,
    voiceNotesCount: Int,
    activeChatId: Long?,
    canExport: Boolean,
    onNewChat: () -> Unit,
    onOpenVoiceNotes: () -> Unit,
    onSelectChat: (Long) -> Unit,
    onDeleteChat: (Long) -> Unit,
    onExportChat: () -> Unit
) {
    var chatPendingDelete by remember { mutableStateOf<ChatSummary?>(null) }
    var searchQuery by rememberSaveable { mutableStateOf("") }

    val filteredChats = remember(chats, searchQuery) {
        val q = searchQuery.trim()
        if (q.isEmpty()) chats else chats.filter { it.title.contains(q, ignoreCase = true) }
    }

    ModalDrawerSheet(
        drawerContainerColor = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Text(
            text = "Strawberry",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 16.dp)
        )

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = RoundedCornerShape(999.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    Icons.Default.Search,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp)
                )
                Box(modifier = Modifier.weight(1f)) {
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "Search chats",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        singleLine = true,
                        textStyle = TextStyle(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 14.sp
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (searchQuery.isNotEmpty()) {
                    IconButton(
                        onClick = { searchQuery = "" },
                        modifier = Modifier.size(20.dp)
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Clear search",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        val drawerItemColors = NavigationDrawerItemDefaults.colors(
            unselectedContainerColor = Color.Transparent,
            selectedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            selectedTextColor = MaterialTheme.colorScheme.onSurface,
            unselectedTextColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.85f),
            selectedIconColor = MaterialTheme.colorScheme.onSurface,
            unselectedIconColor = MaterialTheme.colorScheme.onSurfaceVariant
        )

        NavigationDrawerItem(
            label = { Text("New chat") },
            icon = { Icon(Icons.Default.Add, contentDescription = null) },
            selected = false,
            colors = drawerItemColors,
            onClick = onNewChat,
            modifier = Modifier.padding(horizontal = 12.dp)
        )

        NavigationDrawerItem(
            label = { Text("Voice Notes") },
            icon = { Icon(Icons.Default.EditNote, contentDescription = null) },
            badge = if (voiceNotesCount > 0) {
                {
                    Text(
                        text = "$voiceNotesCount",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            } else null,
            selected = false,
            colors = drawerItemColors,
            onClick = onOpenVoiceNotes,
            modifier = Modifier.padding(horizontal = 12.dp)
        )

        if (canExport) {
            NavigationDrawerItem(
                label = { Text("Share current chat") },
                icon = { Icon(Icons.Default.Share, contentDescription = null) },
                selected = false,
                colors = drawerItemColors,
                onClick = onExportChat,
                modifier = Modifier.padding(horizontal = 12.dp)
            )
        }

        HorizontalDivider(
            color = MaterialTheme.colorScheme.outlineVariant,
            modifier = Modifier.padding(vertical = 8.dp)
        )

        if (filteredChats.isEmpty()) {
            Text(
                text = if (searchQuery.isNotBlank()) "No matching chats" else "No chats yet",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
            )
        } else {
            LazyColumn(modifier = Modifier.weight(1f)) {
                items(filteredChats, key = { it.id }) { chat ->
                    NavigationDrawerItem(
                        label = {
                            Text(
                                text = chat.title,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        selected = chat.id == activeChatId,
                        colors = drawerItemColors,
                        onClick = { onSelectChat(chat.id) },
                        badge = {
                            IconButton(onClick = { chatPendingDelete = chat }) {
                                Icon(
                                    Icons.Default.Delete,
                                    contentDescription = "Delete chat",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        },
                        modifier = Modifier.padding(horizontal = 12.dp)
                    )
                }
            }
        }
    }

    chatPendingDelete?.let { chat ->
        AlertDialog(
            onDismissRequest = { chatPendingDelete = null },
            title = { Text("Delete chat") },
            text = { Text("Delete \"${chat.title}\"? This can't be undone.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteChat(chat.id)
                        chatPendingDelete = null
                    }
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { chatPendingDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun ComposerPillBar(
    text: String,
    onTextChange: (String) -> Unit,
    isListening: Boolean,
    isThinking: Boolean,
    audioLevel: Float,
    hasPermission: Boolean,
    pendingImagePaths: List<String>,
    importingImageCount: Int,
    draftGeneration: Long,
    onSendMessage: (String) -> Boolean,
    onStopGenerating: () -> Unit,
    onAttachImage: (Uri) -> Unit,
    onRemoveImage: (String) -> Unit,
    onStartListening: () -> Unit,
    onFinishListening: () -> Unit,
    onStopListening: () -> Unit,
    onRequestPermission: () -> Unit
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    var showAttachMenu by remember { mutableStateOf(false) }
    var pendingCameraUriString by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingCameraDraftGen by rememberSaveable { mutableStateOf<Long?>(null) }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = ComposerDraft.MAX_ATTACHMENTS)
    ) { uris ->
        uris.forEach(onAttachImage)
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = pendingCameraUriString?.let { Uri.parse(it) }
        val capturedGen = pendingCameraDraftGen
        pendingCameraUriString = null
        pendingCameraDraftGen = null
        if (success && uri != null && (capturedGen == null || capturedGen == draftGeneration)) {
            onAttachImage(uri)
        }
    }

    fun launchCameraCapture() {
        runCatching {
            val dir = File(context.cacheDir, "camera").apply { mkdirs() }
            val photoFile = File(dir, "capture_${System.currentTimeMillis()}.jpg")
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                photoFile
            )
            pendingCameraUriString = uri.toString()
            pendingCameraDraftGen = draftGeneration
            cameraLauncher.launch(uri)
        }.onFailure {
            pendingCameraUriString = null
            pendingCameraDraftGen = null
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        if (pendingImagePaths.isNotEmpty() || importingImageCount > 0) {
            Row(
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 6.dp, bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                pendingImagePaths.forEach { path ->
                    Box {
                        Image(
                            painter = rememberAsyncImagePainter(File(path)),
                            contentDescription = "Attached image",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(68.dp)
                                .clip(RoundedCornerShape(14.dp))
                        )
                        IconButton(
                            onClick = { onRemoveImage(path) },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(22.dp)
                                .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.7f), CircleShape)
                        ) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = "Remove image",
                                tint = Color.White,
                                modifier = Modifier.size(14.dp)
                            )
                        }
                    }
                }
                repeat(importingImageCount) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.size(68.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = RoundedCornerShape(28.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box {
                    IconButton(
                        onClick = {
                            if (isListening) onStopListening()
                            showAttachMenu = true
                        },
                        enabled = (pendingImagePaths.size + importingImageCount) < ComposerDraft.MAX_ATTACHMENTS,
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(
                            Icons.Default.Add,
                            contentDescription = "Attach photo or take picture",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = showAttachMenu,
                        onDismissRequest = { showAttachMenu = false },
                        modifier = Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    ) {
                        DropdownMenuItem(
                            text = { Text("Take photo", color = MaterialTheme.colorScheme.onSurface) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.PhotoCamera,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            onClick = {
                                showAttachMenu = false
                                launchCameraCapture()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Photo library", color = MaterialTheme.colorScheme.onSurface) },
                            leadingIcon = {
                                Icon(
                                    Icons.Default.PhotoLibrary,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurface
                                )
                            },
                            onClick = {
                                showAttachMenu = false
                                imagePicker.launch(
                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                )
                            }
                        )
                    }
                }

                val canSend = importingImageCount == 0 && (text.isNotBlank() || pendingImagePaths.isNotEmpty())
                val submitCurrentInput = {
                    if (!isThinking && canSend && onSendMessage(text)) {
                        onTextChange("")
                    }
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    contentAlignment = Alignment.CenterStart
                ) {
                    if (text.isEmpty()) {
                        Text(
                            text = "Ask Strawberry",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            fontSize = 16.sp
                        )
                    }
                    BasicTextField(
                        value = text,
                        onValueChange = { next ->
                            if (isListening && next.isNotEmpty()) {
                                onStopListening()
                            }
                            onTextChange(next)
                        },
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = { submitCurrentInput() }
                        ),
                        textStyle = TextStyle(
                            color = MaterialTheme.colorScheme.onSurface,
                            fontSize = 16.sp,
                            lineHeight = 22.sp
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        modifier = Modifier
                            .fillMaxWidth()
                            .onPreviewKeyEvent { keyEvent ->
                                val isEnter = keyEvent.key == Key.Enter || keyEvent.key == Key.NumPadEnter
                                if (isEnter && !keyEvent.isShiftPressed && keyEvent.type == KeyEventType.KeyDown) {
                                    submitCurrentInput()
                                    true
                                } else {
                                    false
                                }
                            }
                            .onFocusChanged { state ->
                                if (state.isFocused && isListening) {
                                    onStopListening()
                                }
                            }
                    )
                }

                when {
                    isThinking -> {
                        FilledIconButton(
                            onClick = onStopGenerating,
                            modifier = Modifier.size(40.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.onSurface,
                                contentColor = MaterialTheme.colorScheme.surface
                            )
                        ) {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = "Stop generating",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    canSend || importingImageCount > 0 -> {
                        FilledIconButton(
                            onClick = {
                                if (onSendMessage(text)) {
                                    onTextChange("")
                                }
                            },
                            enabled = canSend,
                            modifier = Modifier.size(40.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.onSurface,
                                contentColor = MaterialTheme.colorScheme.surface,
                                disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        ) {
                            Icon(
                                Icons.Default.ArrowUpward,
                                contentDescription = if (canSend) "Send" else "Importing image",
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    else -> {
                        Surface(
                            onClick = {
                                focusManager.clearFocus()
                                when {
                                    !hasPermission -> onRequestPermission()
                                    isListening -> onFinishListening()
                                    else -> onStartListening()
                                }
                            },
                            shape = CircleShape,
                            color = if (isListening) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier
                                .size(40.dp)
                                .semantics {
                                    contentDescription = if (isListening) "Stop listening" else "Start voice input"
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                VoiceButtonBars(
                                    isActive = isListening,
                                    audioLevel = audioLevel,
                                    color = if (isListening) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.surface
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MessagesList(
    messages: List<Message>,
    activeChatId: Long? = null,
    latestChat: ChatSummary? = null,
    voiceNotesCount: Int = 0,
    onSelectPrompt: (String) -> Unit = {},
    onContinueChat: (Long) -> Unit = {},
    onOpenVoiceNotes: (startRecording: Boolean) -> Unit = {},
    onSpeakMessage: (String) -> Unit = {},
    onRegenerate: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val isNearBottom by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex <= 1 && listState.firstVisibleItemScrollOffset < 120
        }
    }

    // Reset scroll to latest message whenever switching chats
    LaunchedEffect(activeChatId) {
        if (messages.isNotEmpty()) {
            listState.scrollToItem(0)
        }
    }

    // Only auto-scroll on new messages when the user is already near the bottom (never hijack reading!)
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty() && isNearBottom) {
            listState.animateScrollToItem(0)
        }
    }

    if (messages.isEmpty()) {
        val isReturningHome = latestChat != null || voiceNotesCount > 0
        val timeOfDayPrompt = remember { contextualTimeOfDayPrompt() }

        Column(
            modifier = modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = "Strawberry",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Speak or type to start a conversation",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            Spacer(modifier = Modifier.height(26.dp))
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth()
            ) {
                if (!isReturningHome) {
                    STARTER_PROMPTS.forEach { prompt ->
                        Surface(
                            onClick = { onSelectPrompt(prompt) },
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text(
                                text = prompt,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                            )
                        }
                    }
                } else {
                    if (latestChat != null) {
                        Surface(
                            onClick = { onContinueChat(latestChat.id) },
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text(
                                text = "Continue: ${latestChat.title}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                            )
                        }
                    } else {
                        Surface(
                            onClick = { onOpenVoiceNotes(false) },
                            shape = RoundedCornerShape(999.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        ) {
                            Text(
                                text = "Voice notes ($voiceNotesCount)",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                            )
                        }
                    }

                    Surface(
                        onClick = { onOpenVoiceNotes(true) },
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                Icons.Default.Mic,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "Quick voice note",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    Surface(
                        onClick = { onSelectPrompt(timeOfDayPrompt) },
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Text(
                            text = timeOfDayPrompt,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                    }
                }
            }
        }
    } else {
        val reversed = remember(messages) { messages.reversed() }
        val latestAssistantIndex = remember(reversed) {
            reversed.indexOfFirst { !it.isUser && !it.isLoading && !it.isStreaming }
        }
        Box(modifier = modifier) {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                state = listState,
                reverseLayout = true,
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp, Alignment.Bottom)
            ) {
                itemsIndexed(
                    items = reversed,
                    key = { idx, msg -> msg.id.ifBlank { "fallback_${reversed.size - idx}_${msg.isUser}" } }
                ) { idx, message ->
                    if (message.isUser) {
                        UserMessagePill(message = message)
                    } else {
                        AssistantEditorialMessage(
                            message = message,
                            isLatestAssistant = idx == latestAssistantIndex,
                            onSpeak = { onSpeakMessage(message.content) },
                            onRegenerate = onRegenerate
                        )
                    }
                }
            }

            // Subtle Claude/ChatGPT jump-to-bottom pill when scrolled up (corner-aligned to avoid text overlap)
            androidx.compose.animation.AnimatedVisibility(
                visible = !isNearBottom,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = 12.dp)
            ) {
                Surface(
                    onClick = { scope.launch { listState.animateScrollToItem(0) } },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    shadowElevation = 4.dp,
                    modifier = Modifier.size(36.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Default.ArrowDownward,
                            contentDescription = "Scroll to bottom",
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UserMessagePill(message: Message) {
    Box(
        modifier = Modifier.fillMaxWidth(),
        contentAlignment = Alignment.CenterEnd
    ) {
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.widthIn(max = 300.dp)
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                message.imagePaths.forEach { path ->
                    Image(
                        painter = rememberAsyncImagePainter(File(path)),
                        contentDescription = "Attached image",
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp)
                            .padding(bottom = if (message.content.isNotBlank()) 8.dp else 0.dp)
                            .clip(RoundedCornerShape(14.dp))
                    )
                }
                if (message.content.isNotBlank()) {
                    Text(
                        text = message.content,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontSize = 16.sp,
                        lineHeight = 22.sp
                    )
                }
            }
        }
    }
}

@Composable
private fun AssistantEditorialMessage(
    message: Message,
    isLatestAssistant: Boolean,
    onSpeak: () -> Unit,
    onRegenerate: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val haptics = LocalHapticFeedback.current
    var copied by remember { mutableStateOf(false) }

    LaunchedEffect(copied) {
        if (copied) {
            delay(1600)
            copied = false
        }
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (message.isLoading) {
            LoadingDots(modifier = Modifier.padding(vertical = 8.dp))
        } else {
            MarkdownText(
                markdown = message.content,
                textColor = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.fillMaxWidth()
            )

            // Subtle Claude/ChatGPT/Gemini action row (hidden while still streaming in)
            if (!message.isStreaming) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.padding(top = 2.dp)
                ) {
                    IconButton(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            clipboard.setText(AnnotatedString(message.content))
                            copied = true
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                            contentDescription = "Copy",
                            tint = if (copied) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    IconButton(
                        onClick = onSpeak,
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                            contentDescription = "Read aloud",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp)
                        )
                    }

                    IconButton(
                        onClick = {
                            val intent = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, message.content)
                            }
                            context.startActivity(Intent.createChooser(intent, "Share reply"))
                        },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Share,
                            contentDescription = "Share",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    if (isLatestAssistant) {
                        IconButton(
                            onClick = onRegenerate,
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Regenerate",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(19.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun LoadingDots(modifier: Modifier = Modifier) {
    val infiniteTransition = rememberInfiniteTransition(label = "loading")

    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        repeat(3) { index ->
            val scale by infiniteTransition.animateFloat(
                initialValue = 0.5f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(320),
                    repeatMode = RepeatMode.Reverse,
                    initialStartOffset = StartOffset(index * 110)
                ),
                label = "dot_$index"
            )

            Box(
                modifier = Modifier
                    .size(7.dp)
                    .scale(scale)
                    .background(
                        MaterialTheme.colorScheme.onSurfaceVariant,
                        CircleShape
                    )
            )
        }
    }
}
