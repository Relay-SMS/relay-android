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
 * 2026-12-15 — decrypt-failure visibility and thread-open
 * session recovery (see [DecryptFailureRecoveryPolicy]).
 */
class DecryptFailureRecoveryPolicyTest {

    @Test
    fun `text payloads show a placeholder, internal payloads do not`() {
        val visible = listOf(
            E2eWireFormat.PayloadType.TEXT,
            E2eWireFormat.PayloadType.TEXT_REPLY,
            E2eWireFormat.PayloadType.IDENTIFIED_TEXT,
            E2eWireFormat.PayloadType.GROUP_TEXT,
            E2eWireFormat.PayloadType.GROUP_TEXT_REPLY,
            E2eWireFormat.PayloadType.GROUP_IDENTIFIED_TEXT,
        )
        val internal = E2eWireFormat.PayloadType.entries - visible.toSet()

        visible.forEach { type ->
            assertThat(DecryptFailureRecoveryPolicy.showsPlaceholder(type)).isTrue()
        }
        internal.forEach { type ->
            assertThat(DecryptFailureRecoveryPolicy.showsPlaceholder(type)).isFalse()
        }
    }

    @Test
    fun `no placeholder means no thread-open rescue`() {
        assertThat(
            DecryptFailureRecoveryPolicy.shouldRescueOnThreadOpen(
                newestPlaceholderAtMs = null,
                lastProbeAtMs = null,
                nowMs = NOW,
            ),
        ).isFalse()
    }

    @Test
    fun `a placeholder newer than the last probe rescues on thread open`() {
        // The failure postdates the last rescue attempt — its
        // own rescue was refused (carrier cooldown / throttle),
        // so opening the thread re-fires it.
        assertThat(
            DecryptFailureRecoveryPolicy.shouldRescueOnThreadOpen(
                newestPlaceholderAtMs = NOW - 1_000L,
                lastProbeAtMs = NOW - 60_000L,
                nowMs = NOW,
            ),
        ).isTrue()
        assertThat(
            DecryptFailureRecoveryPolicy.shouldRescueOnThreadOpen(
                newestPlaceholderAtMs = NOW - 1_000L,
                lastProbeAtMs = null,
                nowMs = NOW,
            ),
        ).isTrue()
    }

    @Test
    fun `an already-rescued placeholder does not probe on every thread open`() {
        // Rescue already went out after the failure and the
        // bundle has not landed: no probe per open and no
        // daily repeat (2026-12-17, Kristin) — one automatic
        // rescue per incident, then the banner/manual Retry.
        assertThat(
            DecryptFailureRecoveryPolicy.shouldRescueOnThreadOpen(
                newestPlaceholderAtMs = NOW - 60_000L,
                lastProbeAtMs = NOW - 30_000L,
                nowMs = NOW,
            ),
        ).isFalse()
        assertThat(
            DecryptFailureRecoveryPolicy.shouldRescueOnThreadOpen(
                newestPlaceholderAtMs = NOW - DAY - 60_000L,
                lastProbeAtMs = NOW - DAY,
                nowMs = NOW,
            ),
        ).isFalse()
    }

    @Test
    fun `an old placeholder never rescues on thread open`() {
        // Kristin 2026-12-17: switch-back into a healthy
        // thread raised the banner off an old row. Stale
        // placeholders mint neither a probe nor a banner.
        assertThat(
            DecryptFailureRecoveryPolicy.shouldRescueOnThreadOpen(
                newestPlaceholderAtMs = NOW - 2 * DAY,
                lastProbeAtMs = null,
                nowMs = NOW,
            ),
        ).isFalse()
    }

    @Test
    fun `banner needs a rescue incident, not just a placeholder`() {
        val grace = DecryptFailureRecoveryPolicy.RESCUE_BANNER_GRACE_MS
        // No placeholder / no rescue sent: never.
        assertThat(
            DecryptFailureRecoveryPolicy.showsRescueBanner(
                null,
                NOW - grace,
                null,
                NOW,
            ),
        ).isFalse()
        assertThat(
            DecryptFailureRecoveryPolicy.showsRescueBanner(
                NOW - DAY,
                null,
                null,
                NOW,
            ),
        ).isFalse()
        // Rescue sent but grace not elapsed: not yet.
        assertThat(
            DecryptFailureRecoveryPolicy.showsRescueBanner(
                NOW - 60_000L,
                NOW - 60_000L,
                null,
                NOW,
            ),
        ).isFalse()
        // Fresh failure, rescue sent, grace elapsed: shows.
        assertThat(
            DecryptFailureRecoveryPolicy.showsRescueBanner(
                NOW - grace - 60_000L,
                NOW - grace,
                null,
                NOW,
            ),
        ).isTrue()
        // Placeholder far older than the incident: history.
        assertThat(
            DecryptFailureRecoveryPolicy.showsRescueBanner(
                NOW - 3 * DAY,
                NOW - grace,
                null,
                NOW,
            ),
        ).isFalse()
        // A readable encrypted message since the placeholder:
        // the session is healthy again, banner clears.
        assertThat(
            DecryptFailureRecoveryPolicy.showsRescueBanner(
                NOW - grace - 60_000L,
                NOW - grace,
                NOW - 30_000L,
                NOW,
            ),
        ).isFalse()
    }

    @Test
    fun `details retry only while failure is latest from peer`() {
        // No failure: no retry, box taps to safety number.
        assertThat(
            DecryptFailureRecoveryPolicy.showsDetailsRetry(null, NOW),
        ).isFalse()
        // Failure is the newest incoming encrypted row: retry.
        assertThat(
            DecryptFailureRecoveryPolicy.showsDetailsRetry(NOW - 60_000L, null),
        ).isTrue()
        assertThat(
            DecryptFailureRecoveryPolicy.showsDetailsRetry(
                NOW - 60_000L,
                NOW - 120_000L,
            ),
        ).isTrue()
        // Readable encrypted message since the failure: session
        // healthy, old row must not resurrect the retries.
        assertThat(
            DecryptFailureRecoveryPolicy.showsDetailsRetry(
                NOW - 120_000L,
                NOW - 60_000L,
            ),
        ).isFalse()
    }

    private companion object {
        const val NOW: Long = 1_800_000_000_000L
        const val DAY: Long = 24 * 60 * 60 * 1000L
    }
}
