package com.lorem.strawberry

import android.content.Intent
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.lorem.strawberry.auth.AuthService
import com.lorem.strawberry.auth.GoogleSignInManager
import com.lorem.strawberry.auth.SecureStorage
import com.lorem.strawberry.auth.SignInScreen
import com.lorem.strawberry.billing.BillingManager
import com.lorem.strawberry.billing.PaywallScreen
import com.lorem.strawberry.conversation.AssistantScreen
import com.lorem.strawberry.di.EngineRegistry
import com.lorem.strawberry.review.ReviewPromptManager
import com.lorem.strawberry.settings.AppSettings
import com.lorem.strawberry.settings.DebugLogScreen
import com.lorem.strawberry.settings.LlmModelId
import com.lorem.strawberry.settings.SettingsDataStore
import com.lorem.strawberry.settings.SettingsScreen
import com.lorem.strawberry.telemetry.UsageLogger
import com.lorem.strawberry.ui.theme.StrawberryTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "MainActivity"

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var settingsDataStore: SettingsDataStore

    @Inject
    lateinit var secureStorage: SecureStorage

    @Inject
    lateinit var billingManager: BillingManager

    @Inject
    lateinit var engineRegistry: EngineRegistry

    @Inject
    lateinit var reviewPromptManager: ReviewPromptManager

    private val listenRequestCounter = MutableStateFlow(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val autoStartListening = shouldAutoListen(intent)

        setContent {
            StrawberryTheme {
                val listenTrigger by listenRequestCounter.collectAsState()
                val shouldReview by reviewPromptManager.shouldPromptReview.collectAsState()
                LaunchedEffect(shouldReview) {
                    if (shouldReview) {
                        reviewPromptManager.launchIfEligible(this@MainActivity)
                    }
                }
                MainNavigation(
                    settingsDataStore = settingsDataStore,
                    secureStorage = secureStorage,
                    billingManager = billingManager,
                    engineRegistry = engineRegistry,
                    autoStartListening = autoStartListening,
                    listenTrigger = listenTrigger
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (shouldAutoListen(intent)) {
            listenRequestCounter.value += 1
        }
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
    billingManager: BillingManager,
    engineRegistry: EngineRegistry,
    autoStartListening: Boolean = false,
    listenTrigger: Int = 0
) {
    val navController = rememberNavController()
    val settings by settingsDataStore.settings.collectAsState(initial = AppSettings())
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val authService = remember { AuthService() }

    // Reactive auth & subscription snapshot updated whenever SecureStorage changes
    var isSignedIn by remember { mutableStateOf(secureStorage.isSignedIn) }
    var isPro by remember { mutableStateOf(secureStorage.isPro) }
    val billingState by billingManager.uiState.collectAsState()
    var returnToPaywallAfterSignIn by remember { mutableStateOf(false) }
    var guestConnecting by remember { mutableStateOf(false) }
    var guestError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        secureStorage.changes.collect {
            isSignedIn = secureStorage.isSignedIn
            isPro = secureStorage.isPro
        }
    }

    LaunchedEffect(isSignedIn) {
        if (isSignedIn) {
            billingManager.initialize()
        }
    }

    suspend fun ensureGuestCredentials() {
        if (secureStorage.hasAnyCredentials()) {
            guestConnecting = false
            guestError = null
            return
        }
        guestConnecting = true
        guestError = null
        val installId = secureStorage.getOrCreateInstallId()
        Log.d(TAG, "Provisioning Guest Mode credentials...")
        authService.provisionGuest(installId).fold(
            onSuccess = { resp ->
                val key = resp.openRouterKey
                if (!key.isNullOrBlank()) {
                    secureStorage.saveGuestCredentials(key)
                    settingsDataStore.updateLlmModel(resp.defaultModel ?: LlmModelId.GUEST_FREE)
                    Log.d(TAG, "Guest Mode ready (model=${resp.defaultModel ?: LlmModelId.GUEST_FREE})")
                } else {
                    guestError = "Could not connect to free mode"
                }
                guestConnecting = false
            },
            onFailure = { e ->
                Log.w(TAG, "Guest provisioning failed: ${e.message}")
                guestError = "Unable to connect — check your internet connection"
                guestConnecting = false
            }
        )
    }

    // Boot directly into the assistant: provision Guest Mode automatically if no credentials exist,
    // or refresh legacy signed-in sessions silently.
    LaunchedEffect(Unit) {
        UsageLogger.setUserEmail(secureStorage.userEmail)
        UsageLogger.setSessionToken(secureStorage.sessionToken)

        if (!secureStorage.hasAnyCredentials()) {
            ensureGuestCredentials()
        } else if (secureStorage.hasValidCredentials() && secureStorage.sessionToken.isNullOrBlank()) {
            GoogleSignInManager(context).silentSignIn().fold(
                onSuccess = { idToken ->
                    authService.authenticate(idToken).fold(
                        onSuccess = { resp ->
                            secureStorage.saveAuthResponse(resp)
                            UsageLogger.setUserEmail(resp.user?.email)
                            UsageLogger.setSessionToken(secureStorage.sessionToken)
                        },
                        onFailure = { /* Keep working for OpenRouter; Cartesia falls back to Local TTS. */ }
                    )
                },
                onFailure = { /* Silent re-auth unavailable; Local TTS fallback handles voice. */ }
            )
        }
    }

    NavHost(navController = navController, startDestination = "assistant") {
        composable("assistant") {
            AssistantScreen(
                onNavigateToSettings = { navController.navigate("settings") },
                onNavigateToSignIn = { navController.navigate("signin") },
                isSignedIn = isSignedIn,
                guestConnecting = guestConnecting,
                guestError = guestError,
                onRetryGuestProvisioning = { scope.launch { ensureGuestCredentials() } },
                autoStartListening = autoStartListening,
                listenTrigger = listenTrigger
            )
        }
        composable("signin") {
            SignInScreen(
                secureStorage = secureStorage,
                onSignInComplete = {
                    guestConnecting = false
                    guestError = null
                    scope.launch {
                        if (settings.llmModel == LlmModelId.GUEST_FREE) {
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
                showUpgradeBanner = billingState.storeProductsLoaded,
                onNavigateBack = { navController.popBackStack() },
                onNavigateToSignIn = {
                    returnToPaywallAfterSignIn = false
                    navController.navigate("signin")
                },
                onNavigateToPaywall = { navController.navigate("paywall") },
                onUpdateTtsEngine = { scope.launch { settingsDataStore.updateTtsEngine(it) } },
                onUpdateCartesiaVoice = { scope.launch { settingsDataStore.updateCartesiaVoice(it) } },
                onUpdateSpeechRate = { scope.launch { settingsDataStore.updateSpeechRate(it) } },
                onPreviewVoice = { voiceId -> engineRegistry.previewVoice(voiceId) },
                onUpdateContinuousListening = { scope.launch { settingsDataStore.updateContinuousListening(it) } },
                onUpdateCarMode = { scope.launch { settingsDataStore.updateCarMode(it) } },
                onUpdateGeminiSearch = { scope.launch { settingsDataStore.updateGeminiSearch(it) } },
                onUpdateBargeIn = { scope.launch { settingsDataStore.updateBargeIn(it) } },
                onNavigateToDebugLog = { navController.navigate("debuglog") },
                onSignOut = {
                    GoogleSignInManager(context).signOut()
                    secureStorage.clearAll(keepInstallId = true)
                    UsageLogger.setUserEmail(null)
                    UsageLogger.setSessionToken(null)
                    scope.launch {
                        settingsDataStore.updateLlmModel(LlmModelId.GUEST_FREE)
                        settingsDataStore.updateGeminiSearch(false)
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
