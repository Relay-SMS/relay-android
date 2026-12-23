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
import com.relay.sms.domain.scheduler.RecurrenceCadence
import com.relay.sms.domain.scheduler.RecurrenceRule
import org.junit.jupiter.api.Test

/** Kristin 2026-12-23 — All | One-Time | Recurring filter. */
class ScheduledFilterTest {

    private fun schedule(recurring: Boolean) = ScheduledMessage(
        id = 1L,
        conversationId = 7L,
        addresses = listOf(PhoneAddress.of("+15551234567")),
        body = "Water the plants",
        scheduledAt = 1700000000000,
        subId = null,
        state = ScheduledMessage.State.PENDING,
        createdAt = 1699999999999,
        recurrence = if (recurring) {
            RecurrenceRule(cadence = RecurrenceCadence.WEEKLY)
        } else {
            null
        },
    )

    @Test
    fun `all matches one-time and recurring`() {
        assertThat(scheduledFilterMatches(schedule(false), ScheduledFilter.ALL)).isTrue()
        assertThat(scheduledFilterMatches(schedule(true), ScheduledFilter.ALL)).isTrue()
    }

    @Test
    fun `one-time matches only schedules without recurrence`() {
        assertThat(scheduledFilterMatches(schedule(false), ScheduledFilter.ONE_TIME)).isTrue()
        assertThat(scheduledFilterMatches(schedule(true), ScheduledFilter.ONE_TIME)).isFalse()
    }

    @Test
    fun `recurring matches only schedules with recurrence`() {
        assertThat(scheduledFilterMatches(schedule(true), ScheduledFilter.RECURRING)).isTrue()
        assertThat(scheduledFilterMatches(schedule(false), ScheduledFilter.RECURRING)).isFalse()
    }
}
