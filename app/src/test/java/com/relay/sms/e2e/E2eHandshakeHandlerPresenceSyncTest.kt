/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.repository.ConversationRepository
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 69 — the hub forwards PEER presence state to linked
 * devices: a 1:1 presence packet forwards its resolved
 * conversation to the sink (VIEWING, heartbeat and STOP alike),
 * with the sender address and the hub receipt time. The forward
 * rides the same resolution as the hub's own display — an unknown
 * conversation forwards nothing — and it is best-effort: a
 * throwing sink never throws into the receive path, and a missing
 * sink forwards nothing while the display still lands. The mirror
 * of [E2eHandshakeHandlerTypingSyncTest].
 */
class E2eHandshakeHandlerPresenceSyncTest {

    private class FakeSettings(presenceIndicators: Boolean) : AppSettingsSource {
        private val value = AppSettings(
            encryption = EncryptionSettings(
                presenceIndicators = presenceIndicators,
            ),
        )
        override val flow: Flow<AppSettings> = flowOf(value)
        override val state: StateFlow<AppSettings> = MutableStateFlow(value)
        override suspend fun hydratedOrNull(): AppSettings? = value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = Unit
    }

    private data class Forwarded(
        val conversationId: Long,
        val sender: String,
        val viewing: Boolean,
        val atMs: Long,
    )

    private class RecordingSink : PresenceSyncSink {
        val forwarded = mutableListOf<Forwarded>()
        var throwOnForward = false

        override suspend fun forwardPresence(
            conversationId: Long,
            senderAddress: String,
            viewing: Boolean,
            receivedAtMs: Long,
        ) {
            if (throwOnForward) error("boom")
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
    fun `a VIEWING packet forwards the peer state to the sink`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isTrue()
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, viewing = true, HANDLER_NOW),
        )
    }

    @Test
    fun `a STOP packet forwards the stop to the sink`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)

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
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, viewing = true, HANDLER_NOW),
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, viewing = false, HANDLER_NOW),
        )
    }

    @Test
    fun `a heartbeat VIEWING forwards again`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)

        harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )
        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW + 20_000L,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isTrue()
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, viewing = true, HANDLER_NOW),
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, viewing = true, HANDLER_NOW + 20_000L),
        )
    }

    @Test
    fun `a presence packet with no conversation forwards nothing`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, conversationId = null)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.activeConversationIds.value).isEmpty()
        assertThat(sink.forwarded).isEmpty()
    }

    @Test
    fun `a throwing sink never throws into the receive path`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        val sink = RecordingSink().apply { throwOnForward = true }
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)

        // No assertion on the forward itself: the test fails if this throws.
        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        // The hub's own display still landed before the failed forward.
        assertThat(manager.isActive(HANDLER_CONV_ID)).isTrue()
    }

    @Test
    fun `a presence packet without a sink still displays on the hub`() = runTest {
        val manager = PresenceManager(FakeSettings(presenceIndicators = true), this)
        val noSinkHarness = E2eHandshakeHandlerHarness(
            presenceManager = manager,
            conversationRepo = mockk<ConversationRepository>().also {
                coEvery { it.findOneToOneConversationId(HANDLER_BOB) } returns HANDLER_CONV_ID
            },
        )

        val handled = noSinkHarness.handler.handleDataSms(
            HANDLER_BOB,
            PresencePacket.encode(viewing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isActive(HANDLER_CONV_ID)).isTrue()
    }
}
