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

        // No heartbeat: a refresh only goes out once the
        // 5 minute coalesce window has passed (real activity
        // refreshes VIEWING at most that often).
        now += 290_000L
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `VIEWING coalescing survives a restart`() {
        // 2026-12-17: an unlock/app-switch restart re-armed
        // the coalesce and the first thread entry re-sent a
        // VIEWING the peer already held.
        val file = java.io.File(
            java.nio.file.Files.createTempDirectory("presence-clock").toFile(),
            "clock.txt",
        )
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val first = PresenceSender(
            sender,
            mockk(),
            signalClock = AutomaticSignalClock(file),
        ).apply { nowMs = { now } }
        assertThat(first.sendPresence(address, subId = null, viewing = true)).isTrue()
        now += 10_000L
        val restarted = PresenceSender(
            sender,
            mockk(),
            signalClock = AutomaticSignalClock(file),
        ).apply { nowMs = { now } }
        assertThat(restarted.sendPresence(address, subId = null, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(1)
        // A STOP still clears it, persisted too.
        restarted.sendPresence(address, subId = null, viewing = false)
        val third = PresenceSender(
            sender,
            mockk(),
            signalClock = AutomaticSignalClock(file),
        ).apply { nowMs = { now } }
        third.sendPresence(address, subId = null, viewing = true)
        assertThat(sender.sent).hasSize(3)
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
    fun `duplicate STOP inside grace sends once`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        presence.sendPresence(address, subId = null, viewing = true)
        now += 5_000L
        presence.sendPresence(address, subId = null, viewing = false)
        now += 1_000L
        assertThat(presence.sendPresence(address, subId = null, viewing = false)).isTrue()
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `quick re-enter inside flap grace sends nothing`() {
        // Kristin 2026-12-18: enter +1, leave +1, quick
        // re-enter another +1. The held STOP must cancel and
        // the VIEWING coalesce: re-enter is +0.
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { stopGraceMs = 200L }
        presence.sendPresence(address, subId = null, viewing = true)
        presence.sendPresence(address, subId = null, viewing = false, stopGrace = true)
        assertThat(sender.sent).hasSize(1)
        presence.sendPresence(address, subId = null, viewing = true)
        Thread.sleep(300L)
        assertThat(sender.sent).hasSize(1)
    }

    @Test
    fun `held STOP sends once when grace expires without return`() {
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { stopGraceMs = 50L }
        presence.sendPresence(address, subId = null, viewing = true)
        presence.sendPresence(address, subId = null, viewing = false, stopGrace = true)
        assertThat(sender.sent).hasSize(1)
        Thread.sleep(200L)
        assertThat(sender.sent).hasSize(2)
        assertThat(PresencePacket.decode(sender.sent[1].data)).isFalse()
    }

    @Test
    fun `immediate STOP cancels a held STOP`() {
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { stopGraceMs = 200L }
        presence.sendPresence(address, subId = null, viewing = true)
        presence.sendPresence(address, subId = null, viewing = false, stopGrace = true)
        presence.sendPresence(address, subId = null, viewing = false)
        Thread.sleep(300L)
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `linked VIEWING collapses into the phone stream for 5 minutes`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        // The phone's own VIEWING goes out.
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        // Desktop and tablet VIEWING 20 s later: dropped
        // (reported sent — the peer already holds a fresher
        // VIEWING). The phone's own repeat coalesces too:
        // no heartbeat stream from any device.
        now += 20_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(1)
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(1)
        // Past the 5 minute window a refresh goes out again.
        now += 280_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `linked-only viewing refreshes at 5 minutes, inside the active window`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        // The desktop's repeat inside 5 minutes coalesces;
        // the one at 5 minutes goes out, before the
        // receiver's 10 minute expiry.
        now += 20_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(1)
        now += 280_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
    }

    @Test
    fun `a linked STOP is suppressed while the phone still views`() {
        // Kristin 2026-12-18: desktop idle/suspend STOP while
        // the phone sat in the thread cost a segment, killed
        // Active, and the next VIEWING paid again.
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        presence.sendPresence(address, subId = null, viewing = true)
        now += 5_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = false, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(1)
        // The phone's own exit still sends the one STOP, and
        // clears coalescing for a genuine return.
        now += 5_000L
        assertThat(presence.sendPresence(address, subId = null, viewing = false)).isTrue()
        assertThat(sender.sent).hasSize(2)
        assertThat(PresencePacket.decode(sender.sent[1].data)).isFalse()
        now += 5_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(3)
    }

    @Test
    fun `phone away with linked scrolled remaining holds transition`() {
        // Screen-off +2 (Kristin 2026-12-22): phone bottom +
        // linked scrolled, phone leaves with flap grace — the
        // bottom->scrolled transition must ride the grace,
        // not send at once (then Away again when linked left).
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }
        presence.sendPresence(
            address,
            subId = null,
            PresenceSignal(PresenceState.ViewingBottom),
        )
        now += 5_000L
        presence.sendPresence(
            address,
            subId = null,
            PresenceSignal(PresenceState.ViewingScrolled),
            linkedOrigin = true,
        )
        val before = sender.sent.size
        now += 5_000L
        assertThat(
            presence.sendPresence(
                address,
                subId = null,
                PresenceSignal(PresenceState.Away),
                stopGrace = true,
            ),
        ).isTrue()
        assertThat(sender.sent).hasSize(before)
    }

    @Test
    fun `a linked-only STOP sends and clears coalescing`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        presence.sendPresence(address, subId = null, viewing = true, linkedOrigin = true)
        now += 5_000L
        assertThat(
            presence.sendPresence(address, subId = null, viewing = false, linkedOrigin = true),
        ).isTrue()
        assertThat(sender.sent).hasSize(2)
        assertThat(PresencePacket.decode(sender.sent[1].data)).isFalse()
    }

    @Test
    fun `flap re-enter after coalesce expiry inside active window sends nothing`() {
        // Kristin 2026-12-18: idle in thread past the 5-minute
        // coalesce, exit + re-enter + exit cost +2 presence
        // (fresh VIEWING on re-enter, STOP on exit) instead of
        // the +1 exit alone. The held STOP never went out and
        // the peer still holds Active, so re-enter is +0.
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply {
            nowMs = { now }
            stopGraceMs = 50L
        }
        presence.sendPresence(address, subId = null, viewing = true)
        now += 6 * 60_000L
        presence.sendPresence(address, subId = null, viewing = false, stopGrace = true)
        now += 5_000L
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(1)
        // Final exit: the one STOP, after the grace.
        presence.sendPresence(address, subId = null, viewing = false, stopGrace = true)
        Thread.sleep(200L)
        assertThat(sender.sent).hasSize(2)
        assertThat(PresencePacket.decode(sender.sent[1].data)).isFalse()
    }

    @Test
    fun `flap re-enter past the active window restores Active with one VIEWING`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply {
            nowMs = { now }
            stopGraceMs = 50L
        }
        presence.sendPresence(address, subId = null, viewing = true)
        now += 11 * 60_000L
        presence.sendPresence(address, subId = null, viewing = false, stopGrace = true)
        now += 5_000L
        assertThat(presence.sendPresence(address, subId = null, viewing = true)).isTrue()
        assertThat(sender.sent).hasSize(2)
        assertThat(PresencePacket.decode(sender.sent[1].data)).isTrue()
    }

    @Test
    fun `boot answer STOP is suppressed while viewing, sent when not`() {
        var now = 1_000_000L
        val sender = RecordingDataSmsSender()
        val presence = PresenceSender(sender, mockk()).apply { nowMs = { now } }

        presence.sendPresence(address, subId = null, viewing = true)
        now += 5_000L
        assertThat(presence.sendBootAnswerStop(address, subId = null)).isTrue()
        assertThat(sender.sent).hasSize(1)
        assertThat(presence.isPeerViewingHeld(address)).isTrue()
        // Genuine exit, then a boot answer STOP goes out.
        presence.sendPresence(address, subId = null, viewing = false)
        assertThat(sender.sent).hasSize(2)
        assertThat(presence.isPeerViewingHeld(address)).isFalse()
        now += 60_000L
        assertThat(presence.sendBootAnswerStop(address, subId = null)).isTrue()
        assertThat(sender.sent).hasSize(3)
        assertThat(PresencePacket.decode(sender.sent[2].data)).isFalse()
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
    fun `linked group VIEWING coalesces per member for 5 minutes`() = runTest {
        var now = 1_000_000L
        val (sender, presence) = groupSender()
        presence.nowMs = { now }

        assertThat(presence.sendGroupPresence(listOf(bob, carol), subId = null, viewing = true))
            .isTrue()
        assertThat(sender.sent).hasSize(2)
        // A linked device's group VIEWING 20 s later drops
        // for every member; at 5 minutes it refreshes.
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
        now += 280_000L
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
    fun `group flap re-enter after coalesce expiry sends nothing per member`() = runTest {
        var now = 1_000_000L
        val (sender, presence) = groupSender()
        presence.nowMs = { now }
        presence.stopGraceMs = 50L

        assertThat(presence.sendGroupPresence(listOf(bob, carol), subId = null, viewing = true))
            .isTrue()
        assertThat(sender.sent).hasSize(2)
        now += 6 * 60_000L
        assertThat(presence.scheduleGroupPresenceStop(listOf(bob, carol), subId = null)).isTrue()
        now += 5_000L
        assertThat(presence.sendGroupPresence(listOf(bob, carol), subId = null, viewing = true))
            .isTrue()
        assertThat(sender.sent).hasSize(2)
        // Final exit: one STOP per member after the grace.
        assertThat(presence.scheduleGroupPresenceStop(listOf(bob, carol), subId = null)).isTrue()
        Thread.sleep(200L)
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
