/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import io.mockk.coEvery
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 72 — group presence at the handler: a group presence
 * packet resolves its group conversation from the packet's
 * group id and hands the state to the presence store, keyed by
 * the sender (the data-SMS origin address), so the thread can
 * show WHO is viewing the group — and the peer's state is
 * forwarded to linked devices on the same `presence` frame the
 * 1:1 state rides (the frame already carries the sender). The
 * handler itself stays best-effort: an unknown group is dropped
 * silently, a blocked sender is dropped, and a null presence
 * manager (a hand-constructed handler without one) drops the
 * packet the same way — no message, no notification, no notice.
 */
class E2eHandshakeHandlerGroupPresenceTest {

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

    private fun groupPresencePacket(viewing: Boolean): ByteArray =
        GroupPresencePacket.encode(groupIdHex, viewing)

    @Test
    fun `a group VIEWING marks that member active and forwards it`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = E2eHandshakeHandlerHarness(
            presenceManager = manager,
            presenceSyncSink = sink,
        )
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPresencePacket(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isGroupMemberActive(HANDLER_CONV_ID, HANDLER_BOB)).isTrue()
        assertThat(manager.groupLastSeenMsFor(HANDLER_CONV_ID, HANDLER_BOB))
            .isEqualTo(HANDLER_NOW)
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, viewing = true, HANDLER_NOW),
        )
    }

    @Test
    fun `a group STOP clears that member and forwards the stop`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = E2eHandshakeHandlerHarness(
            presenceManager = manager,
            presenceSyncSink = sink,
        )
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        harness.handler.handleDataSms(HANDLER_BOB, groupPresencePacket(viewing = true), 3, HANDLER_NOW)
        assertThat(manager.isGroupMemberActive(HANDLER_CONV_ID, HANDLER_BOB)).isTrue()

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPresencePacket(viewing = false),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isGroupMemberActive(HANDLER_CONV_ID, HANDLER_BOB)).isFalse()
        assertThat(manager.groupLastSeenMsFor(HANDLER_CONV_ID, HANDLER_BOB))
            .isEqualTo(HANDLER_NOW)
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, viewing = true, HANDLER_NOW),
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, viewing = false, HANDLER_NOW),
        )
    }

    @Test
    fun `two members viewing the same group are both recorded`() = runTest {
        val manager = PresenceManager(this, null, null)
        val harness = E2eHandshakeHandlerHarness(presenceManager = manager)
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID
        val carol = "+33698765432"

        harness.handler.handleDataSms(HANDLER_BOB, groupPresencePacket(viewing = true), 3, HANDLER_NOW)
        harness.handler.handleDataSms(carol, groupPresencePacket(viewing = true), 3, HANDLER_NOW)

        assertThat(manager.groupActiveSendersFor(HANDLER_CONV_ID))
            .containsExactly("+33612345678", "+33698765432")
    }

    @Test
    fun `a group presence packet for an unknown group is dropped silently`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = E2eHandshakeHandlerHarness(
            presenceManager = manager,
            presenceSyncSink = sink,
        )
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns null

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPresencePacket(viewing = true),
            3,
            HANDLER_NOW,
        )

        // Handled (a well-formed packet), but no conversation
        // matched, so nothing is recorded or forwarded — and no
        // message, no notification, no notice is produced.
        assertThat(handled).isTrue()
        assertThat(manager.groupActiveSenders.value).isEmpty()
        assertThat(sink.forwarded).isEmpty()
    }

    @Test
    fun `a group presence packet without a presence manager is dropped`() = runTest {
        // The harness default: no presence manager (the existing
        // suites construct the handler this way).
        val harness = E2eHandshakeHandlerHarness()
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPresencePacket(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
    }

    @Test
    fun `a group presence packet from a blocked sender is dropped`() = runTest {
        val manager = PresenceManager(this, null, null)
        val sink = RecordingSink()
        val harness = E2eHandshakeHandlerHarness(
            blocked = setOf(HANDLER_BOB),
            presenceManager = manager,
            presenceSyncSink = sink,
        )
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupPresencePacket(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isFalse()
        assertThat(manager.groupActiveSenders.value).isEmpty()
        assertThat(sink.forwarded).isEmpty()
    }
}
