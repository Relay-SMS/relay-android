/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.e2e.TypingIndicatorPolicy.TypingAction
import com.relay.sms.e2e.TypingIndicatorPolicy.TypingTransport
import org.junit.jupiter.api.Test

/**
 * Round 62 — typing indicators: the pure send/expiry policy.
 * On SMS the start is delayed 1.8 s (a quick reply costs no
 * typing packet), the heartbeat is 10 s and the receiver
 * expiry 20 s; on a direct channel the start is immediate,
 * the heartbeat 5 s and the expiry 10 s. Pure JVM — no
 * Android APIs, no telephony.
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
    fun `sms timing delays the start and slows the heartbeat and expiry`() {
        val timing = TypingIndicatorPolicy.timingFor(TypingTransport.SMS)
        assertThat(timing.startDelayMs).isEqualTo(1_800L)
        assertThat(timing.heartbeatMs).isEqualTo(10_000L)
        assertThat(timing.expiryMs).isEqualTo(20_000L)
    }

    @Test
    fun `direct timing starts immediately on the original cadence`() {
        val timing = TypingIndicatorPolicy.timingFor(TypingTransport.DIRECT)
        assertThat(timing.startDelayMs).isEqualTo(0L)
        assertThat(timing.heartbeatMs).isEqualTo(5_000L)
        assertThat(timing.expiryMs).isEqualTo(10_000L)
    }

    @Test
    fun `the defaults are the sms timing typing rides today`() {
        assertThat(TypingIndicatorPolicy.HEARTBEAT_MS)
            .isEqualTo(TypingIndicatorPolicy.SMS_HEARTBEAT_MS)
        assertThat(TypingIndicatorPolicy.EXPIRY_MS)
            .isEqualTo(TypingIndicatorPolicy.SMS_EXPIRY_MS)
    }

    @Test
    fun `sms start is not due inside the sustained-typing delay`() {
        val timing = TypingIndicatorPolicy.timingFor(TypingTransport.SMS)
        assertThat(TypingIndicatorPolicy.startDue(pendingSinceMs = 1_000L, nowMs = 2_799L, timing))
            .isFalse()
    }

    @Test
    fun `sms start is due at exactly 1 point 8 seconds sustained`() {
        val timing = TypingIndicatorPolicy.timingFor(TypingTransport.SMS)
        assertThat(TypingIndicatorPolicy.startDue(pendingSinceMs = 1_000L, nowMs = 2_800L, timing))
            .isTrue()
    }

    @Test
    fun `direct start is due on the first keystroke`() {
        val timing = TypingIndicatorPolicy.timingFor(TypingTransport.DIRECT)
        assertThat(TypingIndicatorPolicy.startDue(pendingSinceMs = 1_000L, nowMs = 1_000L, timing))
            .isTrue()
    }

    @Test
    fun `sms heartbeat is not due before 10 seconds`() {
        assertThat(TypingIndicatorPolicy.heartbeatDue(lastSentAtMs = 1_000L, nowMs = 10_999L))
            .isFalse()
    }

    @Test
    fun `sms heartbeat is due at exactly 10 seconds`() {
        assertThat(TypingIndicatorPolicy.heartbeatDue(lastSentAtMs = 1_000L, nowMs = 11_000L))
            .isTrue()
    }

    @Test
    fun `direct heartbeat is due at exactly 5 seconds`() {
        val timing = TypingIndicatorPolicy.timingFor(TypingTransport.DIRECT)
        assertThat(
            TypingIndicatorPolicy.heartbeatDue(
                lastSentAtMs = 1_000L,
                nowMs = 5_999L,
                heartbeatMs = timing.heartbeatMs,
            ),
        ).isFalse()
        assertThat(
            TypingIndicatorPolicy.heartbeatDue(
                lastSentAtMs = 1_000L,
                nowMs = 6_000L,
                heartbeatMs = timing.heartbeatMs,
            ),
        ).isTrue()
    }

    @Test
    fun `sms indicator is alive just before 20 seconds`() {
        assertThat(TypingIndicatorPolicy.isTypingExpired(lastSeenMs = 1_000L, nowMs = 20_999L))
            .isFalse()
    }

    @Test
    fun `sms indicator expires after 20 seconds`() {
        assertThat(TypingIndicatorPolicy.isTypingExpired(lastSeenMs = 1_000L, nowMs = 21_001L))
            .isTrue()
    }

    @Test
    fun `direct indicator expires after 10 seconds`() {
        val timing = TypingIndicatorPolicy.timingFor(TypingTransport.DIRECT)
        assertThat(
            TypingIndicatorPolicy.isTypingExpired(
                lastSeenMs = 1_000L,
                nowMs = 10_999L,
                expiryMs = timing.expiryMs,
            ),
        ).isFalse()
        assertThat(
            TypingIndicatorPolicy.isTypingExpired(
                lastSeenMs = 1_000L,
                nowMs = 11_001L,
                expiryMs = timing.expiryMs,
            ),
        ).isTrue()
    }

    @Test
    fun `each heartbeat interval is half its expiry so a live typist always refreshes first`() {
        for (transport in TypingTransport.entries) {
            val timing = TypingIndicatorPolicy.timingFor(transport)
            assertThat(timing.heartbeatMs * 2).isEqualTo(timing.expiryMs)
        }
    }
}
