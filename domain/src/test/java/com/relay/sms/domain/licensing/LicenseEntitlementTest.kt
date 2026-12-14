/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.licensing

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Barebones licensing — entitlement evaluation: trial window, key and
 * synced-grant expiry, precedence, clock rollback, and the exact Pro
 * feature list (everything not listed stays free by construction).
 */
class LicenseEntitlementTest {

    private val now = 1_800_000_000_000L

    @Test
    fun `no facts means free`() {
        val entitlement = evaluateEntitlement(LicenseFacts(), now)
        assertThat(entitlement.pro).isFalse()
        assertThat(entitlement.cloud).isFalse()
        assertThat(entitlement.trialUsed).isFalse()
        for (feature in ProFeature.entries) {
            assertThat(entitlement.canUse(feature)).isFalse()
        }
    }

    @Test
    fun `the pro feature list is exactly the nine gated features`() {
        assertThat(ProFeature.entries).containsExactly(
            ProFeature.LINKED_DEVICES,
            ProFeature.VAULT,
            ProFeature.CUSTOM_CATEGORIES,
            ProFeature.PDF_EXPORT,
            ProFeature.SAFETY_EMERGENCY,
            ProFeature.NOTES_BACKUP,
            ProFeature.STICKER_COLLECTIONS,
            ProFeature.RECURRING_SCHEDULED,
            ProFeature.AUTO_DELETE_24H,
        )
    }

    @Test
    fun `trial grants pro for seven days then ends`() {
        val facts = LicenseFacts(trialStartedAtMs = now)
        val during = evaluateEntitlement(facts, now + TRIAL_LENGTH_MS - 1)
        assertThat(during.pro).isTrue()
        assertThat(during.onTrial).isTrue()
        assertThat(during.cloud).isFalse()
        val after = evaluateEntitlement(facts, now + TRIAL_LENGTH_MS)
        assertThat(after.pro).isFalse()
        assertThat(after.trialUsed).isTrue()
        assertThat(after.trialEndsAtMs).isEqualTo(now + TRIAL_LENGTH_MS)
    }

    @Test
    fun `winding the clock back cannot stretch the trial`() {
        val facts = LicenseFacts(
            trialStartedAtMs = now,
            maxSeenMs = now + TRIAL_LENGTH_MS + 1,
        )
        assertThat(evaluateEntitlement(facts, now).pro).isFalse()
    }

    @Test
    fun `a lifetime pro key grants pro without expiry`() {
        val facts = LicenseFacts(keyTier = TIER_PRO)
        val entitlement = evaluateEntitlement(facts, now)
        assertThat(entitlement.pro).isTrue()
        assertThat(entitlement.cloud).isFalse()
        assertThat(entitlement.expiresAtMs).isNull()
        assertThat(entitlement.source).isEqualTo(EntitlementSource.LICENSE_KEY)
    }

    @Test
    fun `an expired key grants nothing`() {
        val facts = LicenseFacts(keyTier = TIER_PRO, keyExpiresAtMs = now - 1)
        assertThat(evaluateEntitlement(facts, now).pro).isFalse()
    }

    @Test
    fun `a cloud key grants pro and cloud`() {
        val facts = LicenseFacts(keyTier = TIER_CLOUD, keyExpiresAtMs = now + 1000)
        val entitlement = evaluateEntitlement(facts, now)
        assertThat(entitlement.pro).isTrue()
        assertThat(entitlement.cloud).isTrue()
    }

    @Test
    fun `a synced grant grants pro until it expires`() {
        val facts = LicenseFacts(
            syncedPro = true,
            syncedCloud = true,
            syncedExpiresAtMs = now + 1000,
        )
        val entitlement = evaluateEntitlement(facts, now)
        assertThat(entitlement.pro).isTrue()
        assertThat(entitlement.cloud).isTrue()
        assertThat(entitlement.source).isEqualTo(EntitlementSource.SYNCED_FROM_PHONE)
        assertThat(evaluateEntitlement(facts, now + 1000).pro).isFalse()
    }

    @Test
    fun `a key wins over a synced grant and the trial`() {
        val facts = LicenseFacts(
            keyTier = TIER_PRO,
            trialStartedAtMs = now,
            syncedPro = true,
            syncedExpiresAtMs = now + 1000,
        )
        val entitlement = evaluateEntitlement(facts, now)
        assertThat(entitlement.source).isEqualTo(EntitlementSource.LICENSE_KEY)
        assertThat(entitlement.expiresAtMs).isNull()
    }

    @Test
    fun `sticker collections beyond the free limit and custom creation are pro`() {
        // The per-source install rule itself lives in
        // StickerPackAccessPolicyTest: Signal / Telegram /
        // received installs stay Free at any count, custom
        // creation is Pro, and more than
        // FREE_STICKER_PACK_LIMIT installed covers the drawer.
        assertThat(FREE_STICKER_PACK_LIMIT).isEqualTo(3)
        assertThat(
            Entitlement.FREE.canUse(ProFeature.STICKER_COLLECTIONS),
        ).isFalse()
        assertThat(
            Entitlement(pro = true).canUse(ProFeature.STICKER_COLLECTIONS),
        ).isTrue()
    }
}
