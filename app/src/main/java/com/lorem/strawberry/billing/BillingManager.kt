package com.lorem.strawberry.billing

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.PurchasesUpdatedListener
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import com.lorem.strawberry.auth.AuthService
import com.lorem.strawberry.auth.SecureStorage
import com.lorem.strawberry.core.AppLogger
import com.lorem.strawberry.telemetry.ActivationTelemetry
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton

data class SubscriptionPlanOffer(
    val basePlanId: String,
    val offerToken: String?,
    val formattedPrice: String,
    val priceAmountMicros: Long = 0L,
    val periodLabel: String
)

data class BillingUiState(
    val isConnected: Boolean = false,
    val isLoading: Boolean = false,
    val isPurchasing: Boolean = false,
    val isPro: Boolean = false,
    val proSource: String? = null,
    val promoCampaign: String? = null,
    val proExpiresAt: String? = null,
    val storeProductsLoaded: Boolean = false,
    val monthlyOffer: SubscriptionPlanOffer = SubscriptionPlanOffer(
        basePlanId = BillingManager.BASE_PLAN_MONTHLY,
        offerToken = null,
        formattedPrice = "",
        priceAmountMicros = 0L,
        periodLabel = "/ month"
    ),
    val yearlyOffer: SubscriptionPlanOffer = SubscriptionPlanOffer(
        basePlanId = BillingManager.BASE_PLAN_YEARLY,
        offerToken = null,
        formattedPrice = "",
        priceAmountMicros = 0L,
        periodLabel = "/ year"
    ),
    val yearlySavingsPercent: Int? = null,
    val error: String? = null,
    val statusMessage: String? = null
)

