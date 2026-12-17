/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * 2026-12-17 unlock +8: entering a thread must not spend a
 * Handshake segment asking for a profile already held
 * complete. First sight seeds, the safety net is weekly,
 * and only a missing/incomplete profile asks on the repair
 * backoff.
 */
class ProfileRequestPolicyTest {

    private val now = 1_700_000_000_000L
    private val stamp = 456L

    @Test
    fun `complete profile first sight seeds without sending`() {
        assertThat(
            ProfileRequestPolicy.decide(
                complete = true,
                knownStamp = stamp,
                previous = null,
                now = now,
            ),
        ).isEqualTo(ProfileRequestPolicy.Decision.SEED)
    }

    @Test
    fun `complete profile changed record seeds without sending`() {
        // The record moved since the last ask: the peer
        // answered or pushed — that is the proof, no new ask.
        val previous = AutomaticSignalClock.Entry(now - 60_000L, count = 3, stamp = 123L)
        assertThat(
            ProfileRequestPolicy.decide(true, stamp, previous, now),
        ).isEqualTo(ProfileRequestPolicy.Decision.SEED)
    }

    @Test
    fun `complete profile waits a week then safety-net asks once`() {
        val seeded = AutomaticSignalClock.Entry(now, count = 0, stamp = stamp)
        assertThat(
            ProfileRequestPolicy.decide(
                true,
                stamp,
                seeded,
                now + ProfileRequestPolicy.COMPLETE_INTERVAL_MS - 1,
            ),
        ).isEqualTo(ProfileRequestPolicy.Decision.WAIT)
        assertThat(
            ProfileRequestPolicy.decide(
                true,
                stamp,
                seeded,
                now + ProfileRequestPolicy.COMPLETE_INTERVAL_MS,
            ),
        ).isEqualTo(ProfileRequestPolicy.Decision.SEND)
    }

    @Test
    fun `missing profile asks at once`() {
        assertThat(
            ProfileRequestPolicy.decide(
                complete = false,
                knownStamp = 0L,
                previous = null,
                now = now,
            ),
        ).isEqualTo(ProfileRequestPolicy.Decision.SEND)
    }

    @Test
    fun `incomplete profile keeps the repair backoff`() {
        val asked = AutomaticSignalClock.Entry(now, count = 0, stamp = stamp)
        assertThat(
            ProfileRequestPolicy.decide(false, stamp, asked, now + 60_000L),
        ).isEqualTo(ProfileRequestPolicy.Decision.WAIT)
        assertThat(
            ProfileRequestPolicy.decide(
                false,
                stamp,
                asked,
                now + ProfileRequestPolicy.INCOMPLETE_BACKOFF_MS[0],
            ),
        ).isEqualTo(ProfileRequestPolicy.Decision.SEND)
        // A changed-but-still-incomplete record is a fresh repair.
        assertThat(
            ProfileRequestPolicy.decide(false, stamp + 1, asked, now + 60_000L),
        ).isEqualTo(ProfileRequestPolicy.Decision.SEND)
    }
}
