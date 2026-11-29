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
 * Round 66 — the hub forwards PEER typing state to linked
 * devices: a 1:1 typing packet and a group typing packet each
 * forward their resolved conversation to the sink (START and
 * STOP alike), with the sender address and the hub receipt
 * time. The forward rides the same resolution as the hub's own
 * display — an unknown conversation forwards nothing — and it
 * is best-effort: a throwing sink never throws into the receive
 * path, and a missing sink forwards nothing while the display
 * still lands.
 */
class E2eHandshakeHandlerTypingSyncTest {

    private class FakeSettings(typingIndicators: Boolean) : AppSettingsSource {
        private val value = AppSettings(
            encryption = EncryptionSettings(
                typingIndicators = typingIndicators,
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
        val typing: Boolean,
        val atMs: Long,
    )

    private class RecordingSink : TypingSyncSink {
        val forwarded = mutableListOf<Forwarded>()
        var throwOnForward = false

        override suspend fun forwardTyping(
            conversationId: Long,
            senderAddress: String,
            typing: Boolean,
            receivedAtMs: Long,
        ) {
            if (throwOnForward) error("boom")
            forwarded += Forwarded(conversationId, senderAddress, typing, receivedAtMs)
        }
    }

    private val groupIdHex = "0123456789abcdef0123456789abcdef"

    private fun oneToOneHarness(
        manager: TypingIndicatorManager,
        sink: TypingSyncSink,
        conversationId: Long?,
    ): E2eHandshakeHandlerHarness {
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns conversationId
        return E2eHandshakeHandlerHarness(
            typingManager = manager,
            typingSyncSink = sink,
            conversationRepo = repo,
        )
    }

    @Test
    fun `a 1-1 typing START forwards the peer state to the sink`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeTyping(typing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isTrue()
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, typing = true, HANDLER_NOW),
        )
    }

    @Test
    fun `a 1-1 typing STOP forwards the stop to the sink`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)

        harness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeTyping(typing = true),
            3,
            HANDLER_NOW,
        )
        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeTyping(typing = false),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isFalse()
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, typing = true, HANDLER_NOW),
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, typing = false, HANDLER_NOW),
        )
    }

    @Test
    fun `a 1-1 typing packet with no conversation forwards nothing`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val sink = RecordingSink()
        val harness = oneToOneHarness(manager, sink, conversationId = null)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeTyping(typing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.typingConversationIds.value).isEmpty()
        assertThat(sink.forwarded).isEmpty()
    }

    @Test
    fun `a group typing START forwards the peer state with the sender`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val sink = RecordingSink()
        val harness = E2eHandshakeHandlerHarness(typingManager = manager, typingSyncSink = sink)
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeGroupTyping(groupIdHex, typing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isTrue()
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, typing = true, HANDLER_NOW),
        )
    }

    @Test
    fun `a group typing STOP forwards the stop to the sink`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val sink = RecordingSink()
        val harness = E2eHandshakeHandlerHarness(typingManager = manager, typingSyncSink = sink)
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        harness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeGroupTyping(groupIdHex, typing = true),
            3,
            HANDLER_NOW,
        )
        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeGroupTyping(groupIdHex, typing = false),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isFalse()
        assertThat(sink.forwarded).containsExactly(
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, typing = true, HANDLER_NOW),
            Forwarded(HANDLER_CONV_ID, HANDLER_BOB, typing = false, HANDLER_NOW),
        )
    }

    @Test
    fun `a group typing packet for an unknown group forwards nothing`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val sink = RecordingSink()
        val harness = E2eHandshakeHandlerHarness(typingManager = manager, typingSyncSink = sink)
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns null

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeGroupTyping(groupIdHex, typing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.typingConversationIds.value).isEmpty()
        assertThat(sink.forwarded).isEmpty()
    }

    @Test
    fun `a throwing sink never throws into the receive path`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val sink = RecordingSink().apply { throwOnForward = true }
        val harness = oneToOneHarness(manager, sink, HANDLER_CONV_ID)

        // No assertion on the forward itself: the test fails if this throws.
        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeTyping(typing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        // The hub's own display still landed before the failed forward.
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isTrue()
    }

    @Test
    fun `a typing packet without a sink still displays on the hub`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val noSinkHarness = E2eHandshakeHandlerHarness(
            typingManager = manager,
            conversationRepo = mockk<ConversationRepository>().also {
                coEvery { it.findOneToOneConversationId(HANDLER_BOB) } returns HANDLER_CONV_ID
            },
        )

        val handled = noSinkHarness.handler.handleDataSms(
            HANDLER_BOB,
            E2eHandshake.encodeTyping(typing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isTrue()
    }
}
