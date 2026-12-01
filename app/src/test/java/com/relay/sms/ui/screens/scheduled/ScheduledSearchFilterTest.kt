/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.scheduled

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.PhoneAddress
import com.relay.sms.domain.model.ScheduledMessage
import org.junit.jupiter.api.Test

/**
 * Round 72 — the Scheduled top search pill filters both sections by
 * message body, recipient name or number.
 */
class ScheduledSearchFilterTest {

    private fun schedule(
        body: String = "Happy birthday!",
        phone: String = "+15551234567",
    ) = ScheduledMessage(
        id = 1L,
        conversationId = 7L,
        addresses = listOf(PhoneAddress.of(phone)),
        body = body,
        scheduledAt = 1700000000000,
        subId = null,
        state = ScheduledMessage.State.PENDING,
        createdAt = 1699999999999,
    )

    private fun recipient(label: String) = ScheduledRecipient(
        label = label,
        isUnknownContact = false,
        photoUri = null,
    )

    @Test
    fun `blank query matches everything`() {
        assertThat(scheduledQueryMatches(schedule(), emptyList(), "")).isTrue()
        assertThat(scheduledQueryMatches(schedule(), emptyList(), "   ")).isTrue()
    }

    @Test
    fun `message body matches case-insensitively`() {
        assertThat(scheduledQueryMatches(schedule(), emptyList(), "birthday")).isTrue()
        assertThat(scheduledQueryMatches(schedule(), emptyList(), "BIRTHDAY")).isTrue()
        assertThat(scheduledQueryMatches(schedule(), emptyList(), "happy")).isTrue()
        assertThat(scheduledQueryMatches(schedule(), emptyList(), "goodbye")).isFalse()
    }

    @Test
    fun `recipient name matches`() {
        val recipients = listOf(recipient("Alice"))
        assertThat(scheduledQueryMatches(schedule(), recipients, "alice")).isTrue()
        assertThat(scheduledQueryMatches(schedule(), recipients, "ALI")).isTrue()
        assertThat(scheduledQueryMatches(schedule(), recipients, "bob")).isFalse()
    }

    @Test
    fun `recipient number matches raw and normalized forms`() {
        assertThat(scheduledQueryMatches(schedule(), emptyList(), "+15551234567")).isTrue()
        assertThat(scheduledQueryMatches(schedule(), emptyList(), "5551234567")).isTrue()
        assertThat(scheduledQueryMatches(schedule(), emptyList(), "999")).isFalse()
    }
}
