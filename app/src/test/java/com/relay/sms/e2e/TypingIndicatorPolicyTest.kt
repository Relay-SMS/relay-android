/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.e2e.TypingIndicatorPolicy.TypingAction
import org.junit.jupiter.api.Test

/**
 * Round 62 — typing indicators: the pure send/expiry policy
 * (start once, heartbeat while typing, stop on pause/send;
 * expire after 10 s without a heartbeat). Pure JVM — no Android
 * APIs, no telephony.
 */
class TypingIndicatorPolicyTest {

    @Test
    fun `first keystroke after silence starts`() {
        assertThat(TypingIndicatorPolicy.typingAction(currentlyTyping = false, draftEmpty = false))
            .isEqualTo(TypingAction.START)
    }

    @Test
    fun `further keystrokes while typing send nothing`() {
        assertThat(TypingIndicatorPolicy.typingAction(currentlyTyping = true, draftEmpty = false))
            .isEqualTo(TypingAction.NONE)
    }

    @Test
    fun `emptying the draft while typing stops`() {
        assertThat(TypingIndicatorPolicy.typingAction(currentlyTyping = true, draftEmpty = true))
            .isEqualTo(TypingAction.STOP)
    }

    @Test
    fun `emptying an already-empty draft sends nothing`() {
        assertThat(TypingIndicatorPolicy.typingAction(currentlyTyping = false, draftEmpty = true))
            .isEqualTo(TypingAction.NONE)
    }

    @Test
    fun `heartbeat is not due before 5 seconds`() {
        assertThat(TypingIndicatorPolicy.heartbeatDue(lastSentAtMs = 1_000L, nowMs = 5_999L))
            .isFalse()
    }

    @Test
    fun `heartbeat is due at exactly 5 seconds`() {
        assertThat(TypingIndicatorPolicy.heartbeatDue(lastSentAtMs = 1_000L, nowMs = 6_000L))
            .isTrue()
    }

    @Test
    fun `heartbeat is due after 5 seconds`() {
        assertThat(TypingIndicatorPolicy.heartbeatDue(lastSentAtMs = 1_000L, nowMs = 9_000L))
            .isTrue()
    }

    @Test
    fun `indicator is alive just before 10 seconds`() {
        assertThat(TypingIndicatorPolicy.isTypingExpired(lastSeenMs = 1_000L, nowMs = 10_999L))
            .isFalse()
    }

    @Test
    fun `indicator expires after 10 seconds`() {
        assertThat(TypingIndicatorPolicy.isTypingExpired(lastSeenMs = 1_000L, nowMs = 11_001L))
            .isTrue()
    }

    @Test
    fun `the heartbeat interval is half the expiry so a live typist always refreshes first`() {
        assertThat(TypingIndicatorPolicy.HEARTBEAT_MS * 2)
            .isEqualTo(TypingIndicatorPolicy.EXPIRY_MS)
    }
}
