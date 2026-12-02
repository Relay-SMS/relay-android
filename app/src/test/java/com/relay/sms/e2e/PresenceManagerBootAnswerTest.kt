/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 73 — last active / presence (boot-ping fix, manager):
 * a STOP that answers OUR boot request clears "Active now"
 * but stamps NOTHING — the arrival time is not the peer's
 * last-seen — while a last-viewed frame records the REPORTED
 * time, forward-only. The same rules hold per group member.
 */
class PresenceManagerBootAnswerTest {

    private val convId = 11L
    private val bob = "+33612345678"
    private val now = 1_800_000_000_000L

    @Test
    fun `a STOP inside the boot window is a boot answer`() = runTest {
        val manager = PresenceManager(this, null, null)

        assertThat(manager.isBootAnswer(convId, now)).isFalse()
        manager.noteBootRequested(convId, now)
        assertThat(manager.isBootAnswer(convId, now)).isTrue()
        assertThat(
            manager.isBootAnswer(convId, now + PresencePolicy.BOOT_ANSWER_WINDOW_MS),
        ).isTrue()
        assertThat(
            manager.isBootAnswer(convId, now + PresencePolicy.BOOT_ANSWER_WINDOW_MS + 1L),
        ).isFalse()
    }

    @Test
    fun `a boot-answer STOP clears active but keeps last-seen`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(convId, viewing = true, now)
        assertThat(manager.isActive(convId)).isTrue()

        manager.onPresenceReceived(convId, viewing = false, now + 60_000L, stampLastSeen = false)

        assertThat(manager.isActive(convId)).isFalse()
        assertThat(manager.lastSeenMsFor(convId)).isEqualTo(now)
    }

    @Test
    fun `a live STOP still stamps`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(convId, viewing = true, now)

        manager.onPresenceReceived(convId, viewing = false, now + 60_000L)

        assertThat(manager.isActive(convId)).isFalse()
        assertThat(manager.lastSeenMsFor(convId)).isEqualTo(now + 60_000L)
    }

    @Test
    fun `a reported time sets last-seen from empty`() = runTest {
        val manager = PresenceManager(this, null, null)

        manager.recordReportedLastSeen(convId, now)

        assertThat(manager.lastSeenMsFor(convId)).isEqualTo(now)
        assertThat(manager.isActive(convId)).isFalse()
    }

    @Test
    fun `a reported time only ever moves last-seen forward`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onPresenceReceived(convId, viewing = true, now)

        manager.recordReportedLastSeen(convId, now - 60_000L)
        assertThat(manager.lastSeenMsFor(convId)).isEqualTo(now)

        manager.recordReportedLastSeen(convId, now + 60_000L)
        assertThat(manager.lastSeenMsFor(convId)).isEqualTo(now + 60_000L)
    }

    @Test
    fun `a group boot-answer STOP clears the member but keeps group last-seen`() = runTest {
        val manager = PresenceManager(this, null, null)
        manager.onGroupPresenceReceived(convId, bob, viewing = true, now)
        assertThat(manager.isGroupMemberActive(convId, bob)).isTrue()

        manager.onGroupPresenceReceived(
            convId,
            bob,
            viewing = false,
            now + 60_000L,
            stampLastSeen = false,
        )

        assertThat(manager.isGroupMemberActive(convId, bob)).isFalse()
        assertThat(manager.groupLastSeenMsFor(convId, bob)).isEqualTo(now)
    }

    @Test
    fun `a group reported time is per-member and forward-only`() = runTest {
        val manager = PresenceManager(this, null, null)
        val carol = "+33687654321"

        manager.recordReportedGroupLastSeen(convId, bob, now)
        manager.recordReportedGroupLastSeen(convId, carol, now - 60_000L)
        assertThat(manager.groupLastSeenMsFor(convId, bob)).isEqualTo(now)
        assertThat(manager.groupLastSeenMsFor(convId, carol)).isEqualTo(now - 60_000L)

        manager.recordReportedGroupLastSeen(convId, bob, now - 60_000L)
        assertThat(manager.groupLastSeenMsFor(convId, bob)).isEqualTo(now)
        assertThat(manager.isGroupMemberActive(convId, bob)).isFalse()
    }

    @Test
    fun `the group boot window is per-member`() = runTest {
        val manager = PresenceManager(this, null, null)
        val carol = "+33687654321"

        manager.noteGroupBootRequested(convId, bob, now)
        assertThat(manager.isGroupBootAnswer(convId, bob, now + 60_000L)).isTrue()
        assertThat(manager.isGroupBootAnswer(convId, carol, now + 60_000L)).isFalse()
        assertThat(
            manager.isGroupBootAnswer(
                convId,
                bob,
                now + PresencePolicy.BOOT_ANSWER_WINDOW_MS + 1L,
            ),
        ).isFalse()
    }
}
