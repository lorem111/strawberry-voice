package com.lorem.strawberry

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.lorem.strawberry.audio.CarBluetoothReceiver
import com.lorem.strawberry.auth.AuthService
import com.lorem.strawberry.auth.GoogleSignInManager
import com.lorem.strawberry.auth.GuestProvisionErrorKind
import com.lorem.strawberry.auth.GuestProvisionException
import com.lorem.strawberry.auth.SecureStorage
import com.lorem.strawberry.auth.SignInScreen
import com.lorem.strawberry.billing.BillingManager
import com.lorem.strawberry.billing.PaywallScreen
import com.lorem.strawberry.conversation.AssistantScreen
import com.lorem.strawberry.conversation.ConversationOrchestrator
import com.lorem.strawberry.conversation.ConversationState
import com.lorem.strawberry.core.ChatStore
import com.lorem.strawberry.di.EngineRegistry
import com.lorem.strawberry.memory.MemoryRepository
import com.lorem.strawberry.notes.VoiceNoteStore
import com.lorem.strawberry.notes.VoiceNotesScreen
import com.lorem.strawberry.review.ReviewPromptManager
import com.lorem.strawberry.settings.AppSettings
import com.lorem.strawberry.settings.DebugLogScreen
import com.lorem.strawberry.settings.LlmModelId
import com.lorem.strawberry.settings.SettingsDataStore
import com.lorem.strawberry.settings.SettingsScreen
import com.lorem.strawberry.telemetry.ActivationTelemetry
import com.lorem.strawberry.telemetry.UsageLogger
import com.lorem.strawberry.ui.theme.StrawberryTheme
import com.lorem.strawberry.widget.StrawberryWidgetProvider
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

