/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.licensing.EntitlementSource
import com.relay.sms.domain.licensing.LicenseFacts
import com.relay.sms.domain.licensing.evaluateEntitlement
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test

/**
 * License sync flows (Kristin 2026-12-18): removing a key
 * needs the server's acknowledgement first (offline prompts,
 * never silently removes), a refunded verdict blocks Pro,
 * and a settled claim keeps working offline between checks.
 * A legacy `RLY-…` key stands in for an installed key (it
 * installs without a signature); the network is the
 * [LicenseActivationSync.poster] seam. Store state is
 * cleaned up after every test — it is a process singleton.
 */
class LicenseSyncFlowTest {

    private val legacyKey = "RLY-AB12-CD34-EF56-GH78"

    @AfterEach
    fun cleanUp() {
        LicenseActivationSync.poster = LicenseActivationClient::post
        // A free synced grant clears any retained cancelled
        // grant; removeKey alone deliberately keeps one.
        LicenseStore.applySynced(pro = false, cloud = false, expiresAtMs = null)
        LicenseStore.removeKey()
    }

    @Test
    fun `remove offline prompts and keeps the key installed`() = runBlocking {
        LicenseStore.activate(legacyKey)
        var requests = 0
        LicenseActivationSync.poster = { request ->
            requests++
            assertThat(request.intent).isEqualTo(ActivationIntent.REMOVE)
            assertThat(request.licenseKey).isEqualTo(legacyKey)
            ActivationOutcome.Unavailable
        }
        val result = LicenseActivationSync.removeKeyNow()
        assertThat(result).isEqualTo(RemoveKeyResult.NEEDS_CONNECTION)
        assertThat(requests).isEqualTo(1)
        // No silent offline removal: still installed.
        assertThat(LicenseStore.installedKey()).isEqualTo(legacyKey)
    }

    @Test
    fun `remove after server acknowledgement removes locally`() = runBlocking {
        LicenseStore.activate(legacyKey)
        LicenseActivationSync.poster = {
            ActivationOutcome.Claimed(
                refreshedKey = null,
                serverExpiresAtMs = null,
                grace = false,
            )
        }
        val result = LicenseActivationSync.removeKeyNow()
        assertThat(result).isEqualTo(RemoveKeyResult.REMOVED)
        assertThat(LicenseStore.installedKey()).isNull()
        // Removing again is a no-op, not another prompt.
        assertThat(LicenseActivationSync.removeKeyNow())
            .isEqualTo(RemoveKeyResult.NO_KEY)
    }

    @Test
    fun `a refunded verdict blocks pro and persists the reason`() {
        LicenseStore.activate(legacyKey)
        LicenseStore.applyActivationOutcome(
            ActivationOutcome.Blocked("refunded"),
            legacyKey,
        )
        assertThat(LicenseStore.blockedReason).isEqualTo("refunded")
        assertThat(LicenseStore.entitlement.value.pro).isFalse()
        assertThat(LicenseStore.entitlement.value.keyBlockedReason)
            .isEqualTo("refunded")
        // A blocked key is never auto re-checked: only the
        // user re-activating here may claim it back.
        assertThat(
            activationDue(
                hasKey = true,
                blockedReason = "refunded",
                claimPending = false,
                lastAttemptMs = 0L,
                lastCheckMs = 0L,
                nowMs = 86_400_000L * 30,
                explicit = true,
            ),
        ).isNull()
    }

    @Test
    fun `a claimed check records plan and sync version`() {
        LicenseStore.activate(legacyKey)
        LicenseStore.applyActivationOutcome(
            ActivationOutcome.Claimed(
                refreshedKey = null,
                serverExpiresAtMs = null,
                grace = false,
                plan = "annual",
                tier = "pro",
                status = "active",
                syncVersion = 7L,
            ),
            legacyKey,
        )
        assertThat(LicenseStore.syncVersion).isEqualTo(7L)
        assertThat(LicenseStore.blockedReason).isNull()
        // An older answer never rewinds the version.
        LicenseStore.applyActivationOutcome(
            ActivationOutcome.Claimed(
                refreshedKey = null,
                serverExpiresAtMs = null,
                grace = false,
                plan = "annual",
                syncVersion = 3L,
            ),
            legacyKey,
        )
        assertThat(LicenseStore.syncVersion).isEqualTo(7L)
    }

