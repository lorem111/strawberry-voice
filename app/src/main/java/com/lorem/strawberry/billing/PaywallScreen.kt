package com.lorem.strawberry.billing

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.lorem.strawberry.auth.SecureStorage
import com.lorem.strawberry.settings.OledPillTopBar

private val PRO_BENEFITS = listOf(
    "Higher monthly HD streaming voice allowance",
    "Faster, smarter flagship AI responses",
    "Priority access to new voice features",
    "Generous monthly HD voice & AI allowance"
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PaywallScreen(
    billingManager: BillingManager,
    isSignedIn: Boolean,
    onPaywallViewed: () -> Unit = {},
    onNavigateBack: () -> Unit,
    onNavigateToSignIn: () -> Unit
) {
    val state by billingManager.uiState.collectAsState()
    val context = LocalContext.current
    val activity = context as? Activity
    var selectedPlan by remember { mutableStateOf(BillingManager.BASE_PLAN_YEARLY) }

    val isPromoPro = state.isPro && state.proSource == SecureStorage.PRO_SOURCE_PROMO
    val isAdminPro = state.isPro && state.proSource == SecureStorage.PRO_SOURCE_ADMIN
    val isPlayManagedPro = ProEntitlementCopy.isPlayManagedPro(state.isPro, state.proSource)
    val formattedExpiry = remember(state.proExpiresAt) {
        ProEntitlementCopy.formatExpiryDate(state.proExpiresAt)
    }

    LaunchedEffect(Unit) {
        if (!state.isPro) {
            onPaywallViewed()
        }
        billingManager.clearMessages()
        billingManager.initialize()
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            OledPillTopBar(
                title = "Strawberry Pro",
                onNavigateBack = onNavigateBack
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                imageVector = Icons.Default.AutoAwesome,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(44.dp)
            )

            Spacer(modifier = Modifier.height(12.dp))

            Text(
                text = if (state.isPro) "You're on Strawberry Pro" else "Upgrade to Strawberry Pro",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(6.dp))

            Text(
                text = if (state.isPro) {
                    "Your Strawberry Pro membership is active on this account."
                } else {
                    "Unlock higher HD voice limits and faster flagship AI responses."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            // Benefits card
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    PRO_BENEFITS.forEach { benefit ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = benefit,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            if (state.isPro) {
                if (isPromoPro || isAdminPro) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = when {
                                    isAdminPro -> "Pro unlocked on this account"
                                    formattedExpiry != null -> "Founding Pro · Active until $formattedExpiry"
                                    else -> "Promo Pro Active"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = "No automatic charge — your card is never billed",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    OutlinedButton(
                        onClick = onNavigateBack,
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                    ) {
                        Text("Back to Settings", fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Button(
                        onClick = {
                            try {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, Uri.parse(BillingManager.MANAGE_SUBSCRIPTION_URL))
                                )
                            } catch (_: Exception) {
                            }
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                    ) {
                        Text("Manage Subscription in Google Play", fontWeight = FontWeight.SemiBold)
                    }
                }
            } else {
                val hasYearly = !state.yearlyOffer.offerToken.isNullOrBlank()
                val hasMonthly = !state.monthlyOffer.offerToken.isNullOrBlank()

                LaunchedEffect(hasYearly, hasMonthly) {
                    if (selectedPlan == BillingManager.BASE_PLAN_YEARLY && !hasYearly && hasMonthly) {
                        selectedPlan = BillingManager.BASE_PLAN_MONTHLY
                    }
                }

                if (hasYearly) {
                    PlanOptionCard(
                        title = "Yearly",
                        price = "${state.yearlyOffer.formattedPrice} ${state.yearlyOffer.periodLabel}".trim(),
                        subtitle = "Best value — billed annually",
                        badge = state.yearlySavingsPercent?.let { "SAVE $it%" },
                        selected = selectedPlan == BillingManager.BASE_PLAN_YEARLY,
                        onClick = { selectedPlan = BillingManager.BASE_PLAN_YEARLY }
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                }

                if (hasMonthly) {
                    PlanOptionCard(
                        title = "Monthly",
                        price = "${state.monthlyOffer.formattedPrice} ${state.monthlyOffer.periodLabel}".trim(),
                        subtitle = "Flexible monthly billing",
                        badge = null,
                        selected = selectedPlan == BillingManager.BASE_PLAN_MONTHLY,
                        onClick = { selectedPlan = BillingManager.BASE_PLAN_MONTHLY }
                    )
                }

                if (!hasYearly && !hasMonthly) {
                    Text(
                        text = if (state.isLoading) "Loading subscription plans…" else "Subscription plans are currently unavailable.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))

                if (state.isPurchasing) {
                    CircularProgressIndicator()
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Confirming with Google Play…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else if (hasYearly || hasMonthly) {
                    Button(
                        onClick = {
                            if (!isSignedIn) {
                                onNavigateToSignIn()
                            } else if (activity != null) {
                                billingManager.launchPurchase(activity, selectedPlan)
                            }
                        },
                        shape = RoundedCornerShape(999.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                    ) {
                        Text(
                            text = if (isSignedIn) "Subscribe with Google Play"
                            else "Sign in with Google to Subscribe",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            state.statusMessage?.let { msg ->
                Spacer(modifier = Modifier.height(16.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = msg,
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        textAlign = TextAlign.Center
                    )
                }
            }

            state.error?.let { err ->
                Spacer(modifier = Modifier.height(16.dp))
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = err,
                        modifier = Modifier.padding(14.dp),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        textAlign = TextAlign.Center
                    )
                }
            }

            if (!state.isPro || isPlayManagedPro) {
                Spacer(modifier = Modifier.height(12.dp))

                TextButton(
                    onClick = { billingManager.restorePurchases() },
                    enabled = !state.isPurchasing
                ) {
                    Text("Restore Purchases")
                }

                Text(
                    text = "Subscriptions auto-renew via Google Play. Cancel anytime in Google Play Store settings.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 4.dp, bottom = 16.dp)
                )
            } else {
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun PlanOptionCard(
    title: String,
    price: String,
    subtitle: String,
    badge: String?,
    selected: Boolean,
    onClick: () -> Unit
) {
    val borderColor = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val containerColor = if (selected) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)
    } else {
        MaterialTheme.colorScheme.surfaceContainer
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        border = BorderStroke(if (selected) 2.dp else 1.dp, borderColor),
        color = containerColor,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            RadioButton(selected = selected, onClick = onClick)
            Spacer(modifier = Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (badge != null) {
                        Surface(
                            color = MaterialTheme.colorScheme.primary,
                            shape = RoundedCornerShape(999.dp)
                        ) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onPrimary,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = price,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
        }
    }
}
