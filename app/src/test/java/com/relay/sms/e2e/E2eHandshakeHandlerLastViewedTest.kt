/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.repository.ConversationRepository
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 73 — last active / presence (boot-ping fix, hub side):
 * a last-viewed frame records the PEER's reported time as
 * last-seen, never the arrival time — and a boot-answer STOP
 * (old build, no frame) stamps NOTHING, keeping the existing
 * last-seen. Both halves are also never forwarded to linked
 * devices: the corrected value rides the next
 * `presence_snapshot`, and forwarding either would stamp the
 * arrival time there. A live STOP (no boot request behind it)
 * still stamps and forwards exactly as before.
 */
class E2eHandshakeHandlerLastViewedTest {

    private val groupIdHex = "0123456789abcdef0123456789abcdef"

    private data class Forwarded(
        val conversationId: Long,
        val sender: String,
        val viewing: Boolean,
        val atMs: Long,
    )

    private class RecordingSink : PresenceSyncSink {
        val forwarded = mutableListOf<Forwarded>()

        override suspend fun forwardPresence(
            conversationId: Long,
            senderAddress: String,
            viewing: Boolean,
            receivedAtMs: Long,
        ) {
            forwarded += Forwarded(conversationId, senderAddress, viewing, receivedAtMs)
        }
    }

    private fun oneToOneHarness(
        manager: PresenceManager,
        sink: PresenceSyncSink,
        conversationId: Long?,
    ): E2eHandshakeHandlerHarness {
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns conversationId
        return E2eHandshakeHandlerHarness(
            presenceManager = manager,
            presenceSyncSink = sink,
            conversationRepo = repo,
        )
    }

    @Test
    fun `a boot answer records the reported time not the arrival time`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)
        // The peer viewed at HANDLER_NOW, then we booted and asked.
        manager.onPresenceReceived(HANDLER_CONV_ID, viewing = true, HANDLER_NOW)
        val askedAt = HANDLER_NOW + 3_600_000L
        manager.noteBootRequested(HANDLER_CONV_ID, askedAt)
        // The STOP (boot answer) clears "Active now" but stamps nothing.
        val answerAt = askedAt + 5_000L
        harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = false),
            3,
            answerAt,
        )
        assertThat(manager.isActive(HANDLER_CONV_ID)).isFalse()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(HANDLER_NOW)
        // The frame: the peer last viewed an hour after that VIEWING.
        val reportedAt = HANDLER_NOW + 1_800_000L
        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            LastViewedPacket.encode(reportedAt),
            3,
            answerAt + 1_000L,
        )

        assertThat(handled).isTrue()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(reportedAt)
        assertThat(manager.isActive(HANDLER_CONV_ID)).isFalse()
        assertThat(sink.forwarded).isEmpty()
    }

    @Test
    fun `an old-build boot answer without the frame does not move last-seen`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)
        manager.onPresenceReceived(HANDLER_CONV_ID, viewing = true, HANDLER_NOW)
        manager.noteBootRequested(HANDLER_CONV_ID, HANDLER_NOW + 3_600_000L)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = false),
            3,
            HANDLER_NOW + 3_605_000L,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isFalse()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(HANDLER_NOW)
        assertThat(sink.forwarded).isEmpty()
    }

    @Test
    fun `a live STOP still stamps the arrival time and forwards`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)
        manager.onPresenceReceived(HANDLER_CONV_ID, viewing = true, HANDLER_NOW)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = false),
            3,
            HANDLER_NOW + 60_000L,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isFalse()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(HANDLER_NOW + 60_000L)
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, viewing = false, HANDLER_NOW + 60_000L),
        )
    }

    @Test
    fun `a STOP after the boot window is live again`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)
        manager.onPresenceReceived(HANDLER_CONV_ID, viewing = true, HANDLER_NOW)
        manager.noteBootRequested(HANDLER_CONV_ID, HANDLER_NOW)

        val lateAt = HANDLER_NOW + PresencePolicy.BOOT_ANSWER_WINDOW_MS + 1_000L
        harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = false),
            3,
            lateAt,
        )

        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(lateAt)
        assertThat(sink.forwarded).hasSize(1)
    }

    @Test
    fun `a group frame records the member's reported time not the arrival time`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = E2eHandshakeHandlerHarness(
            presenceManager = manager,
            presenceSyncSink = sink,
        )
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns
            HANDLER_CONV_ID
        val reportedAt = HANDLER_NOW - 3_600_000L

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            GroupLastViewedPacket.encode(groupIdHex, reportedAt),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.groupLastSeenMsFor(HANDLER_CONV_ID, HANDLER_BOB))
            .isEqualTo(reportedAt)
        assertThat(manager.isGroupMemberActive(HANDLER_CONV_ID, HANDLER_BOB)).isFalse()
        assertThat(sink.forwarded).isEmpty()
    }

    @Test
    fun `an old-build group boot answer does not move group last-seen`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = E2eHandshakeHandlerHarness(
            presenceManager = manager,
            presenceSyncSink = sink,
        )
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns
            HANDLER_CONV_ID
        manager.onGroupPresenceReceived(
            HANDLER_CONV_ID,
            HANDLER_BOB,
            viewing = true,
            HANDLER_NOW,
        )
        manager.noteGroupBootRequested(HANDLER_CONV_ID, HANDLER_BOB, HANDLER_NOW + 3_600_000L)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            GroupPresencePacket.encode(groupIdHex, viewing = false),
            3,
            HANDLER_NOW + 3_605_000L,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isGroupMemberActive(HANDLER_CONV_ID, HANDLER_BOB)).isFalse()
        assertThat(manager.groupLastSeenMsFor(HANDLER_CONV_ID, HANDLER_BOB))
            .isEqualTo(HANDLER_NOW)
        assertThat(sink.forwarded).isEmpty()
    }

    @Test
    fun `a frame with an older reported time does not regress last-seen`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)
        manager.onPresenceReceived(HANDLER_CONV_ID, viewing = true, HANDLER_NOW)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            LastViewedPacket.encode(HANDLER_NOW - 60_000L),
            3,
            HANDLER_NOW + 120_000L,
        )

        assertThat(handled).isTrue()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(HANDLER_NOW)
    }
}
