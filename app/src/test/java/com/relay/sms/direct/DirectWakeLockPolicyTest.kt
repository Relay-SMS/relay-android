/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.direct

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/**
 * The screen-off wakelock bound (Kristin, 2026-12-30):
 * held inside the idle window, refreshed by real
 * activity only, never indefinite.
 */
class DirectWakeLockPolicyTest {

    private val idle = DirectExtrasPolicy.IDLE_TEARDOWN_MS
    private val grace = DirectWakeLockPolicy.GRACE_MS
    private val throttle = DirectWakeLockPolicy.REFRESH_THROTTLE_MS

    @Test
    fun `deadline is one idle window plus grace from real activity`() {
        assertThat(DirectWakeLockPolicy.deadlineFor(1_000L))
            .isEqualTo(1_000L + idle + grace)
    }

    @Test
    fun `acquire timeout is hard capped at one bounded hold`() {
        val cap = idle + grace + throttle
        assertThat(
            DirectWakeLockPolicy.acquireTimeoutMs(0L, Long.MAX_VALUE / 2),
        ).isEqualTo(cap)
        assertThat(DirectWakeLockPolicy.acquireTimeoutMs(5_000L, 5_000L))
            .isEqualTo(throttle)
    }

    @Test
    fun `first real activity acquires, typing inside throttle does not`() {
        val state = DirectWakeLockState()
        assertThat(state.onRealActivity("peer", 0L)).isNotNull()
        // Unlimited-cadence direct typing touches idle
        // per packet; the lock must not churn per packet.
        assertThat(state.onRealActivity("peer", 1_000L)).isNull()
        assertThat(state.onRealActivity("peer", throttle - 1)).isNull()
    }

    @Test
    fun `real activity past the throttle refreshes the hold`() {
        val state = DirectWakeLockState()
        val first = state.onRealActivity("peer", 0L)
        assertThat(first).isNotNull()
        val refreshed = state.onRealActivity("peer", throttle + 1_000L)
        assertThat(refreshed).isNotNull()
        // The refreshed hold still cannot exceed one
        // bounded window from the refresh moment.
        assertThat(refreshed!!).isAtMost(idle + grace + throttle)
    }

    @Test
    fun `heartbeat-only passage of time releases at the deadline`() {
        val state = DirectWakeLockState()
        state.onRealActivity("peer", 0L)
        // No real activity after t=0: sweep inside the
        // window holds, sweep at the deadline releases.
        assertThat(state.sweep(idle)).isFalse()
        assertThat(state.sweep(idle + grace)).isTrue()
        // Sweeping again is a no-op, not a second release.
        assertThat(state.sweep(idle + grace + 1_000L)).isFalse()
    }

    @Test
    fun `closing the last peer releases, other peers keep holding`() {
        val state = DirectWakeLockState()
        state.onRealActivity("a", 0L)
        state.onRealActivity("b", 0L)
        assertThat(state.onPeerClosed("a")).isFalse()
        assertThat(state.onPeerClosed("b")).isTrue()
    }

    @Test
    fun `one peer expiring does not release while another is warm`() {
        val state = DirectWakeLockState()
        state.onRealActivity("a", 0L)
        state.onRealActivity("b", idle)
        assertThat(state.sweep(idle + grace)).isFalse()
        assertThat(state.sweep(2 * idle + grace)).isTrue()
    }

    @Test
    fun `activity after full release acquires again`() {
        val state = DirectWakeLockState()
        state.onRealActivity("peer", 0L)
        assertThat(state.onPeerClosed("peer")).isTrue()
        assertThat(state.onRealActivity("peer", 10_000L)).isNotNull()
    }
}
