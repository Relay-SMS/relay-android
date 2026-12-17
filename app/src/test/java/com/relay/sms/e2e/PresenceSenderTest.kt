/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 67 — last active / presence (send side): one 7-byte
 * presence packet per send, on the handshake port, under its
 * own kind — and the radio's verdict comes back unchanged.
 *
 * Round 72 — groups: one 23-byte group packet per member, with
 * the group id derived from the full member list.
 */
class PresenceSenderTest {

    private val address = "+33612345678"

    @Test
    fun `VIEWING sends a presence packet on the handshake port`() {
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk())

        assertThat(presence.sendPresence(address, subId = 3, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(1)
        val sent = sender.sent.single()
        assertThat(sent.address).isEqualTo(address)
        assertThat(sent.subId).isEqualTo(3)
        assertThat(sent.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
        assertThat(sent.kind).isEqualTo(DataSmsKind.PRESENCE)
        assertThat(PresencePacket.decode(sent.data)).isTrue()
    }

    @Test
    fun `STOP sends a presence packet with the stopped state`() {
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk())

        assertThat(presence.sendPresence(address, subId = null, viewing = false)).isTrue()
        assertThat(sender.sent).hasSize(1)
        assertThat(PresencePacket.decode(sender.sent.single().data)).isFalse()
    }

    @Test
    fun `repeat VIEWING inside the coalesce window sends once`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        // Thread open/close flapping: repeats inside the window
        // are coalesced (reported sent, nothing on the radio).
        now += 10_000L
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(1)

        // The 20 s heartbeat is past the window and always goes
        // out — at the old 45 s window it was coalesced away
        // and real sends landed 60 s apart, past the receiver's
        // 45 s active window.
        now += 10_000L
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `a refused VIEWING does not coalesce away its retry`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender(result = false)
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isFalse()
        // Only an accepted send is recorded: the retry inside
        // the window reaches the radio instead of being
        // reported sent without sending.
        now += 5_000L
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isFalse()
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `STOP clears coalescing so a genuine return re-sends`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        presence.sendPresence(address, subId = null, viewing = true)
        now += 5_000L
        presence.sendPresence(address, subId = null, viewing = false)
        now += 5_000L
        presence.sendPresence(address, subId = null, viewing = true)
        // VIEWING, STOP, VIEWING — none coalesced across a STOP.
        assertThat(sender.sent).hasSize(3)
    }

