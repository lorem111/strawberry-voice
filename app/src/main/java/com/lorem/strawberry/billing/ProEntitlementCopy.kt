package com.lorem.strawberry.billing

import com.lorem.strawberry.auth.SecureStorage
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Pure, unit-testable copy & date formatting helpers for Strawberry Pro entitlements
 * across Google Play subscriptions, Promo Pro grants, and Admin unlocks.
 */
object ProEntitlementCopy {
    private val expiryFormatter = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)

    fun formatExpiryDate(
        isoTimestamp: String?,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String? {
        val raw = isoTimestamp?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return runCatching {
            OffsetDateTime.parse(raw).atZoneSameInstant(zoneId).toLocalDate().format(expiryFormatter)
        }.getOrNull()
    }

    fun settingsBannerSubtitle(
        isPro: Boolean,
        proSource: String?,
        proExpiresAt: String?,
        monthlyPriceLabel: String,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): String {
        if (!isPro) {
            return if (monthlyPriceLabel.isNotBlank()) {
                "Higher HD voice limits & faster AI • $monthlyPriceLabel/mo"
            } else {
                "Higher HD voice limits & faster flagship AI"
            }
        }
        return when (proSource?.trim()?.lowercase()) {
            SecureStorage.PRO_SOURCE_PROMO -> {
                val formatted = formatExpiryDate(proExpiresAt, zoneId)
                if (formatted != null) {
                    "Founding Pro · Active until $formatted"
                } else {
                    "Promo Pro · No automatic renewal"
                }
            }
            SecureStorage.PRO_SOURCE_ADMIN -> "Pro unlocked on this account"
            else -> "Manage your Google Play subscription"
        }
    }

    fun isPlayManagedPro(isPro: Boolean, proSource: String?): Boolean {
        if (!isPro) return false
        val normalized = proSource?.trim()?.lowercase()
        return normalized != SecureStorage.PRO_SOURCE_PROMO &&
            normalized != SecureStorage.PRO_SOURCE_ADMIN
    }
}
