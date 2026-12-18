/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import com.google.common.truth.Truth.assertThat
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
        assertThat(LicenseStore.blockedReason()).isEqualTo("refunded")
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
                nowMs = ACTIVATION_CHECK_INTERVAL_MS * 2,
                force = true,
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
        assertThat(LicenseStore.blockedReason()).isNull()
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
    fun `pending refund deactivates before explicit ack`() {
        LicenseStore.activate(legacyKey)
        LicenseStore.applyActivationOutcome(
            ActivationOutcome.Claimed(
                refreshedKey = null,
                serverExpiresAtMs = null,
                grace = false,
                pendingChange = PendingLicenseChange(
                    "chg_refund",
                    "refund",
                    requiresDeactivation = true,
                ),
            ),
            legacyKey,
        )
        // Pro is off locally before any ack can finalize money.
        assertThat(LicenseStore.blockedReason()).isEqualTo("refunded")
        assertThat(LicenseStore.pendingChangeAck?.id)
            .isEqualTo("chg_refund")
        // Timeout/cancel result undoes the preparatory block.
        LicenseStore.applyActivationOutcome(
            ActivationOutcome.Claimed(
                refreshedKey = null,
                serverExpiresAtMs = null,
                grace = false,
                changeResult = LicenseChangeResult("chg_refund", "expired"),
            ),
            legacyKey,
        )
        assertThat(LicenseStore.blockedReason()).isNull()
        assertThat(LicenseStore.pendingChangeAck).isNull()
    }
}
