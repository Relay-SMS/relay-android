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
import io.mockk.verify
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 67 — last active / presence (receive side): a 1:1
 * presence packet lands in the presence store (VIEWING and STOP
 * alike), with the sender address resolved to its 1:1
 * conversation — and nothing else happens: no message, no
 * notification, no notice, no error-log entry per heartbeat.
 * The packet is decoded before the handshake dispatch, so the
 * `0x06` type never reaches the handshake decoder's
 * UNKNOWN_TYPE failure.
 */
class E2eHandshakeHandlerPresenceTest {

    private fun oneToOneHarness(
        manager: PresenceManager,
        conversationId: Long?,
    ): E2eHandshakeHandlerHarness {
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns conversationId
        return E2eHandshakeHandlerHarness(
            presenceManager = manager,
            conversationRepo = repo,
        )
    }

    @Test
    fun `a VIEWING packet marks the peer active`() = runTest {
        val manager = PresenceManager(this, null, null)
        val harness = oneToOneHarness(manager, HANDLER_CONV_ID)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isTrue()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(HANDLER_NOW)
    }

    @Test
    fun `a STOP packet clears the active mark but keeps last seen`() = runTest {
        val manager = PresenceManager(this, null, null)
        val harness = oneToOneHarness(manager, HANDLER_CONV_ID)

        harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )
        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = false),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isFalse()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(HANDLER_NOW)
    }

    @Test
    fun `a presence packet with no conversation is handled and records nothing`() = runTest {
        val manager = PresenceManager(this, null, null)
        val harness = oneToOneHarness(manager, conversationId = null)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.activeConversationIds.value).isEmpty()
        assertThat(manager.lastSeenMs.value).isEmpty()
    }

    // Round 72 — sending-only gating: a presence packet lands
    // whether or not this phone's own toggle is on. The send
    // side is what the toggle closes — see the thread
    // ViewModel's gate.
    @Test
    fun `a presence packet lands regardless of the toggle`() = runTest {
        val manager = PresenceManager(this, null, null)
        val harness = oneToOneHarness(manager, HANDLER_CONV_ID)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isTrue()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(HANDLER_NOW)
    }

    @Test
    fun `a presence packet writes nothing to the error log`() = runTest {
        val manager = PresenceManager(this, null, null)
        val harness = oneToOneHarness(manager, HANDLER_CONV_ID)

        harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )
        harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = false),
            3,
            HANDLER_NOW,
        )

        // A heartbeat every 20 s must never spam the log — the
        // relaxed recorder mock records the zero.
        verify(exactly = 0) { harness.recorder.recordEvent(any(), any()) }
    }

    @Test
    fun `a presence packet expires to last seen after the 10 minute window`() = runTest {
        val manager = PresenceManager(this, null, null)
        val harness = oneToOneHarness(manager, HANDLER_CONV_ID)

        harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )
        assertThat(manager.isActive(HANDLER_CONV_ID)).isTrue()

        advanceTimeBy(600_000L)
        runCurrent()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isFalse()
        assertThat(manager.lastSeenMsFor(HANDLER_CONV_ID)).isEqualTo(HANDLER_NOW)
    }
}
