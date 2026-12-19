package com.lorem.strawberry.billing

import android.app.Activity
import android.content.Context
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
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

data class SubscriptionPlanOffer(
    val basePlanId: String,
    val offerToken: String?,
    val formattedPrice: String,
    val periodLabel: String
)

data class BillingUiState(
    val isConnected: Boolean = false,
    val isLoading: Boolean = false,
    val isPurchasing: Boolean = false,
    val isPro: Boolean = false,
    val proExpiresAt: String? = null,
    val storeProductsLoaded: Boolean = false,
    val monthlyOffer: SubscriptionPlanOffer = SubscriptionPlanOffer(
        basePlanId = BillingManager.BASE_PLAN_MONTHLY,
        offerToken = null,
        formattedPrice = "$4.99",
        periodLabel = "/ month"
    ),
    val yearlyOffer: SubscriptionPlanOffer = SubscriptionPlanOffer(
        basePlanId = BillingManager.BASE_PLAN_YEARLY,
        offerToken = null,
        formattedPrice = "$39.99",
        periodLabel = "/ year"
    ),
    val error: String? = null,
    val statusMessage: String? = null
)

@Singleton
class BillingManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val secureStorage: SecureStorage,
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

    private val authService = AuthService()

    private val _uiState = MutableStateFlow(
        BillingUiState(
            isPro = secureStorage.isPro,
            proExpiresAt = secureStorage.proExpiresAt
        )
    )
    val uiState: StateFlow<BillingUiState> = _uiState.asStateFlow()

    private var proProductDetails: ProductDetails? = null
    private var isConnecting = false

    private val billingClient: BillingClient = BillingClient.newBuilder(context)
        .setListener(this)
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .build()
        )
        .build()

    init {
        appScope.launch {
            secureStorage.changes.collect {
                _uiState.update {
                    it.copy(
                        isPro = secureStorage.isPro,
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
                    appScope.launch {
                        queryProProducts()
                        if (secureStorage.isSignedIn) syncActivePurchases(silent = true)
                    }
                } else {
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
        val monthlyOfferDetails = offers.firstOrNull { it.basePlanId == BASE_PLAN_MONTHLY }
        val yearlyOfferDetails = offers.firstOrNull { it.basePlanId == BASE_PLAN_YEARLY }

        val monthlyPrice = monthlyOfferDetails?.pricingPhases?.pricingPhaseList?.lastOrNull()?.formattedPrice ?: "$4.99"
        val yearlyPrice = yearlyOfferDetails?.pricingPhases?.pricingPhaseList?.lastOrNull()?.formattedPrice ?: "$39.99"

        logger.d(TAG, "Loaded Play subscription offers: monthly=$monthlyPrice, yearly=$yearlyPrice")

        _uiState.update { state ->
            state.copy(
                storeProductsLoaded = monthlyOfferDetails != null || yearlyOfferDetails != null,
                monthlyOffer = SubscriptionPlanOffer(
                    basePlanId = BASE_PLAN_MONTHLY,
                    offerToken = monthlyOfferDetails?.offerToken,
                    formattedPrice = monthlyPrice,
                    periodLabel = "/ month"
                ),
                yearlyOffer = SubscriptionPlanOffer(
                    basePlanId = BASE_PLAN_YEARLY,
                    offerToken = yearlyOfferDetails?.offerToken,
                    formattedPrice = yearlyPrice,
                    periodLabel = "/ year"
                )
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
                    error = "Strawberry Pro plans are finishing activation in Google Play — please try again shortly."
                )
            }
            return
        }

        _uiState.update { it.copy(isPurchasing = true, error = null, statusMessage = null) }

        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
            .setOfferToken(offerToken)
            .build()

        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .build()

        val result = billingClient.launchBillingFlow(activity, flowParams)
        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            logger.w(TAG, "launchBillingFlow failed (${result.responseCode}): ${result.debugMessage}")
            _uiState.update {
                it.copy(
                    isPurchasing = false,
                    error = "Could not open Google Play checkout: ${result.debugMessage.ifBlank { "please try again" }}"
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
                        error = "Purchase could not be completed (${billingResult.responseCode})."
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
            initialize()
            _uiState.update { it.copy(statusMessage = "Connecting to Google Play…") }
            return
        }
        appScope.launch { syncActivePurchases(silent = false) }
    }

    suspend fun syncActivePurchases(silent: Boolean) {
        if (!billingClient.isReady) return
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
                    it.copy(isPurchasing = false, error = "Could not check Google Play purchases.")
                }
            }
            return
        }

        val proPurchases = result.purchasesList.filter { purchase ->
            purchase.products.contains(PRODUCT_ID_PRO) &&
                purchase.purchaseState == Purchase.PurchaseState.PURCHASED
        }

        if (proPurchases.isEmpty()) {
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

    private suspend fun processPurchase(purchase: Purchase, silent: Boolean) {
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

        // Acknowledge with Google Play so the purchase isn't auto-refunded after 3 days
        if (!purchase.isAcknowledged) {
            val ackParams = AcknowledgePurchaseParams.newBuilder()
                .setPurchaseToken(purchase.purchaseToken)
                .build()
            val ackResult = billingClient.acknowledgePurchase(ackParams)
            if (ackResult.responseCode != BillingClient.BillingResponseCode.OK) {
                logger.w(TAG, "acknowledgePurchase failed: ${ackResult.debugMessage}")
            }
        }

        val sessionToken = secureStorage.sessionToken
        if (sessionToken.isNullOrBlank()) {
            _uiState.update {
                it.copy(
                    isPurchasing = false,
                    error = "Please sign in with Google to link your subscription."
                )
            }
            return
        }

        val productId = purchase.products.firstOrNull() ?: PRODUCT_ID_PRO
        authService.verifyPurchase(
            sessionToken = sessionToken,
            purchaseToken = purchase.purchaseToken,
            productId = productId
        ).fold(
            onSuccess = { resp ->
                if (resp.success && resp.tier == "pro") {
                    secureStorage.saveProStatus(
                        isPro = true,
                        proExpiresAt = resp.proExpiresAt,
                        openRouterKey = resp.openRouterKey,
                        cartesiaToken = resp.cartesiaToken,
                        cartesiaExpiresAt = resp.cartesiaExpiresAt,
                        featureFlags = resp.featureFlags
                    )
                    logger.i(TAG, "Strawberry Pro verified and unlocked!")
                    _uiState.update {
                        it.copy(
                            isPurchasing = false,
                            isPro = true,
                            proExpiresAt = resp.proExpiresAt,
                            error = null,
                            statusMessage = if (silent) null else "Welcome to Strawberry Pro!"
                        )
                    }
                } else {
                    logger.w(TAG, "Server purchase verification returned non-pro: ${resp.error}")
                    _uiState.update {
                        it.copy(
                            isPurchasing = false,
                            error = if (silent) null else (resp.error ?: "Subscription could not be verified yet.")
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

    fun clearMessages() {
        _uiState.update { it.copy(error = null, statusMessage = null) }
    }
}
