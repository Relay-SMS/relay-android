/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.licensing

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Server-checked trial claim: only a domain-separated hash
 * of the Android ID leaves the phone, the server end date
 * wins, already-used and offline start nothing.
 */
class TrialActivationTest {

    @Test
    fun `device hash is stable hex and hides the raw id`() {
        val hash = trialDeviceHash("0123456789abcdef")
        assertThat(hash).hasLength(64)
        assertThat(hash).matches("[0-9a-f]{64}")
        assertThat(hash).doesNotContain("0123456789abcdef")
        assertThat(trialDeviceHash("0123456789abcdef")).isEqualTo(hash)
        assertThat(trialDeviceHash("fedcba9876543210")).isNotEqualTo(hash)
    }

    @Test
    fun `active answer carries the server expiry`() {
        val outcome = parseTrialClaimResponse(
            200,
            """{"status":"active","already_claimed":true,""" +
                """"trial_expires_at":"2026-12-30T12:00:00.000Z"}""",
        )
        assertThat(outcome).isInstanceOf(TrialClaimOutcome.Active::class.java)
        assertThat((outcome as TrialClaimOutcome.Active).expiresAtMs)
            .isEqualTo(1798632000000L)
    }

    @Test
    fun `already used and failures start nothing`() {
        assertThat(
            parseTrialClaimResponse(200, """{"status":"already_used"}"""),
        ).isEqualTo(TrialClaimOutcome.AlreadyUsed)
        assertThat(parseTrialClaimResponse(null, null))
            .isEqualTo(TrialClaimOutcome.Offline)
        assertThat(parseTrialClaimResponse(404, "{\"error\":\"not_found\"}"))
            .isEqualTo(TrialClaimOutcome.ServerUnavailable)
        assertThat(parseTrialClaimResponse(503, """{"status":"active"}"""))
            .isEqualTo(TrialClaimOutcome.ServerUnavailable)
        assertThat(parseTrialClaimResponse(200, """{"status":"active"}"""))
            .isEqualTo(TrialClaimOutcome.ServerUnavailable)
        assertThat(parseTrialClaimResponse(200, "not json"))
            .isEqualTo(TrialClaimOutcome.ServerUnavailable)
    }
}
