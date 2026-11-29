/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.settings.AppSettings
import com.relay.sms.domain.settings.AppSettingsSource
import com.relay.sms.domain.settings.EncryptionSettings
import io.mockk.coEvery
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 65 — group typing indicators at the handler: a group
 * typing packet resolves its group conversation from the
 * packet's group id and hands the state to the typing store,
 * keyed by the sender (the data-SMS origin address), so the
 * thread can name WHO is typing. The handler itself stays
 * best-effort: an unknown group is dropped silently, and a
 * null typing manager (a hand-constructed handler without one)
 * drops the packet the same way — no message, no notification,
 * no notice. The toggle gate lives in the store, not here.
 */
class E2eHandshakeHandlerGroupTypingTest {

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

    private val groupIdHex = "0123456789abcdef0123456789abcdef"

    private fun groupTypingPacket(typing: Boolean): ByteArray =
        E2eHandshake.encodeGroupTyping(groupIdHex, typing)

    @Test
    fun `a group typing START marks the group conversation typing with that sender`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val harness = E2eHandshakeHandlerHarness(typingManager = manager)
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupTypingPacket(typing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isTrue()
        // The sender key is the canonical address: the +33 number
        // keeps its + (only a NANP +1 is stripped).
        assertThat(manager.typingSendersFor(HANDLER_CONV_ID)).containsExactly("+33612345678")
    }

    @Test
    fun `a group typing STOP clears that sender`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val harness = E2eHandshakeHandlerHarness(typingManager = manager)
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        harness.handler.handleDataSms(HANDLER_BOB, groupTypingPacket(typing = true), 3, HANDLER_NOW)
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isTrue()

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupTypingPacket(typing = false),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isFalse()
        assertThat(manager.typingSendersFor(HANDLER_CONV_ID)).isEmpty()
    }

    @Test
    fun `two senders typing in the same group are both recorded`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val harness = E2eHandshakeHandlerHarness(typingManager = manager)
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID
        val carol = "+33698765432"

        harness.handler.handleDataSms(HANDLER_BOB, groupTypingPacket(typing = true), 3, HANDLER_NOW)
        harness.handler.handleDataSms(carol, groupTypingPacket(typing = true), 3, HANDLER_NOW)

        assertThat(manager.typingSendersFor(HANDLER_CONV_ID))
            .containsExactly("+33612345678", "+33698765432")
    }

    @Test
    fun `a group typing packet for an unknown group is dropped silently`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val harness = E2eHandshakeHandlerHarness(typingManager = manager)
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns null

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupTypingPacket(typing = true),
            3,
            HANDLER_NOW,
        )

        // Handled (a well-formed packet), but no conversation
        // matched, so nothing is recorded — and no message, no
        // notification, no notice is produced.
        assertThat(handled).isTrue()
        assertThat(manager.typingConversationIds.value).isEmpty()
    }

    @Test
    fun `a group typing packet with the toggle off is dropped`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = false), this)
        val harness = E2eHandshakeHandlerHarness(typingManager = manager)
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupTypingPacket(typing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        assertThat(manager.isTyping(HANDLER_CONV_ID)).isFalse()
    }

    @Test
    fun `a group typing packet without a typing manager is dropped`() = runTest {
        // The harness default: no typing manager (the existing
        // suites construct the handler this way).
        val harness = E2eHandshakeHandlerHarness()
        coEvery { harness.groupSessions.conversationIdForGroup(groupIdHex, null) } returns HANDLER_CONV_ID

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            groupTypingPacket(typing = true),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
    }
}
