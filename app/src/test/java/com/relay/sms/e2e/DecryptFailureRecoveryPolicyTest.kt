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
            ),
        ).isTrue()
        assertThat(
            DecryptFailureRecoveryPolicy.shouldRescueOnThreadOpen(
                newestPlaceholderAtMs = NOW - 1_000L,
                lastProbeAtMs = null,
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
            ),
        ).isFalse()
        assertThat(
            DecryptFailureRecoveryPolicy.shouldRescueOnThreadOpen(
                newestPlaceholderAtMs = NOW - DAY - 60_000L,
                lastProbeAtMs = NOW - DAY,
            ),
        ).isFalse()
    }

    @Test
    fun `banner shows only after the rescue grace`() {
        assertThat(
            DecryptFailureRecoveryPolicy.showsRescueBanner(null, NOW),
        ).isFalse()
        assertThat(
            DecryptFailureRecoveryPolicy.showsRescueBanner(NOW - 60_000L, NOW),
        ).isFalse()
        assertThat(
            DecryptFailureRecoveryPolicy.showsRescueBanner(
                NOW - DecryptFailureRecoveryPolicy.RESCUE_BANNER_GRACE_MS,
                NOW,
            ),
        ).isTrue()
    }

    private companion object {
        const val NOW: Long = 1_800_000_000_000L
        const val DAY: Long = 24 * 60 * 60 * 1000L
    }
}