    @Test
    fun `settled claim keeps working offline refunded does not`() {
        val now = 1_000_000L
        val settled = LicenseFacts(
            keyTier = "pro",
            keyExpiresAtMs = now + 86_400_000L,
            keyPlan = "annual",
        )
        // No server verdict: offline grace, Pro stays on.
        assertThat(evaluateEntitlement(settled, now).pro).isTrue()
        // The refund verdict is the only thing that turns
        // a settled claim off between checks.
        val refunded = settled.copy(keyBlockedReason = "refunded")
        assertThat(evaluateEntitlement(refunded, now).pro).isFalse()
        val revoked = settled.copy(keyBlockedReason = "revoked")
        assertThat(evaluateEntitlement(revoked, now).pro).isFalse()
    }

    @Test
    fun `a check seeing a pending cancel or refund acks nothing`() {
        // Opening Relay Pro / checking must not confirm a
        // website cancellation or refund (Kristin
        // 2026-12-19): only Remove does. Seeing one stores
        // no ack and deactivates nothing.
        LicenseStore.activate(legacyKey)
        for (action in listOf("cancel", "refund")) {
            LicenseStore.applyActivationOutcome(
                ActivationOutcome.Claimed(
                    refreshedKey = null,
                    serverExpiresAtMs = null,
                    grace = false,
                    pendingChange = PendingLicenseChange(
                        "chg_$action",
                        action,
                        requiresDeactivation = true,
                    ),
                ),
                legacyKey,
            )
            assertThat(LicenseStore.pendingChangeAck).isNull()
            assertThat(LicenseStore.blockedReason).isNull()
            // Display state only: Relay Pro can say Remove
            // confirms the waiting request (24-hour window).
            assertThat(
                LicenseStore.pendingRemoveChange.value?.action,
            ).isEqualTo(action)
        }
        // Every other prepared action still records its ack.
        LicenseStore.applyActivationOutcome(
            ActivationOutcome.Claimed(
                refreshedKey = null,
                serverExpiresAtMs = null,
                grace = false,
                pendingChange = PendingLicenseChange(
                    "chg_plan",
                    "plan_change",
                    requiresDeactivation = false,
                ),
            ),
            legacyKey,
        )
        assertThat(LicenseStore.pendingChangeAck?.id).isEqualTo("chg_plan")
        assertThat(LicenseStore.pendingRemoveChange.value).isNull()
        // Its result clears the ack owed.
        LicenseStore.applyActivationOutcome(
            ActivationOutcome.Claimed(
                refreshedKey = null,
                serverExpiresAtMs = null,
                grace = false,
                changeResult = LicenseChangeResult("chg_plan", "applied"),
            ),
            legacyKey,
        )
        assertThat(LicenseStore.pendingChangeAck).isNull()
    }

    private fun claimedRemoveOutcome(
        cancel: Boolean?,
        changeResult: LicenseChangeResult? = null,
    ) = ActivationOutcome.Claimed(
        refreshedKey = null,
        serverExpiresAtMs = System.currentTimeMillis() + 86_400_000L,
        grace = false,
        plan = "monthly",
        tier = "pro",
        status = "active",
        cancelAtPeriodEnd = cancel,
        changeResult = changeResult,
    )

