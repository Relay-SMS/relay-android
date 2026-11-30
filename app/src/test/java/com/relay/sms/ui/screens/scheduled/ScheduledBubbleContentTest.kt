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
import java.util.Calendar
import java.util.Locale

/**
 * Round 71 item 22 — the thread-like row's pure decisions: what the
 * bubble shows, and how the pending list groups under its day
 * headers. The rendering itself (avatar, bubble, pill underneath)
 * is covered by the instrumented [ScheduledMessagesContentTest];
 * these tests pin the logic the rendering reads.
 */
class ScheduledBubbleContentTest {

    private fun schedule(id: Long, scheduledAt: Long) = ScheduledMessage(
        id = id,
        conversationId = 7L,
        addresses = listOf(PhoneAddress.of("+33612345678")),
        body = "later $id",
        scheduledAt = scheduledAt,
        subId = null,
        state = ScheduledMessage.State.PENDING,
        createdAt = 1699999999999,
        clientMessageId = null,
    )

    private fun at(dayOffset: Int, hour: Int): Long =
        Calendar.getInstance(Locale.US).apply {
            add(Calendar.DATE, dayOffset)
            set(Calendar.HOUR_OF_DAY, hour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

    @Test fun `a text body renders as text`() {
        assertThat(scheduledBubbleContent("hello", false))
            .isEqualTo(ScheduledBubbleContent.Text("hello"))
    }

    @Test fun `a text body wins over attachments`() {
        assertThat(scheduledBubbleContent("with photo", true))
            .isEqualTo(ScheduledBubbleContent.Text("with photo"))
    }

    @Test fun `a blank body with attachments renders the attachment placeholder`() {
        assertThat(scheduledBubbleContent("", true))
            .isEqualTo(ScheduledBubbleContent.AttachmentOnly)
    }

    @Test fun `a blank body without attachments renders empty text, never a placeholder`() {
        assertThat(scheduledBubbleContent("", false))
            .isEqualTo(ScheduledBubbleContent.Text(""))
    }

    @Test fun `same-day rows group together, earliest day first`() {
        val grouped = groupScheduledByDay(
            listOf(
                schedule(1L, at(1, 9)),
                schedule(2L, at(0, 10)),
                schedule(3L, at(0, 18)),
                schedule(4L, at(1, 20)),
            ),
            Locale.US,
        )

        assertThat(grouped.map { it.second.map { msg -> msg.id } }).containsExactly(
            listOf(2L, 3L),
            listOf(1L, 4L),
        ).inOrder()
    }

    @Test fun `day groups keep the scheduled order inside each day`() {
        val grouped = groupScheduledByDay(
            listOf(schedule(1L, at(0, 18)), schedule(2L, at(0, 10))),
            Locale.US,
        )

        assertThat(grouped).hasSize(1)
        assertThat(grouped[0].second.map { it.id }).containsExactly(1L, 2L).inOrder()
    }
}