@Singleton
class BillingManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val secureStorage: SecureStorage,
    private val authService: AuthService,
    private val activationTelemetry: ActivationTelemetry,
    private val logger: AppLogger,
    private val appScope: CoroutineScope
) : PurchasesUpdatedListener {

    companion object {
        private const val TAG = "BillingManager"
        const val PRODUCT_ID_PRO = "strawberry_pro"
        const val BASE_PLAN_MONTHLY = "monthly"
        const val BASE_PLAN_YEARLY = "yearly"
        const val MANAGE_SUBSCRIPTION_URL =
            "https://play.google.com/store/account/subscriptions?sku=$PRODUCT_ID_PRO&package=com.lorem.strawberry"
    }

    private val _uiState = MutableStateFlow(
        BillingUiState(
            isPro = secureStorage.isPro,
            proSource = secureStorage.proSource,
            promoCampaign = secureStorage.promoCampaign,
            proExpiresAt = secureStorage.proExpiresAt
        )
    )
    val uiState: StateFlow<BillingUiState> = _uiState.asStateFlow()

    private val purchaseMutex = Mutex()
    @Volatile private var proProductDetails: ProductDetails? = null
    @Volatile private var isConnecting = false
    @Volatile private var pendingRestoreAfterConnect = false

    private val billingClient: BillingClient = BillingClient.newBuilder(context)
        .setListener(this)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .build()
        )
        .enableAutoServiceReconnection()
        .build()

    init {
        appScope.launch {
            secureStorage.changes.collect {
                _uiState.update {
                    it.copy(
                        isPro = secureStorage.isPro,
                        proSource = secureStorage.proSource,
                        promoCampaign = secureStorage.promoCampaign,
                        proExpiresAt = secureStorage.proExpiresAt
                    )
                }
            }
        }
    }

    fun initialize() {
        if (billingClient.isReady) {
            appScope.launch {
                queryProProducts()
                if (secureStorage.isSignedIn) syncActivePurchases(silent = true)
            }
            return
        }
        if (isConnecting) return
        isConnecting = true
        _uiState.update { it.copy(isLoading = true, error = null) }

        billingClient.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(result: BillingResult) {
                isConnecting = false
                if (result.responseCode == BillingClient.BillingResponseCode.OK) {
                    logger.d(TAG, "Google Play Billing connected")
                    _uiState.update { it.copy(isConnected = true, isLoading = false) }
                    val shouldRestore = pendingRestoreAfterConnect
                    pendingRestoreAfterConnect = false
                    appScope.launch {
                        queryProProducts()
                        if (secureStorage.isSignedIn) {
                            syncActivePurchases(silent = !shouldRestore)
                        }
                    }
                } else {
                    pendingRestoreAfterConnect = false
                    logger.w(TAG, "Billing setup failed (${result.responseCode}): ${result.debugMessage}")
                    _uiState.update {
                        it.copy(
                            isConnected = false,
                            isLoading = false
                        )
                    }
                }
            }

            override fun onBillingServiceDisconnected() {
                isConnecting = false
                logger.w(TAG, "Google Play Billing disconnected")
                _uiState.update { it.copy(isConnected = false) }
            }
        })
    }

    private suspend fun queryProProducts() {
        if (!billingClient.isReady) return

        val productList = listOf(
            QueryProductDetailsParams.Product.newBuilder()
                .setProductId(PRODUCT_ID_PRO)
                .setProductType(BillingClient.ProductType.SUBS)
                .build()
        )
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(productList)
            .build()

        val result = billingClient.queryProductDetails(params)
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
            logger.w(TAG, "queryProductDetails failed: ${result.billingResult.debugMessage}")
            return
        }

        val details = result.productDetailsList?.firstOrNull { it.productId == PRODUCT_ID_PRO }
        proProductDetails = details
        if (details == null) {
            logger.d(TAG, "Subscription product '$PRODUCT_ID_PRO' not yet published in Play Console")
            _uiState.update { it.copy(storeProductsLoaded = false) }
            return
        }

        val offers = details.subscriptionOfferDetails.orEmpty()
        // Prefer standard base-plan offer (offerId == null) if multiple promotional offers exist
        val monthlyOfferDetails = offers.firstOrNull { it.basePlanId == BASE_PLAN_MONTHLY && it.offerId == null }
            ?: offers.firstOrNull { it.basePlanId == BASE_PLAN_MONTHLY }
        val yearlyOfferDetails = offers.firstOrNull { it.basePlanId == BASE_PLAN_YEARLY && it.offerId == null }
            ?: offers.firstOrNull { it.basePlanId == BASE_PLAN_YEARLY }

        val monthlyPhase = monthlyOfferDetails?.pricingPhases?.pricingPhaseList?.lastOrNull()
        val yearlyPhase = yearlyOfferDetails?.pricingPhases?.pricingPhaseList?.lastOrNull()

        val monthlyMicros = monthlyPhase?.priceAmountMicros ?: 0L
        val yearlyMicros = yearlyPhase?.priceAmountMicros ?: 0L
        val savingsPct = if (monthlyMicros > 0L && yearlyMicros > 0L) {
            val annualized = monthlyMicros * 12L
            if (annualized > yearlyMicros) {
                (((annualized - yearlyMicros) * 100.0) / annualized).toInt().takeIf { it in 5..90 }
            } else null
        } else null

        logger.d(
            TAG,
            "Loaded Play subscription offers: monthly=${monthlyPhase?.formattedPrice}, yearly=${yearlyPhase?.formattedPrice}"
        )

        _uiState.update { state ->
            state.copy(
                storeProductsLoaded = monthlyOfferDetails != null || yearlyOfferDetails != null,
                monthlyOffer = SubscriptionPlanOffer(
                    basePlanId = BASE_PLAN_MONTHLY,
                    offerToken = monthlyOfferDetails?.offerToken,
                    formattedPrice = monthlyPhase?.formattedPrice ?: "",
                    priceAmountMicros = monthlyMicros,
                    periodLabel = "/ month"
                ),
                yearlyOffer = SubscriptionPlanOffer(
                    basePlanId = BASE_PLAN_YEARLY,
                    offerToken = yearlyOfferDetails?.offerToken,
                    formattedPrice = yearlyPhase?.formattedPrice ?: "",
                    priceAmountMicros = yearlyMicros,
                    periodLabel = "/ year"
                ),
                yearlySavingsPercent = savingsPct
            )
        }
    }

    fun launchPurchase(activity: Activity, basePlanId: String) {
        if (!secureStorage.isSignedIn || secureStorage.sessionToken.isNullOrBlank()) {
            _uiState.update { it.copy(error = "Please sign in with Google first to subscribe.") }
            return
        }

        if (!billingClient.isReady) {
            initialize()
            _uiState.update { it.copy(error = "Connecting to Google Play — please tap again in a moment.") }
            return
        }

        val details = proProductDetails
        val offerToken = when (basePlanId) {
            BASE_PLAN_YEARLY -> _uiState.value.yearlyOffer.offerToken
            else -> _uiState.value.monthlyOffer.offerToken
        }

        if (details == null || offerToken.isNullOrBlank()) {
            appScope.launch { queryProProducts() }
            _uiState.update {
                it.copy(
                    error = "Subscription plans aren't available right now — please try again shortly."
                )
            }
            return
        }

        _uiState.update { it.copy(isPurchasing = true, error = null, statusMessage = null) }

        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
            .setOfferToken(offerToken)
            .build()

        val flowBuilder = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))

        obfuscatedAccountId()?.let { flowBuilder.setObfuscatedAccountId(it) }

        val result = billingClient.launchBillingFlow(activity, flowBuilder.build())
        if (result.responseCode == BillingClient.BillingResponseCode.OK) {
            activationTelemetry.trackPurchaseStarted(basePlanId)
        } else {
            logger.w(TAG, "launchBillingFlow failed (${result.responseCode}): ${result.debugMessage}")
            _uiState.update {
                it.copy(
                    isPurchasing = false,
                    error = "Couldn't open Google Play checkout. Please try again."
                )
            }
        }
    }

    override fun onPurchasesUpdated(billingResult: BillingResult, purchases: MutableList<Purchase>?) {
        when (billingResult.responseCode) {
            BillingClient.BillingResponseCode.OK -> {
                val list = purchases.orEmpty()
                if (list.isEmpty()) {
                    _uiState.update { it.copy(isPurchasing = false) }
                    return
                }
                appScope.launch(Dispatchers.IO) {
                    list.forEach { processPurchase(it, silent = false) }
                }
            }
            BillingClient.BillingResponseCode.USER_CANCELED -> {
                logger.d(TAG, "Purchase canceled by user")
                _uiState.update { it.copy(isPurchasing = false) }
            }
            BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED -> {
                logger.d(TAG, "Subscription already owned — syncing active purchases")
                appScope.launch { syncActivePurchases(silent = false) }
            }
            else -> {
                logger.w(TAG, "Purchase failed (${billingResult.responseCode}): ${billingResult.debugMessage}")
                _uiState.update {
                    it.copy(
                        isPurchasing = false,
                        error = "Purchase couldn't be completed. Please try again."
                    )
                }
            }
        }
    }

    fun restorePurchases() {
        if (!secureStorage.isSignedIn) {
            _uiState.update { it.copy(error = "Sign in with Google to restore your subscription.") }
            return
        }
        if (!billingClient.isReady) {
            pendingRestoreAfterConnect = true
            initialize()
            _uiState.update { it.copy(statusMessage = "Connecting to Google Play…", error = null) }
            return
        }
        appScope.launch { syncActivePurchases(silent = false) }
    }

    suspend fun syncActivePurchases(silent: Boolean) {
        if (!billingClient.isReady) return
        val generation = secureStorage.currentAuthGeneration
        if (!silent) {
            _uiState.update { it.copy(isPurchasing = true, error = null, statusMessage = null) }
        }

        val params = QueryPurchasesParams.newBuilder()
            .setProductType(BillingClient.ProductType.SUBS)
            .build()
        val result = billingClient.queryPurchasesAsync(params)
        if (result.billingResult.responseCode != BillingClient.BillingResponseCode.OK) {
            logger.w(TAG, "queryPurchasesAsync failed: ${result.billingResult.debugMessage}")
            if (!silent) {
                _uiState.update {
                    it.copy(isPurchasing = false, error = "Couldn't check Google Play purchases right now.")
                }
            }
            return
        }

        val proPurchases = result.purchasesList.filter { purchase ->
            purchase.products.contains(PRODUCT_ID_PRO) &&
                purchase.purchaseState == Purchase.PurchaseState.PURCHASED
        }

        if (proPurchases.isEmpty()) {
            // Preserve cached Pro while offline, while a verified server/promo expiry is still in the
            // future, or when an explicit admin indefinite Pro flag has no expiry timestamp.
            val hasIndefiniteAdminPro = secureStorage.proExpiresAt == null &&
                (secureStorage.hasFeatureFlag(SecureStorage.FLAG_PRO) ||
                    secureStorage.proSource == SecureStorage.PRO_SOURCE_ADMIN)
            val isPromoPro = secureStorage.proSource == SecureStorage.PRO_SOURCE_PROMO
            val keepCachedPro = hasIndefiniteAdminPro ||
                (secureStorage.isPro && (isPromoPro || hasFutureProExpiry() || !isOnline()))
            if (secureStorage.isSignedIn && !keepCachedPro) {
                secureStorage.saveProStatus(isPro = false, proExpiresAt = null, expectedGeneration = generation)
            } else if (keepCachedPro) {
                logger.d(TAG, "queryPurchasesAsync returned empty; preserving valid Pro entitlement")
            }
            if (!silent) {
                _uiState.update {
                    it.copy(
                        isPurchasing = false,
                        statusMessage = "No active Strawberry Pro subscription found on this Google Play account."
                    )
                }
            }
            return
        }

        proPurchases.forEach { processPurchase(it, silent = silent) }
    }

    private fun hasFutureProExpiry(): Boolean {
        val raw = secureStorage.proExpiresAt ?: return false
        return try {
            OffsetDateTime.parse(raw).toInstant().toEpochMilli() > System.currentTimeMillis()
        } catch (_: Exception) {
            false
        }
    }

    private fun isOnline(): Boolean = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching true
        val net = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(true)

    private suspend fun processPurchase(purchase: Purchase, silent: Boolean) = purchaseMutex.withLock {
        if (purchase.purchaseState == Purchase.PurchaseState.PENDING) {
            _uiState.update {
                it.copy(
                    isPurchasing = false,
                    statusMessage = "Purchase pending — Strawberry Pro will unlock as soon as Google Play confirms payment."
                )
            }
            return
        }
        if (purchase.purchaseState != Purchase.PurchaseState.PURCHASED) {
            _uiState.update { it.copy(isPurchasing = false) }
            return
        }

        val generation = secureStorage.currentAuthGeneration
        val sessionToken = secureStorage.sessionToken
        if (sessionToken.isNullOrBlank()) {
            if (!silent) {
                _uiState.update {
                    it.copy(
                        isPurchasing = false,
                        error = "Please sign in with Google to link your subscription."
                    )
                }
            }
            return
        }

        // Verify with our backend BEFORE acknowledging with Google Play so the
        // 3-day auto-refund safety net stays intact if verification transiently fails.
        val productId = purchase.products.firstOrNull() ?: PRODUCT_ID_PRO
        authService.verifyPurchase(
            sessionToken = sessionToken,
            purchaseToken = purchase.purchaseToken,
            productId = productId
        ).fold(
            onSuccess = { resp ->
                if (resp.success && resp.tier == "pro") {
                    if (!purchase.isAcknowledged) {
                        val ackParams = AcknowledgePurchaseParams.newBuilder()
                            .setPurchaseToken(purchase.purchaseToken)
                            .build()
                        val ackResult = billingClient.acknowledgePurchase(ackParams)
                        if (ackResult.responseCode != BillingClient.BillingResponseCode.OK) {
                            logger.w(TAG, "acknowledgePurchase failed: ${ackResult.debugMessage}")
                        }
                    }

                    secureStorage.saveProStatus(
                        isPro = true,
                        proExpiresAt = resp.proExpiresAt,
                        proSource = resp.proSource ?: SecureStorage.PRO_SOURCE_PLAY,
                        promoCampaign = resp.promoCampaign,
                        openRouterKey = resp.openRouterKey,
                        cartesiaToken = resp.cartesiaToken,
                        cartesiaExpiresAt = resp.cartesiaExpiresAt,
                        featureFlags = resp.featureFlags,
                        expectedGeneration = generation
                    )
                    logger.i(TAG, "Strawberry Pro verified and unlocked!")
                    _uiState.update {
                        it.copy(
                            isPurchasing = false,
                            isPro = secureStorage.isPro,
                            proSource = secureStorage.proSource,
                            promoCampaign = secureStorage.promoCampaign,
                            proExpiresAt = resp.proExpiresAt,
                            error = null,
                            statusMessage = if (silent) null else "Welcome to Strawberry Pro!"
                        )
                    }
                } else {
                    logger.w(TAG, "Server purchase verification returned non-pro: ${resp.error}")
                    // Authoritative non-pro response replaces the entitlement snapshot & flags
                    secureStorage.saveProStatus(
                        isPro = false,
                        proExpiresAt = null,
                        featureFlags = resp.featureFlags,
                        expectedGeneration = generation
                    )
                    _uiState.update {
                        it.copy(
                            isPurchasing = false,
                            isPro = secureStorage.isPro,
                            proExpiresAt = null,
                            error = if (silent) null else "Subscription couldn't be verified yet. Please tap Restore Purchases shortly."
                        )
                    }
                }
            },
            onFailure = { ex ->
                logger.e(TAG, "verify-purchase request failed", ex)
                _uiState.update {
                    it.copy(
                        isPurchasing = false,
                        error = if (silent) null else "Network error verifying subscription — tap Restore Purchases shortly."
                    )
                }
            }
        )
    }

    private fun obfuscatedAccountId(): String? {
        val email = secureStorage.userEmail?.trim()?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        return try {
            val digest = MessageDigest.getInstance("SHA-256").digest(email.toByteArray())
            digest.joinToString("") { "%02x".format(it) }.take(64)
        } catch (_: Exception) {
            null
        }
    }

    fun clearMessages() {
        _uiState.update { it.copy(error = null, statusMessage = null) }
    }
}