    @Test
    fun `remove confirming a cancellation keeps pro without the key`() = runBlocking {
        LicenseStore.activate(legacyKey)
        LicenseActivationSync.poster = {
            claimedRemoveOutcome(
                cancel = true,
                changeResult = LicenseChangeResult(
                    "chg_cancel",
                    "applied",
                    "cancel",
                ),
            )
        }
        assertThat(LicenseActivationSync.removeKeyNow())
            .isEqualTo(RemoveKeyResult.REMOVED)
        // Key and activation gone; the paid period retained.
        assertThat(LicenseStore.installedKey()).isNull()
        val entitlement = LicenseStore.entitlement.value
        assertThat(entitlement.pro).isTrue()
        assertThat(entitlement.source)
            .isEqualTo(EntitlementSource.CANCELLED_SUBSCRIPTION)
        assertThat(entitlement.plan).isEqualTo("monthly")
        assertThat(entitlement.cancelAtPeriodEnd).isTrue()
        // The hub frame carries this same entitlement to
        // tablet/desktop: pro, plan, expiry, cancel flag
        // (LicenseSync.currentFrame reads it directly).
    }

    @Test
    fun `normal remove and refund remove retain nothing`() = runBlocking {
        LicenseStore.activate(legacyKey)
        LicenseActivationSync.poster = { claimedRemoveOutcome(cancel = false) }
        assertThat(LicenseActivationSync.removeKeyNow())
            .isEqualTo(RemoveKeyResult.REMOVED)
        assertThat(LicenseStore.installedKey()).isNull()
        assertThat(LicenseStore.entitlement.value.pro).isFalse()
        // Refund confirmed by Remove: also nothing retained.
        LicenseStore.activate(legacyKey)
        LicenseActivationSync.poster = {
            ActivationOutcome.Blocked("refunded")
        }
        assertThat(LicenseActivationSync.removeKeyNow())
            .isEqualTo(RemoveKeyResult.REMOVED)
        assertThat(LicenseStore.entitlement.value.pro).isFalse()
    }

    @Test
    fun `re-adding the key renews or keeps the countdown`() = runBlocking {
        LicenseStore.activate(legacyKey)
        LicenseActivationSync.poster = { claimedRemoveOutcome(cancel = true) }
        LicenseActivationSync.removeKeyNow()
        assertThat(LicenseStore.entitlement.value.source)
            .isEqualTo(EntitlementSource.CANCELLED_SUBSCRIPTION)
        // Still cancelled on re-add: the countdown stays.
        LicenseStore.activate(legacyKey)
        LicenseStore.applyActivationOutcome(
            claimedRemoveOutcome(cancel = true),
            legacyKey,
        )
        assertThat(LicenseStore.entitlement.value.pro).isTrue()
        assertThat(LicenseStore.entitlement.value.cancelAtPeriodEnd).isTrue()
        // Renewed on the website, then re-added: the claimed
        // cancel=false clears the retained grant outright.
        LicenseStore.applyActivationOutcome(
            claimedRemoveOutcome(cancel = false),
            legacyKey,
        )
        assertThat(LicenseStore.entitlement.value.source)
            .isNotEqualTo(EntitlementSource.CANCELLED_SUBSCRIPTION)
        assertThat(LicenseStore.entitlement.value.cancelAtPeriodEnd).isFalse()
    }

    @Test
    fun `synced cancelled grant shows on a linked device then clears`() {
        val expires = System.currentTimeMillis() + 86_400_000L
        LicenseStore.applySynced(
            pro = true,
            cloud = false,
            expiresAtMs = expires,
            plan = "annual",
            grantSource = "paid",
            cancelAtPeriodEnd = true,
        )
        val entitlement = LicenseStore.entitlement.value
        assertThat(entitlement.pro).isTrue()
        assertThat(entitlement.source)
            .isEqualTo(EntitlementSource.SYNCED_FROM_PHONE)
        assertThat(entitlement.plan).isEqualTo("annual")
        assertThat(entitlement.cancelAtPeriodEnd).isTrue()
        // Renewed on the hub: cancel=false clears the flag.
        LicenseStore.applySynced(
            pro = true,
            cloud = false,
            expiresAtMs = expires,
            plan = "annual",
            grantSource = "paid",
            cancelAtPeriodEnd = false,
        )
        assertThat(LicenseStore.entitlement.value.cancelAtPeriodEnd).isFalse()
        // Expired / free on the hub clears the grant here.
        LicenseStore.applySynced(pro = false, cloud = false, expiresAtMs = null)
        assertThat(LicenseStore.entitlement.value.pro).isFalse()
    }
}
