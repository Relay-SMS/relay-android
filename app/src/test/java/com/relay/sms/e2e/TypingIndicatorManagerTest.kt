/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 62 — typing indicators (receive side): START adds the
 * conversation, STOP removes it, and a lost STOP expires after
 * 10 s. Round 72 — receiving is never gated on the toggle: the
 * toggle controls whether this phone SENDS typing, not whether
 * it shows the peer's. Virtual time ([runTest]): the expiry job
 * runs on the test scope, so [advanceTimeBy] drives it exactly.
 */
class TypingIndicatorManagerTest {

    private val conversationId = 7L

    @Test
    fun `START adds the conversation and STOP removes it`() = runTest {
        val manager = TypingIndicatorManager(this)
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
        val manager = TypingIndicatorManager(this)
        manager.onTypingReceived(conversationId, typing = false, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isFalse()
    }

    @Test
    fun `a lost STOP expires the indicator after 20 seconds`() = runTest {
        val manager = TypingIndicatorManager(this)
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()

        // A live typist heartbeats every 10 s on SMS — just
        // before the 20 s expiry, still typing.
        advanceTimeBy(19_999L)
        runCurrent()
        assertThat(manager.isTyping(conversationId)).isTrue()

        advanceTimeBy(1L)
        runCurrent()
        assertThat(manager.isTyping(conversationId)).isFalse()
    }

    @Test
    fun `a heartbeat re-arms the expiry`() = runTest {
        val manager = TypingIndicatorManager(this)
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        advanceTimeBy(10_000L)
        // The 10 s SMS heartbeat lands: the indicator must
        // survive another full 20 s from here, not die at
        // the first job.
        manager.onTypingReceived(conversationId, typing = true, nowMs = 11_000L)
        advanceTimeBy(19_999L)
        runCurrent()
        assertThat(manager.isTyping(conversationId)).isTrue()
        advanceTimeBy(1L)
        runCurrent()
        assertThat(manager.isTyping(conversationId)).isFalse()
    }

    // Round 72 — sending-only gating: incoming typing lands
    // whether or not this phone's own toggle is on (the manager
    // no longer reads settings at all). The send side is what
    // the toggle closes — see the thread ViewModel's gate.
    @Test
    fun `incoming typing is recorded regardless of the toggle`() = runTest {
        val manager = TypingIndicatorManager(this)
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()
        assertThat(manager.typingConversationIds.value).containsExactly(conversationId)
    }

    @Test
    fun `two conversations are tracked independently`() = runTest {
        val manager = TypingIndicatorManager(this)
        val otherId = 8L
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        manager.onTypingReceived(otherId, typing = true, nowMs = 1_000L)
        manager.onTypingReceived(conversationId, typing = false, nowMs = 2_000L)
        assertThat(manager.isTyping(conversationId)).isFalse()
        assertThat(manager.isTyping(otherId)).isTrue()
    }

    @Test
    fun `an arriving message clears typing with no STOP`() = runTest {
        val manager = TypingIndicatorManager(this)
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()
        manager.onMessageReceived(conversationId, "+15551234567")
        assertThat(manager.isTyping(conversationId)).isFalse()
        // Group: only that sender clears.
        manager.onGroupTypingReceived(
            conversationId,
            "+15551234567",
            typing = true,
            nowMs = 2_000L,
        )
        manager.onGroupTypingReceived(
            conversationId,
            "+15557654321",
            typing = true,
            nowMs = 2_000L,
        )
        manager.onMessageReceived(conversationId, "+15551234567")
        assertThat(manager.typingSendersFor(conversationId))
            .containsExactly("5557654321")
    }

    // ──────────────────── groups (round 65) ────────────────────

    @Test
    fun `a group START names the sender and a STOP removes only that sender`() = runTest {
        val manager = TypingIndicatorManager(this)
        val alice = "+15551234567"
        assertThat(manager.typingSendersFor(conversationId)).isEmpty()

        manager.onGroupTypingReceived(conversationId, alice, typing = true, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()
        assertThat(manager.typingSendersFor(conversationId)).containsExactly("5551234567")
        assertThat(manager.typingSenders.value[conversationId])
            .containsExactly("5551234567")

        manager.onGroupTypingReceived(conversationId, alice, typing = false, nowMs = 2_000L)
        assertThat(manager.isTyping(conversationId)).isFalse()
        assertThat(manager.typingSendersFor(conversationId)).isEmpty()
    }

    @Test
    fun `two senders in one group are tracked independently`() = runTest {
        val manager = TypingIndicatorManager(this)
        val alice = "+15551234567"
        val bob = "+15557654321"
        manager.onGroupTypingReceived(conversationId, alice, typing = true, nowMs = 1_000L)
        manager.onGroupTypingReceived(conversationId, bob, typing = true, nowMs = 1_000L)
        assertThat(manager.typingSendersFor(conversationId))
            .containsExactly("5551234567", "5557654321")

        // Alice stops — Bob keeps typing, and the conversation stays typing.
        manager.onGroupTypingReceived(conversationId, alice, typing = false, nowMs = 2_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()
        assertThat(manager.typingSendersFor(conversationId)).containsExactly("5557654321")

        manager.onGroupTypingReceived(conversationId, bob, typing = false, nowMs = 3_000L)
        assertThat(manager.isTyping(conversationId)).isFalse()
        assertThat(manager.typingSendersFor(conversationId)).isEmpty()
    }

    @Test
    fun `each group sender expires on their own clock`() = runTest {
        val manager = TypingIndicatorManager(this)
        val alice = "+15551234567"
        val bob = "+15557654321"
        manager.onGroupTypingReceived(conversationId, alice, typing = true, nowMs = 1_000L)
        advanceTimeBy(10_000L)
        manager.onGroupTypingReceived(conversationId, bob, typing = true, nowMs = 11_000L)

        // Alice's 20 s are up; Bob (10 s in) keeps the conversation typing.
        advanceTimeBy(10_000L)
        runCurrent()
        assertThat(manager.typingSendersFor(conversationId)).containsExactly("5557654321")
        assertThat(manager.isTyping(conversationId)).isTrue()

        // Bob's 20 s are up too.
        advanceTimeBy(10_000L)
        runCurrent()
        assertThat(manager.typingSendersFor(conversationId)).isEmpty()
        assertThat(manager.isTyping(conversationId)).isFalse()
    }

    @Test
    fun `the 1-1 slot and the group senders never mix`() = runTest {
        val manager = TypingIndicatorManager(this)
        val alice = "+15551234567"
        manager.onTypingReceived(conversationId, typing = true, nowMs = 1_000L)
        // The 1:1 sender is not a group sender: the conversation
        // types, but the senders map stays empty.
        assertThat(manager.isTyping(conversationId)).isTrue()
        assertThat(manager.typingSendersFor(conversationId)).isEmpty()
        assertThat(manager.typingSenders.value).doesNotContainKey(conversationId)

        manager.onGroupTypingReceived(conversationId, alice, typing = true, nowMs = 1_000L)
        assertThat(manager.typingSendersFor(conversationId)).containsExactly("5551234567")

        // The group STOP leaves the 1:1 indicator alone.
        manager.onGroupTypingReceived(conversationId, alice, typing = false, nowMs = 2_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()
        assertThat(manager.typingSendersFor(conversationId)).isEmpty()

        // And the 1:1 STOP leaves a group sender alone.
        manager.onGroupTypingReceived(conversationId, alice, typing = true, nowMs = 3_000L)
        manager.onTypingReceived(conversationId, typing = false, nowMs = 4_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()
        assertThat(manager.typingSendersFor(conversationId)).containsExactly("5551234567")
    }

    // Round 72 — sending-only gating, groups too: an incoming
    // group START names its sender whether or not this phone's
    // own toggle is on.
    @Test
    fun `incoming group typing is recorded regardless of the toggle`() = runTest {
        val manager = TypingIndicatorManager(this)
        manager.onGroupTypingReceived(conversationId, "+15551234567", typing = true, nowMs = 1_000L)
        assertThat(manager.isTyping(conversationId)).isTrue()
        assertThat(manager.typingSendersFor(conversationId)).containsExactly("5551234567")
    }

    @Test
    fun `the same number in plus-1 and no-plus-1 form is one group sender`() = runTest {
        val manager = TypingIndicatorManager(this)
        manager.onGroupTypingReceived(conversationId, "+15551234567", typing = true, nowMs = 1_000L)
        // A START from the no-+1 form is the same sender, not a second one.
        manager.onGroupTypingReceived(conversationId, "5551234567", typing = true, nowMs = 2_000L)
        assertThat(manager.typingSendersFor(conversationId)).containsExactly("5551234567")
        // And a STOP from either form clears that one sender.
        manager.onGroupTypingReceived(conversationId, "5551234567", typing = false, nowMs = 3_000L)
        assertThat(manager.isTyping(conversationId)).isFalse()
    }
}
