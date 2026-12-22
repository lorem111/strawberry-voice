package com.lorem.strawberry.auth

import android.content.SharedPreferences
import com.lorem.strawberry.billing.ProEntitlementCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ProEntitlementTest {

    private class InMemorySharedPreferences : SharedPreferences {
        private val data = linkedMapOf<String, Any?>()
        private val listeners = linkedSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

        override fun getAll(): MutableMap<String, *> = HashMap(data)
        override fun getString(key: String?, defValue: String?): String? =
            (data[key] as? String) ?: defValue

        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (data[key] as? Set<String>)?.toMutableSet() ?: defValues

        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)

        override fun registerOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {
            if (listener != null) listeners += listener
        }

        override fun unregisterOnSharedPreferenceChangeListener(
            listener: SharedPreferences.OnSharedPreferenceChangeListener?
        ) {
            if (listener != null) listeners -= listener
        }

        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private var clearRequested = false
            private val updates = linkedMapOf<String, Any?>()
            private val removals = linkedSetOf<String>()

            override fun putString(key: String?, value: String?) = apply {
                if (key != null) {
                    if (value == null) removals += key else updates[key] = value
                }
            }

            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply {
                if (key != null) {
                    if (values == null) removals += key else updates[key] = values.toSet()
                }
            }

            override fun putInt(key: String?, value: Int) = apply { if (key != null) updates[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) updates[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) updates[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) updates[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals += key }
            override fun clear() = apply { clearRequested = true }

            override fun commit(): Boolean {
                apply()
                return true
            }

            override fun apply() {
                val changed = linkedSetOf<String>()
                if (clearRequested) {
                    changed += data.keys
                    data.clear()
                }
                removals.forEach { k ->
                    if (data.remove(k) != null) changed += k
                }
                updates.forEach { (k, v) ->
                    if (data[k] != v) {
                        data[k] = v
                        changed += k
                    }
                }
                val snapshot = listeners.toList()
                changed.forEach { key ->
                    snapshot.forEach { it.onSharedPreferenceChanged(this@InMemorySharedPreferences, key) }
                }
            }
        }
    }

    @Test
    fun `updateEntitlement promotes signed-in user to promo pro and clearAll wipes promo fields`() {
        val storage = SecureStorage(InMemorySharedPreferences())
        val saved = storage.saveAuthResponse(
            AuthResponse(
                success = true,
                openRouterKey = "or-key-1",
                sessionToken = "sess-1",
                tier = "free",
                user = AuthUser(email = "alice@example.com", name = "Alice")
            )
        )
        assertTrue(saved)
        assertFalse(storage.isPro)
        assertNull(storage.proSource)
        assertNull(storage.promoCampaign)

        val gen = storage.currentAuthGeneration
        val updated = storage.updateEntitlement(
            tier = "pro",
            proSource = "promo",
            promoCampaign = "founding-2026",
            proExpiresAt = "2099-03-23T00:00:00Z",
            featureFlags = listOf(SecureStorage.FLAG_PRO, SecureStorage.FLAG_GEMINI_SEARCH),
            expectedGeneration = gen
        )
        assertTrue(updated)
        assertTrue(storage.isPro)
        assertEquals(SecureStorage.PRO_SOURCE_PROMO, storage.proSource)
        assertEquals("founding-2026", storage.promoCampaign)
        assertEquals("2099-03-23T00:00:00Z", storage.proExpiresAt)
        assertTrue(storage.hasFeatureFlag(SecureStorage.FLAG_GEMINI_SEARCH))

        // Stale generation update must be rejected
        assertFalse(
            storage.updateEntitlement(
                tier = "free",
                proSource = null,
                promoCampaign = null,
                proExpiresAt = null,
                featureFlags = emptyList(),
                expectedGeneration = gen - 1
            )
        )
        assertTrue(storage.isPro)

        // Sign-out clears proSource and promoCampaign
        storage.clearAll(keepInstallId = true)
        assertFalse(storage.isSignedIn)
        assertFalse(storage.isPro)
        assertNull(storage.proSource)
        assertNull(storage.promoCampaign)
    }

    @Test
    fun `updateEntitlement downgrading to free clears proSource, promoCampaign, and pro flags`() {
        val storage = SecureStorage(InMemorySharedPreferences())
        storage.saveAuthResponse(
            AuthResponse(
                success = true,
                openRouterKey = "or-key-2",
                sessionToken = "sess-2",
                tier = "pro",
                proSource = "promo",
                promoCampaign = "christmas-2026",
                proExpiresAt = "2099-01-01T00:00:00Z",
                featureFlags = listOf(SecureStorage.FLAG_PRO, SecureStorage.FLAG_GEMINI_SEARCH),
                user = AuthUser(email = "bob@example.com", name = "Bob")
            )
        )
        assertTrue(storage.isPro)
        assertEquals("promo", storage.proSource)

        val downgraded = storage.updateEntitlement(
            tier = "free",
            proSource = null,
            promoCampaign = null,
            proExpiresAt = null,
            featureFlags = null,
            expectedGeneration = storage.currentAuthGeneration
        )
        assertTrue(downgraded)
        assertFalse(storage.isPro)
        assertNull(storage.proSource)
        assertNull(storage.promoCampaign)
        assertNull(storage.proExpiresAt)
        assertFalse(storage.hasFeatureFlag(SecureStorage.FLAG_PRO))
        assertFalse(storage.hasFeatureFlag(SecureStorage.FLAG_GEMINI_SEARCH))
    }

    @Test
    fun `honest promo vs admin vs play copy and play-managed gating`() {
        assertEquals(
            "Founding Pro · Active until Mar 23, 2027",
            ProEntitlementCopy.settingsBannerSubtitle(
                isPro = true,
                proSource = "promo",
                proExpiresAt = "2027-03-23T00:00:00Z",
                monthlyPriceLabel = "$9.99",
                zoneId = ZoneOffset.UTC
            )
        )
        assertEquals(
            "Promo Pro · No automatic renewal",
            ProEntitlementCopy.settingsBannerSubtitle(
                isPro = true,
                proSource = "promo",
                proExpiresAt = null,
                monthlyPriceLabel = "$9.99",
                zoneId = ZoneOffset.UTC
            )
        )
        assertEquals(
            "Pro unlocked on this account",
            ProEntitlementCopy.settingsBannerSubtitle(
                isPro = true,
                proSource = "admin",
                proExpiresAt = null,
                monthlyPriceLabel = "$9.99",
                zoneId = ZoneOffset.UTC
            )
        )
        assertEquals(
            "Manage your Google Play subscription",
            ProEntitlementCopy.settingsBannerSubtitle(
                isPro = true,
                proSource = "play",
                proExpiresAt = "2027-03-23T00:00:00Z",
                monthlyPriceLabel = "$9.99",
                zoneId = ZoneOffset.UTC
            )
        )
        assertEquals(
            "Higher HD voice limits & faster AI • $9.99/mo",
            ProEntitlementCopy.settingsBannerSubtitle(
                isPro = false,
                proSource = null,
                proExpiresAt = null,
                monthlyPriceLabel = "$9.99",
                zoneId = ZoneOffset.UTC
            )
        )

        assertFalse(ProEntitlementCopy.isPlayManagedPro(isPro = true, proSource = "promo"))
        assertFalse(ProEntitlementCopy.isPlayManagedPro(isPro = true, proSource = "admin"))
        assertTrue(ProEntitlementCopy.isPlayManagedPro(isPro = true, proSource = "play"))
        assertTrue(ProEntitlementCopy.isPlayManagedPro(isPro = true, proSource = null))
        assertFalse(ProEntitlementCopy.isPlayManagedPro(isPro = false, proSource = "play"))
    }
}
