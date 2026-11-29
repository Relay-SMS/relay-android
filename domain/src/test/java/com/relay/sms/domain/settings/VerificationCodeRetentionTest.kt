/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.settings

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Round 64 — the verification-code retention durations: Keep has no
 * duration (no purge is ever scheduled), and the three timed options
 * are exactly 15 minutes, 1 hour and 24 hours.
 */
class VerificationCodeRetentionTest {

    @Test
    fun `Keep has no duration`() {
        assertThat(VerificationCodeRetention.KEEP.durationMs).isNull()
    }

    @Test
    fun `15 minutes is 900_000 ms`() {
        assertThat(VerificationCodeRetention.MIN_15.durationMs).isEqualTo(15L * 60L * 1_000L)
    }

    @Test
    fun `1 hour is 3_600_000 ms`() {
        assertThat(VerificationCodeRetention.HOUR_1.durationMs).isEqualTo(60L * 60L * 1_000L)
    }

    @Test
    fun `24 hours is 86_400_000 ms`() {
        assertThat(VerificationCodeRetention.HOURS_24.durationMs).isEqualTo(24L * 60L * 60L * 1_000L)
    }

    @Test
    fun `the options are ordered shortest first`() {
        val durations = VerificationCodeRetention.entries.mapNotNull { it.durationMs }
        assertThat(durations).containsExactly(
            15L * 60L * 1_000L,
            60L * 60L * 1_000L,
            24L * 60L * 60L * 1_000L,
        ).inOrder()
    }
}
