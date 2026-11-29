/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.components

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test

/**
 * Round 62 — the "Retry sending" pill ([showsRetryPill]): it shows on
 * a failed OUTGOING message (SMS or MMS — the pill is the visible
 * retry affordance on both), and never on a sent, pending or incoming
 * one. The pill itself is Compose and renders on device; the rule
 * deciding when it appears is pinned here.
 */
class RetryPillTest {

    private fun message(
        type: Message.Type = Message.Type.SMS,
        status: Message.Status,
        direction: Message.Direction = Message.Direction.OUTGOING,
    ) = Message(
        id = 1L,
        conversationId = 1L,
        address = "+33600000000",
        body = "hello",
        type = type,
        direction = direction,
        date = 0L,
        dateSent = null,
        read = true,
        starred = false,
        status = status,
        errorCode = null,
        attachmentsCount = 0,
        subId = null,
        scheduledAt = null,
    )

    @Test
    fun `failed outgoing SMS shows the retry pill`() {
        assertThat(message(status = Message.Status.FAILED).showsRetryPill()).isTrue()
    }

    @Test
    fun `failed outgoing MMS shows the retry pill`() {
        assertThat(
            message(type = Message.Type.MMS, status = Message.Status.FAILED).showsRetryPill(),
        ).isTrue()
    }

    @Test
    fun `sent message hides the retry pill`() {
        assertThat(message(status = Message.Status.SENT).showsRetryPill()).isFalse()
    }

    @Test
    fun `pending message hides the retry pill`() {
        assertThat(message(status = Message.Status.PENDING).showsRetryPill()).isFalse()
    }

    @Test
    fun `failed incoming message hides the retry pill`() {
        assertThat(
            message(
                status = Message.Status.FAILED,
                direction = Message.Direction.INCOMING,
            ).showsRetryPill(),
        ).isFalse()
    }
}