private const val TAG = "MainActivity"
private const val ENTITLEMENT_SYNC_INTERVAL_MS = 15L * 60 * 1000

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var settingsDataStore: SettingsDataStore

    @Inject
    lateinit var secureStorage: SecureStorage

    @Inject
    lateinit var authService: AuthService

    @Inject
    lateinit var billingManager: BillingManager

    @Inject
    lateinit var engineRegistry: EngineRegistry

    @Inject
    lateinit var orchestrator: ConversationOrchestrator

    @Inject
    lateinit var reviewPromptManager: ReviewPromptManager

    @Inject
    lateinit var activationTelemetry: ActivationTelemetry

    @Inject
    lateinit var chatStore: ChatStore

    @Inject
    lateinit var voiceNoteStore: VoiceNoteStore

    @Inject
    lateinit var memoryRepository: MemoryRepository

    @Inject
    lateinit var appScope: CoroutineScope

    private data class SharedPayload(
        val id: Long,
        val text: String? = null,
        val imageUri: Uri? = null
    )

    private val listenRequestCounter = MutableStateFlow(0)
    private val voiceNoteRequestCounter = MutableStateFlow(0)
    private val sharedPayloadFlow = MutableStateFlow<SharedPayload?>(null)
    private val isAssistOrShortcutLaunch = MutableStateFlow(false)
    private val entitlementSyncInFlight = AtomicBoolean(false)
    @Volatile private var lastEntitlementSyncMs: Long = 0L

    override fun onStart() {
        super.onStart()
        reviewPromptManager.onForegroundSessionStart()
        syncEntitlementIfNeeded()
    }

    private fun syncEntitlementIfNeeded() {
        if (!secureStorage.isSignedIn) return
        val sessionToken = secureStorage.sessionToken?.takeIf { it.isNotBlank() } ?: return
        val now = System.currentTimeMillis()
        if (now - lastEntitlementSyncMs < ENTITLEMENT_SYNC_INTERVAL_MS) return
        if (!entitlementSyncInFlight.compareAndSet(false, true)) return

        val gen = secureStorage.currentAuthGeneration
        appScope.launch {
            try {
                authService.fetchEntitlement(sessionToken).onSuccess { resp ->
                    lastEntitlementSyncMs = System.currentTimeMillis()
                    if (resp.tier != null || resp.featureFlags != null || resp.proSource != null) {
                        val updated = secureStorage.updateEntitlement(
                            tier = resp.tier,
                            proSource = resp.proSource,
                            promoCampaign = resp.promoCampaign,
                            proExpiresAt = resp.proExpiresAt,
                            featureFlags = resp.featureFlags,
                            expectedGeneration = gen
                        )
                        if (updated && secureStorage.hasFeatureFlag(SecureStorage.FLAG_GEMINI_SEARCH)) {
                            settingsDataStore.enableWebSearchIfNotOverridden()
                        }
                    }
                }
            } finally {
                entitlementSyncInFlight.set(false)
            }
        }
    }

    override fun onStop() {
        reviewPromptManager.onBackgrounded()
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )

        if (savedInstanceState == null) {
            extractSharePayload(intent)?.let { sharedPayloadFlow.value = it }
            trackCarBtNotificationIfPresent(intent)
            activationTelemetry.trackAppFirstOpenIfNeeded(entryPoint = resolveEntryPoint(intent))
        }

        val launchFromVoiceNote = shouldStartVoiceNote(intent)
        val launchFromAssistOrShortcut = !launchFromVoiceNote && shouldAutoListen(intent)
        isAssistOrShortcutLaunch.value = launchFromAssistOrShortcut || launchFromVoiceNote
        // Only honor auto-start on fresh launch (not activity recreation after rotation)
        val autoStartListening = savedInstanceState == null && launchFromAssistOrShortcut
        val autoStartVoiceNote = savedInstanceState == null && launchFromVoiceNote

        setContent {
            StrawberryTheme {
                val listenTrigger by listenRequestCounter.collectAsState()
                val voiceNoteTrigger by voiceNoteRequestCounter.collectAsState()
                val sharedPayload by sharedPayloadFlow.collectAsState()
                val isAssistLaunch by isAssistOrShortcutLaunch.collectAsState()
                val shouldReview by reviewPromptManager.shouldPromptReview.collectAsState()
                val convState by orchestrator.state.collectAsState()
                val appSettings by settingsDataStore.settings.collectAsState(initial = com.lorem.strawberry.settings.AppSettings())

                // Calm review prompt: wait until conversation is smoothly Idle for 2.5s,
                // never interrupt Car Mode (driving safety) or cold/warm ACTION_ASSIST launches.
                LaunchedEffect(shouldReview, convState, appSettings.carMode, isAssistLaunch) {
                    if (shouldReview && convState is ConversationState.Idle && !isAssistLaunch && !appSettings.carMode) {
                        delay(2500)
                        if (orchestrator.state.value is ConversationState.Idle &&
                            !isAssistOrShortcutLaunch.value &&
                            !appSettings.carMode
                        ) {
                            reviewPromptManager.launchIfEligible(
                                activity = this@MainActivity,
                                isCarMode = appSettings.carMode
                            )
                        }
                    }
                }

                MainNavigation(
                    settingsDataStore = settingsDataStore,
                    secureStorage = secureStorage,
                    authService = authService,
                    billingManager = billingManager,
                    engineRegistry = engineRegistry,
                    orchestrator = orchestrator,
                    chatStore = chatStore,
                    voiceNoteStore = voiceNoteStore,
                    memoryRepository = memoryRepository,
                    activationTelemetry = activationTelemetry,
                    appScope = appScope,
                    autoStartListening = autoStartListening,
                    autoStartVoiceNote = autoStartVoiceNote,
                    listenTrigger = listenTrigger,
                    voiceNoteTrigger = voiceNoteTrigger,
                    sharedText = sharedPayload?.text,
                    sharedImageUri = sharedPayload?.imageUri,
                    onSharedContentConsumed = { sharedPayloadFlow.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractSharePayload(intent)?.let { sharedPayloadFlow.value = it }
        trackCarBtNotificationIfPresent(intent)
        val fromVoiceNote = shouldStartVoiceNote(intent)
        val fromAssistOrShortcut = !fromVoiceNote && shouldAutoListen(intent)
        isAssistOrShortcutLaunch.value = fromAssistOrShortcut || fromVoiceNote
        if (fromVoiceNote) {
            voiceNoteRequestCounter.value += 1
        } else if (fromAssistOrShortcut) {
            listenRequestCounter.value += 1
        }
    }

    private fun trackCarBtNotificationIfPresent(intent: Intent?) {
        if (intent?.getBooleanExtra(CarBluetoothReceiver.EXTRA_FROM_CAR_BT_NOTIFICATION, false) == true) {
            val action = intent.getStringExtra(CarBluetoothReceiver.EXTRA_CAR_BT_ACTION)
                ?: if (shouldStartVoiceNote(intent)) "voice_note" else "talk"
            activationTelemetry.trackCarBtNotificationTapped(action)
        }
    }

    private fun resolveEntryPoint(intent: Intent?): String = when {
        intent?.getBooleanExtra(CarBluetoothReceiver.EXTRA_FROM_CAR_BT_NOTIFICATION, false) == true -> "car_bt"
        shouldStartVoiceNote(intent) -> "voice_note"
        intent?.action == Intent.ACTION_ASSIST -> "assist"
        intent?.getBooleanExtra("AUTO_START_LISTENING", false) == true -> "shortcut"
        intent?.action == Intent.ACTION_SEND -> "share"
        else -> "launcher"
    }

    private fun shouldStartVoiceNote(intent: Intent?): Boolean {
        if (intent == null) return false
        return intent.getBooleanExtra(StrawberryWidgetProvider.EXTRA_START_VOICE_NOTE, false) ||
            intent.action == StrawberryWidgetProvider.ACTION_START_VOICE_NOTE
    }

    @Suppress("DEPRECATION")
    private fun extractSharePayload(intent: Intent?): SharedPayload? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() }
        val extraStreamUri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
        }
        val clipUri = if (extraStreamUri == null) {
            intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        } else null
        val imageUri = extraStreamUri ?: clipUri
        if (text == null && imageUri == null) return null
        return SharedPayload(id = System.nanoTime(), text = text, imageUri = imageUri)
    }

    private fun shouldAutoListen(intent: Intent?): Boolean {
        if (intent == null) return false
        return intent.getBooleanExtra("AUTO_START_LISTENING", false) ||
            intent.action == Intent.ACTION_ASSIST
    }
}