    @Test
    fun `linked VIEWING collapses into the phone stream for 40 seconds`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        // The phone's own VIEWING goes out.
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        // Desktop and tablet heartbeats 20 s later: dropped
        // (reported sent — the peer already holds a fresher
        // VIEWING), where the phone's own 20 s heartbeat
        // would go out past its 15 s window.
        now += 20_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(1)
        // The phone heartbeat refreshes the window.
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(2)
        now += 20_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `linked-only viewing refreshes at 40 seconds, inside the active window`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        // The desktop's 20 s beat coalesces; the 40 s one
        // goes out, before the receiver's 45 s expiry.
        now += 20_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(1)
        now += 20_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `a linked STOP always sends and clears coalescing`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        presence.sendPresence(address, subId = null, viewing = true)
        now += 5_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = false, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
        assertThat(PresencePacket.decode(sender.sent[1].data)).isFalse()
        // Cleared: the next VIEWING, either origin, sends at once.
        now += 5_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(3)
    }

    @Test
    fun `a refused send returns false`() {
        val sender = RecordingDataSmsSender(result = false)
        val presence = PresenceSender(sender, mockk())

        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isFalse()
        // The attempt was still recorded by the fake: the caller
        // decides what a refused send means (the ViewModel leaves
        // its signal inactive, so the next trigger retries).
        assertThat(sender.sent).hasSize(1)
    }

    // ──────── groups (round 72) ────────

    private val bob = "+33611111111"
    private val carol = "+33622222222"
    private val own = "+33633333333"

    private fun groupSender(result: Boolean = true): Pair<RecordingDataSmsSender, PresenceSender> {
        val sender = RecordingDataSmsSender(result = result)
        val sessions = mockk<E2eGroupSessionManager>()
        coEvery { sessions.resolveMemberList(listOf(bob, carol)) } returns
            listOf(bob, carol, own)
        return sender to PresenceSender(sender, sessions)
    }

    @Test
    fun `VIEWING sends a group packet to every member`() = runTest {
        val (sender, presence) = groupSender()

        assertThat(presence.sendGroupPresence(listOf(bob, carol), subId = 3, viewing = true))
            .isTrue()
        assertThat(sender.sent).hasSize(2)
        val first = sender.sent[0]
        assertThat(first.address).isEqualTo(bob)
        assertThat(first.subId).isEqualTo(3)
        assertThat(first.port).isEqualTo(E2eHandshake.E2E_DATA_SMS_PORT)
        assertThat(first.kind).isEqualTo(DataSmsKind.PRESENCE)
        val decoded = GroupPresencePacket.decode(first.data)
        assertThat(decoded?.viewing).isTrue()
        assertThat(decoded?.groupIdHex).isEqualTo(
            E2eGroupWireFormat.deriveGroupIdHex(listOf(bob, carol, own)),
        )
        assertThat(sender.sent[1].address).isEqualTo(carol)
        assertThat(GroupPresencePacket.decode(sender.sent[1].data)?.viewing).isTrue()
    }

    @Test
    fun `group VIEWING does not coalesce the 1-1 VIEWING to the same member`() = runTest {
        var now = 1_000_000L
        val (sender, presence) = groupSender()
        presence.nowMs = { now }

        assertThat(presence.sendGroupPresence(listOf(bob, carol), subId = null, viewing = true))
            .isTrue()
        assertThat(sender.sent).hasSize(2)
        // Same person, different signal: the 1:1 VIEWING inside
        // the window still goes out (separate coalescing keys).
        now += 5_000L
        assertThat(presence.sendPresence(bob, subId = null, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(3)
    }

    @Test
    fun `STOP sends a group packet with the stopped state`() = runTest {
        val (sender, presence) = groupSender()

        assertThat(presence.sendGroupPresence(listOf(bob, carol), subId = null, viewing = false))
            .isTrue()
        assertThat(sender.sent).hasSize(2)
        assertThat(GroupPresencePacket.decode(sender.sent[0].data)?.viewing).isFalse()
        assertThat(GroupPresencePacket.decode(sender.sent[1].data)?.viewing).isFalse()
    }

    @Test
    fun `linked group VIEWING coalesces per member for 40 seconds`() = runTest {
        var now = 1_000_000L
        val (sender, presence) = groupSender()
        presence.nowMs = { now }

        assertThat(presence.sendGroupPresence(listOf(bob, carol), subId = null, viewing = true))
            .isTrue()
        assertThat(sender.sent).hasSize(2)
        // A linked device's group heartbeat 20 s later drops
        // for every member; at 40 s it refreshes.
        now += 20_000L
        assertThat(
            presence.sendGroupPresence(
                listOf(bob, carol),
                subId = null,
                viewing = true,
                linkedOrigin = true,
            ),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
        now += 20_000L
        assertThat(
            presence.sendGroupPresence(
                listOf(bob, carol),
                subId = null,
                viewing = true,
                linkedOrigin = true,
            ),
        ).isTrue()
        assertThat(sender.sent).hasSize(4)
    }

    @Test
    fun `an empty member list sends nothing`() = runTest {
        val (sender, presence) = groupSender()

        assertThat(presence.sendGroupPresence(emptyList(), subId = null, viewing = true))
            .isFalse()
        assertThat(sender.sent).isEmpty()
    }

    @Test
    fun `an unresolvable member list sends nothing`() = runTest {
        val sender = RecordingDataSmsSender()
        val sessions = mockk<E2eGroupSessionManager>()
        coEvery { sessions.resolveMemberList(listOf(bob, carol)) } returns null
        val presence = PresenceSender(sender, sessions)

        assertThat(presence.sendGroupPresence(listOf(bob, carol), subId = null, viewing = true))
            .isFalse()
        assertThat(sender.sent).isEmpty()
    }

    @Test
    fun `a refused group send returns false`() = runTest {
        val (sender, presence) = groupSender(result = false)

        assertThat(presence.sendGroupPresence(listOf(bob, carol), subId = null, viewing = true))
            .isFalse()
        // The attempts were still recorded by the fake: the
        // caller decides what a refused send means (the
        // ViewModel leaves its signal inactive, so the next
        // trigger retries).
        assertThat(sender.sent).hasSize(2)
    }
}
