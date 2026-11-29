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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 62 — typing indicators (receive side): START adds the
 * conversation, STOP removes it, a lost STOP expires after 10 s,
 * and the toggle drops incoming packets. Virtual time
 * ([runTest]): the expiry job runs on the test scope, so
 * [advanceTimeBy] drives it exactly.
 */
class TypingIndicatorManagerTest {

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

    private val conversationId = 7L

    @Test
    fun `START adds the conversation and STOP removes it`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        assertThat(manager.isTyping(conversationId)).isFalse()

        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()
        assertThat(manager.typingConversationIds.value).containsExactly(conversationId)

        manager.onTypingReceived(conversationId, typing = false, nowMs = 2_000L)
        assertThat(manager.isTyping(conversationId)).isFalse()
        assertThat(manager.typingConversationIds.value).isEmpty()
    }

    @Test
    fun `a repeated STOP is a no-op and never errors`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        manager.onTypingReceived(conversationId, typing = false, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isFalse()
    }

    @Test
    fun `a lost STOP expires the indicator after 10 seconds`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()

        // A live typist heartbeats every 5 s — just before the
        // expiry, still typing.
        advanceTimeBy(9_999L)
        runCurrent()
        assertThat(manager.isTyping(conversationId)).isTrue()

        advanceTimeBy(1L)
        runCurrent()
        assertThat(manager.isTyping(conversationId)).isFalse()
    }

    @Test
    fun `a heartbeat re-arms the expiry`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        advanceTimeBy(5_000L)
        // The 5 s heartbeat lands: the indicator must survive
        // another full 10 s from here, not die at the first job.
        manager.onTypingReceived(conversationId, typing = true, nowMs = 6_000L)
        advanceTimeBy(9_999L)
        runCurrent()
        assertThat(manager.isTyping(conversationId)).isTrue()
        advanceTimeBy(1L)
        runCurrent()
        assertThat(manager.isTyping(conversationId)).isFalse()
    }

    @Test
    fun `the toggle off drops incoming typing`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = false), this)
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isFalse()
        assertThat(manager.typingConversationIds.value).isEmpty()
    }

    @Test
    fun `two conversations are tracked independently`() = runTest {
        val manager = TypingIndicatorManager(FakeSettings(typingIndicators = true), this)
        val otherId = 8L
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        manager.onTypingReceived(otherId, typing = true, nowMs = 1_000L)
        manager.onTypingReceived(conversationId, typing = false, nowMs = 2_000L)
        assertThat(manager.isTyping(conversationId)).isFalse()
        assertThat(manager.isTyping(otherId)).isTrue()
    }
}