@Composable
fun MainNavigation(
    settingsDataStore: SettingsDataStore,
    secureStorage: SecureStorage,
    authService: AuthService,
    billingManager: BillingManager,
    engineRegistry: EngineRegistry,
    orchestrator: ConversationOrchestrator,
    chatStore: ChatStore,
    voiceNoteStore: VoiceNoteStore,
    memoryRepository: MemoryRepository,
    activationTelemetry: ActivationTelemetry,
    appScope: CoroutineScope,
    autoStartListening: Boolean = false,
    autoStartVoiceNote: Boolean = false,
    listenTrigger: Int = 0,
    voiceNoteTrigger: Int = 0,
    sharedText: String? = null,
    sharedImageUri: Uri? = null,
    onSharedContentConsumed: () -> Unit = {}
) {
    val navController = rememberNavController()
    val settings by settingsDataStore.settings.collectAsState(initial = AppSettings())
    val memories by memoryRepository.memories.collectAsState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val guestMutex = remember { Mutex() }

    // Reactive auth & subscription snapshot updated whenever SecureStorage changes
    var isSignedIn by remember { mutableStateOf(secureStorage.isSignedIn) }
    var isPro by remember { mutableStateOf(secureStorage.isPro) }
    var proSource by remember { mutableStateOf(secureStorage.proSource) }
    var proExpiresAt by remember { mutableStateOf(secureStorage.proExpiresAt) }
    val billingState by billingManager.uiState.collectAsState()
    var returnToPaywallAfterSignIn by rememberSaveable { mutableStateOf(false) }
    var guestConnecting by remember { mutableStateOf(false) }
    var guestError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        secureStorage.changes.collect {
            isSignedIn = secureStorage.isSignedIn
            isPro = secureStorage.isPro
            proSource = secureStorage.proSource
            proExpiresAt = secureStorage.proExpiresAt
            if (secureStorage.isSignedIn && secureStorage.hasFeatureFlag(SecureStorage.FLAG_GEMINI_SEARCH)) {
                settingsDataStore.enableWebSearchIfNotOverridden()
            }
        }
    }

    // Initialize Google Play Billing for all users (guests + signed-in) so Pro offers load smoothly
    LaunchedEffect(isSignedIn) {
        billingManager.initialize()
    }

    // If invoked via Widget / Quick Settings Tile / ASSIST / Share Sheet while on another screen, return to Assistant
    LaunchedEffect(listenTrigger, sharedText, sharedImageUri) {
        if ((listenTrigger > 0 || sharedText != null || sharedImageUri != null) &&
            navController.currentDestination?.route != "assistant"
        ) {
            navController.popBackStack("assistant", inclusive = false)
        }
    }

    // If invoked via Widget "Note" button or Car BT "Voice Note" action, open Voice Notes directly into recording
    LaunchedEffect(autoStartVoiceNote, voiceNoteTrigger) {
        if (autoStartVoiceNote || voiceNoteTrigger > 0) {
            orchestrator.stopListening()
            navController.navigate("notes?record=true") {
                launchSingleTop = true
            }
        }
    }

    suspend fun ensureGuestCredentials() = guestMutex.withLock {
        if (secureStorage.hasAnyCredentials() || secureStorage.isSignedIn) {
            guestConnecting = false
            guestError = null
            return@withLock
        }
        val gen = secureStorage.currentAuthGeneration
        guestConnecting = true
        guestError = null
        val installId = secureStorage.getOrCreateInstallId()
        Log.d(TAG, "Provisioning Guest Mode credentials...")
        authService.provisionGuest(installId).fold(
            onSuccess = { resp ->
                val key = resp.openRouterKey
                if (!key.isNullOrBlank()) {
                    val saved = secureStorage.saveGuestCredentials(key, expectedGeneration = gen)
                    if (saved) {
                        settingsDataStore.updateLlmModel(resp.defaultModel ?: LlmModelId.GUEST_FREE)
                        Log.d(TAG, "Guest Mode ready")
                    }
                    activationTelemetry.trackGuestProvisionResult(status = "ok")
                } else {
                    guestError = "Strawberry is temporarily busy — please tap Retry."
                    activationTelemetry.trackGuestProvisionResult(
                        status = GuestProvisionErrorKind.SERVER_BUSY.telemetryStatus,
                        errorKind = "empty_key"
                    )
                }
                guestConnecting = false
            },
            onFailure = { e ->
                val provisionErr = e as? GuestProvisionException
                val kind = provisionErr?.kind ?: GuestProvisionErrorKind.OFFLINE
                Log.w(TAG, "Guest provisioning failed (${kind.telemetryStatus}): ${e.message}")
                if (!secureStorage.isSignedIn) {
                    guestError = provisionErr?.userMessage
                        ?: "You appear to be offline — check your internet connection."
                }
                activationTelemetry.trackGuestProvisionResult(
                    status = kind.telemetryStatus,
                    errorKind = provisionErr?.httpStatus?.let { "http_$it" }
                )
                guestConnecting = false
            }
        )
    }

    // Boot directly into the assistant: provision Guest Mode automatically if no credentials exist,
    // or refresh legacy signed-in sessions silently.
    LaunchedEffect(Unit) {
        UsageLogger.setUserEmail(secureStorage.userEmail)
        UsageLogger.setSessionToken(secureStorage.sessionToken)

        // Idempotent DB v1->v2/v3 upgrade adoption for already signed-in users
        if (secureStorage.isSignedIn) {
            chatStore.adoptGuestChatsToCurrentOwner()
            voiceNoteStore.adoptGuestNotesToCurrentOwner()
        }

        if (!secureStorage.hasAnyCredentials()) {
            ensureGuestCredentials()
        } else if (secureStorage.hasValidCredentials() && secureStorage.isSessionExpiringSoon()) {
            val gen = secureStorage.currentAuthGeneration
            val expectedEmail = secureStorage.userEmail?.trim()?.lowercase()
            if (expectedEmail != null) {
                GoogleSignInManager(context).silentSignIn().fold(
                    onSuccess = { idToken ->
                        authService.authenticate(idToken).fold(
                            onSuccess = { resp ->
                                val respEmail = resp.user?.email?.trim()?.lowercase()
                                // Never silently switch to a different Google identity or accept a missing email
                                if (respEmail != null && respEmail == expectedEmail) {
                                    if (secureStorage.saveAuthResponse(resp, expectedGeneration = gen)) {
                                        UsageLogger.setUserEmail(resp.user?.email)
                                        UsageLogger.setSessionToken(secureStorage.sessionToken)
                                    }
                                } else {
                                    Log.w(TAG, "Skipped silent session renewal: account mismatch or missing email")
                                }
                            },
                            onFailure = { /* Keep working with existing key; Local TTS fallback handles voice. */ }
                        )
                    },
                    onFailure = { /* Silent re-auth unavailable; Local TTS fallback handles voice. */ }
                )
            }
        }
    }

    NavHost(navController = navController, startDestination = "assistant") {
        composable("assistant") {
            AssistantScreen(
                onNavigateToSettings = { navController.navigate("settings") },
                onNavigateToSignIn = { navController.navigate("signin") },
                onNavigateToNotes = { startRecording ->
                    navController.navigate("notes?record=$startRecording")
                },
                isSignedIn = isSignedIn,
                guestConnecting = guestConnecting,
                guestError = guestError,
                onRetryGuestProvisioning = { scope.launch { ensureGuestCredentials() } },
                onConnectivityRestored = {
                    if (!billingState.storeProductsLoaded) {
                        billingManager.initialize()
                    }
                },
                autoStartListening = autoStartListening && !autoStartVoiceNote,
                suppressInitialAutoListen = autoStartVoiceNote,
                listenTrigger = listenTrigger,
                sharedText = sharedText,
                sharedImageUri = sharedImageUri,
                onSharedContentConsumed = onSharedContentConsumed
            )
        }
        composable(
            route = "notes?record={record}",
            arguments = listOf(
                navArgument("record") {
                    type = NavType.BoolType
                    defaultValue = false
                }
            )
        ) { backStackEntry ->
            val startRecording = backStackEntry.arguments?.getBoolean("record") ?: false
            VoiceNotesScreen(
                autoStartRecording = startRecording,
                recordTrigger = voiceNoteTrigger,
                onNavigateBack = { navController.popBackStack() },
                onAskStrawberry = { prompt ->
                    orchestrator.newChat()
                    orchestrator.sendTextMessage(prompt)
                    navController.popBackStack("assistant", inclusive = false)
                }
            )
        }
        composable("signin") {
            SignInScreen(
                onSignInComplete = {
                    guestConnecting = false
                    guestError = null
                    scope.launch {
                        chatStore.adoptGuestChatsToCurrentOwner()
                        voiceNoteStore.adoptGuestNotesToCurrentOwner()
                        if (LlmModelId.isFreeModel(settings.llmModel)) {
                            settingsDataStore.updateLlmModel(LlmModelId.SIGNED_IN_DEFAULT)
                        }
                    }
                    if (returnToPaywallAfterSignIn) {
                        returnToPaywallAfterSignIn = false
                        navController.popBackStack()
                    } else {
                        navController.navigate("assistant") {
                            popUpTo("assistant") { inclusive = true }
                        }
                    }
                },
                onContinueAsGuest = {
                    returnToPaywallAfterSignIn = false
                    scope.launch { ensureGuestCredentials() }
                    if (!navController.popBackStack()) {
                        navController.navigate("assistant") {
                            popUpTo(0) { inclusive = true }
                        }
                    }
                }
            )
        }
        composable("paywall") {
            PaywallScreen(
                billingManager = billingManager,
                isSignedIn = isSignedIn,
                onPaywallViewed = { activationTelemetry.trackPaywallViewed() },
                onNavigateBack = { navController.popBackStack() },
                onNavigateToSignIn = {
                    returnToPaywallAfterSignIn = true
                    navController.navigate("signin")
                }
            )
        }
        composable("settings") {
            SettingsScreen(
                settings = settings,
                secureStorage = secureStorage,
                isSignedIn = isSignedIn,
                isPro = isPro,
                proSource = proSource,
                proExpiresAt = proExpiresAt,
                showUpgradeBanner = billingState.storeProductsLoaded,
                monthlyPriceLabel = billingState.monthlyOffer.formattedPrice,
                onNavigateBack = {
                    engineRegistry.stopPreview()
                    navController.popBackStack()
                },
                onNavigateToSignIn = {
                    engineRegistry.stopPreview()
                    returnToPaywallAfterSignIn = false
                    navController.navigate("signin")
                },
                onNavigateToPaywall = {
                    engineRegistry.stopPreview()
                    navController.navigate("paywall")
                },
                onUpdateTtsEngine = { scope.launch { settingsDataStore.updateTtsEngine(it) } },
                onUpdateCartesiaVoice = { scope.launch { settingsDataStore.updateCartesiaVoice(it) } },
                onUpdateSpeechRate = { scope.launch { settingsDataStore.updateSpeechRate(it) } },
                onPreviewVoice = { voiceId -> engineRegistry.previewVoice(voiceId) },
                onStopPreview = { engineRegistry.stopPreview() },
                onUpdateVoiceFollowUpLoop = { scope.launch { settingsDataStore.updateVoiceFollowUpLoop(it) } },
                onUpdateContinuousListening = { scope.launch { settingsDataStore.updateContinuousListening(it) } },
                onUpdateCarMode = { scope.launch { settingsDataStore.updateCarMode(it) } },
                onUpdateCarBluetoothPrompt = { scope.launch { settingsDataStore.updateCarBluetoothPrompt(it) } },
                onUpdateGeminiSearch = { scope.launch { settingsDataStore.updateGeminiSearch(it, userInitiated = true) } },
                onUpdateBargeIn = { scope.launch { settingsDataStore.updateBargeIn(it) } },
                onUpdateSpeakTypedReplies = { scope.launch { settingsDataStore.updateSpeakTypedReplies(it) } },
                onPinHomeScreenWidget = {
                    scope.launch { settingsDataStore.dismissHabitPrompt() }
                    activationTelemetry.trackWidgetPinned(entryPoint = "settings")
                },
                memories = memories,
                onAddMemory = { fact -> scope.launch { memoryRepository.addMemory(fact) } },
                onRemoveMemory = { fact -> scope.launch { memoryRepository.removeMemory(fact) } },
                onClearMemories = { scope.launch { memoryRepository.clearAll() } },
                onNavigateToDebugLog = {
                    engineRegistry.stopPreview()
                    navController.navigate("debuglog")
                },
                onOpenDefaultAssistantSetup = {
                    scope.launch { settingsDataStore.dismissHabitPrompt() }
                    activationTelemetry.trackShortcutSetupCompleted(entryPoint = "settings")
                },
                onDeleteAccount = {
                    engineRegistry.stopPreview()
                    val token = secureStorage.sessionToken
                    if (token.isNullOrBlank()) {
                        Result.failure(Exception("Please sign in again to delete your account."))
                    } else {
                        val appContext = context.applicationContext
                        appScope.async {
                            val res = authService.deleteAccount(token)
                            if (res.isSuccess) {
                                withContext(NonCancellable) {
                                    chatStore.deleteAllChatsForCurrentOwner()
                                    voiceNoteStore.deleteNotesForCurrentOwner()
                                    memoryRepository.clearAll()
                                    orchestrator.newChat()
                                    GoogleSignInManager(appContext).signOut()
                                    secureStorage.clearAll(keepInstallId = true)
                                    UsageLogger.setUserEmail(null)
                                    UsageLogger.setSessionToken(null)
                                    settingsDataStore.updateLlmModel(LlmModelId.GUEST_FREE)
                                    settingsDataStore.resetWebSearchForSignOut()
                                }
                                appScope.launch { ensureGuestCredentials() }
                                runCatching {
                                    navController.navigate("assistant") {
                                        popUpTo("assistant") { inclusive = true }
                                    }
                                }
                                Result.success(Unit)
                            } else {
                                Result.failure(res.exceptionOrNull() ?: Exception("Could not delete account"))
                            }
                        }.await()
                    }
                },
                onSignOut = {
                    engineRegistry.stopPreview()
                    orchestrator.newChat()
                    GoogleSignInManager(context.applicationContext).signOut()
                    secureStorage.clearAll(keepInstallId = true)
                    UsageLogger.setUserEmail(null)
                    UsageLogger.setSessionToken(null)
                    appScope.launch {
                        memoryRepository.clearAll()
                        settingsDataStore.updateLlmModel(LlmModelId.GUEST_FREE)
                        settingsDataStore.resetWebSearchForSignOut()
                        ensureGuestCredentials()
                    }
                    navController.navigate("assistant") {
                        popUpTo("assistant") { inclusive = true }
                    }
                }
            )
        }
        composable("debuglog") {
            DebugLogScreen(
                onNavigateBack = { navController.popBackStack() }
            )
        }
    }
}
