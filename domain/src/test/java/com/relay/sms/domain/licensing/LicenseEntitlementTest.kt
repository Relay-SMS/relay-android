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
    fun `the pro feature list is exactly the ten gated features`() {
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
            ProFeature.LOST_PHONE,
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
    fun `only an activated license counts as activated, not free or trial`() {
        assertThat(Entitlement.FREE.hasActivatedLicense).isFalse()
        val trial = evaluateEntitlement(
            LicenseFacts(trialStartedAtMs = now),
            now,
        )
        assertThat(trial.hasActivatedLicense).isFalse()
        // A hub trial synced to a linked device is a synced grant
        // with the trial plan, not an activated license.
        val syncedTrial = evaluateEntitlement(
            LicenseFacts(
                syncedPro = true,
                syncedExpiresAtMs = now + TRIAL_LENGTH_MS,
                syncedPlan = PLAN_TRIAL,
            ),
            now,
        )
        assertThat(syncedTrial.hasActivatedLicense).isFalse()
        val key = evaluateEntitlement(
            LicenseFacts(keyTier = TIER_PRO, keyPlan = "lifetime"),
            now,
        )
        assertThat(key.hasActivatedLicense).isTrue()
        val syncedPaid = evaluateEntitlement(
            LicenseFacts(syncedPro = true, syncedPlan = "annual"),
            now,
        )
        assertThat(syncedPaid.hasActivatedLicense).isTrue()
    }

    @Test
    fun `cancelled subscription keeps pro until expiry`() {
        val key = evaluateEntitlement(
            LicenseFacts(
                keyTier = TIER_PRO,
                keyExpiresAtMs = now + 1000,
                keyPlan = "monthly",
                keyCancelAtPeriodEnd = true,
            ),
            now,
        )
        assertThat(key.pro).isTrue()
        assertThat(key.cancelAtPeriodEnd).isTrue()
        val synced = evaluateEntitlement(
            LicenseFacts(
                syncedPro = true,
                syncedExpiresAtMs = now + 1000,
                syncedPlan = "annual",
                syncedCancelAtPeriodEnd = true,
            ),
            now,
        )
        assertThat(synced.pro).isTrue()
        assertThat(synced.cancelAtPeriodEnd).isTrue()
        // Lifetime never reads as a cancelled subscription.
        val lifetime = evaluateEntitlement(
            LicenseFacts(
                keyTier = TIER_PRO,
                keyPlan = "lifetime",
                keyCancelAtPeriodEnd = true,
            ),
            now,
        )
        assertThat(lifetime.cancelAtPeriodEnd).isFalse()
    }

    @Test
    fun `retained cancelled grant keeps pro until expiry without a key`() {
        // Remove confirmed the cancellation: key gone, paid
        // period retained (Kristin 2026-12-19).
        val facts = LicenseFacts(
            cancelledGrantPlan = "monthly",
            cancelledGrantTier = TIER_CLOUD,
            cancelledGrantExpiresAtMs = now + 1000,
        )
        val during = evaluateEntitlement(facts, now)
        assertThat(during.pro).isTrue()
        assertThat(during.cloud).isTrue()
        assertThat(during.source)
            .isEqualTo(EntitlementSource.CANCELLED_SUBSCRIPTION)
        assertThat(during.plan).isEqualTo("monthly")
        assertThat(during.expiresAtMs).isEqualTo(now + 1000)
        assertThat(during.cancelAtPeriodEnd).isTrue()
        assertThat(during.hasActivatedLicense).isTrue()
        // At expiry it ends; winding the clock back (maxSeen)
        // cannot stretch it either.
        assertThat(evaluateEntitlement(facts, now + 1000).pro).isFalse()
        assertThat(
            evaluateEntitlement(
                facts.copy(maxSeenMs = now + 1000),
                now,
            ).pro,
        ).isFalse()
    }

    @Test
    fun `cancelled grant precedence and shape guards`() {
        val grant = LicenseFacts(
            cancelledGrantPlan = "annual",
            cancelledGrantTier = TIER_PRO,
            cancelledGrantExpiresAtMs = now + 1000,
        )
        // A valid key (renewed / re-added) wins over the grant.
        val renewed = evaluateEntitlement(
            grant.copy(keyTier = TIER_PRO, keyPlan = "annual"),
            now,
        )
        assertThat(renewed.source).isEqualTo(EntitlementSource.LICENSE_KEY)
        assertThat(renewed.cancelAtPeriodEnd).isFalse()
        // The hub's own retained grant outranks a stale synced
        // grant and the trial.
        val stale = evaluateEntitlement(
            grant.copy(
                syncedPro = true,
                syncedPlan = "lifetime",
                trialStartedAtMs = now,
            ),
            now,
        )
        assertThat(stale.source)
            .isEqualTo(EntitlementSource.CANCELLED_SUBSCRIPTION)
        // Only monthly/annual with a real expiry can be a
        // retained grant; anything else grants nothing.
        for (bad in listOf(
            grant.copy(cancelledGrantPlan = "lifetime"),
            grant.copy(cancelledGrantPlan = null),
            grant.copy(cancelledGrantExpiresAtMs = null),
            grant.copy(cancelledGrantExpiresAtMs = now - 1),
        )) {
            assertThat(evaluateEntitlement(bad, now).pro).isFalse()
        }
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
    fun `the server plan label rides the entitlement for display`() {
        val key = evaluateEntitlement(
            LicenseFacts(
                keyTier = TIER_CLOUD,
                keyExpiresAtMs = now + 1000,
                keyPlan = "annual",
            ),
            now,
        )
        assertThat(key.plan).isEqualTo("annual")
        val synced = evaluateEntitlement(
            LicenseFacts(
                syncedPro = true,
                syncedExpiresAtMs = now + 1000,
                syncedPlan = "monthly",
            ),
            now,
        )
        assertThat(synced.plan).isEqualTo("monthly")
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

    @Test
    fun `a server-blocked key grants nothing until the block clears`() {
        for (reason in listOf("superseded", "replaced", "revoked", "refunded", "expired")) {
            val blocked = evaluateEntitlement(
                LicenseFacts(keyTier = TIER_PRO, keyBlockedReason = reason),
                now,
            )
            assertThat(blocked.pro).isFalse()
            assertThat(blocked.keyBlockedReason).isEqualTo(reason)
        }
        val cleared = evaluateEntitlement(LicenseFacts(keyTier = TIER_PRO), now)
        assertThat(cleared.pro).isTrue()
        assertThat(cleared.keyBlockedReason).isNull()
    }

    @Test
    fun `a blocked key does not cancel a trial or a synced grant`() {
        val trial = evaluateEntitlement(
            LicenseFacts(
                keyTier = TIER_PRO,
                keyBlockedReason = "superseded",
                trialStartedAtMs = now,
            ),
            now,
        )
        assertThat(trial.pro).isTrue()
        assertThat(trial.source).isEqualTo(EntitlementSource.TRIAL)
        assertThat(trial.keyBlockedReason).isEqualTo("superseded")
        val synced = evaluateEntitlement(
            LicenseFacts(
                keyTier = TIER_PRO,
                keyBlockedReason = "revoked",
                syncedPro = true,
            ),
            now,
        )
        assertThat(synced.pro).isTrue()
        assertThat(synced.source).isEqualTo(EntitlementSource.SYNCED_FROM_PHONE)
    }

    @Test
    fun `server-confirmed validity extends a verified key but never grants alone`() {
        val renewed = evaluateEntitlement(
            LicenseFacts(
                keyTier = TIER_PRO,
                keyExpiresAtMs = now - 1000,
                keyServerValidUntilMs = now + 1000,
            ),
            now,
        )
        assertThat(renewed.pro).isTrue()
        assertThat(renewed.expiresAtMs).isEqualTo(now + 1000)
        val noKey = evaluateEntitlement(
            LicenseFacts(keyServerValidUntilMs = now + 1000),
            now,
        )
        assertThat(noKey.pro).isFalse()
    }
}
