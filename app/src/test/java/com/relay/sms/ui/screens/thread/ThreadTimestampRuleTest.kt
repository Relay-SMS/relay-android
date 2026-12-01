/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.thread

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test

/**
 * Feedback round 4 — the timestamp rule is one timestamp per same-sender run,
 * on its LAST message (replacing the old 1-minute gap rule), and the delivery
 * status is shown independently of the timestamp, on the last outgoing message
 * of a run.
 *
 * Covers: 3-message same-sender burst → time only on the last; sender change →
 * time on the reply; alternating senders → time on each; waits between messages
 * do not split a run; status only on the last outgoing message of a run.
 * Round 73: in a group, a sender change among consecutive incoming messages
 * ends the run (each sender's last bubble gets its time); the same number in
 * +1 / no-+1 form is one sender.
 */
class ThreadTimestampRuleTest {

    private fun msg(
        id: Long,
        date: Long,
        outgoing: Boolean,
        address: String = if (outgoing) "me" else "+33612345678",
    ) = Message(
        id = id,
        conversationId = 1L,
        address = address,
        body = "msg $id",
        type = Message.Type.SMS,
        direction = if (outgoing) Message.Direction.OUTGOING else Message.Direction.INCOMING,
        date = date,
        dateSent = null,
        read = true,
        starred = false,
        status = Message.Status.SENT,
        errorCode = null,
        attachmentsCount = 0,
        subId = null,
        scheduledAt = null,
    )

    @Test
    fun `three-message same-sender burst shows time only on the last`() {
        val m1 = msg(1, date = 1_000L, outgoing = true)
        val m2 = msg(2, date = 21_000L, outgoing = true)
        val m3 = msg(3, date = 41_000L, outgoing = true)
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, m3)).isFalse()
        assertThat(isLastOfSenderRun(m3, null)).isTrue()
    }

    @Test
    fun `texting waiting texting again within a minute is one run`() {
        // Kristin's scenario: text, wait, text, wait, text — all within about a
        // minute, same sender, no reply in between → exactly one timestamp, on
        // the last message. The waits do not split the run.
        val m1 = msg(1, date = 1_000L, outgoing = true)
        val m2 = msg(2, date = 25_000L, outgoing = true)
        val m3 = msg(3, date = 50_000L, outgoing = true)
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, m3)).isFalse()
        assertThat(isLastOfSenderRun(m3, null)).isTrue()
    }

    @Test
    fun `sender change shows time on the reply`() {
        val mine = msg(1, date = 1_000L, outgoing = true)
        val theirs = msg(2, date = 2_000L, outgoing = false)
        val mineAgain = msg(3, date = 3_000L, outgoing = true)
        assertThat(isLastOfSenderRun(mine, theirs)).isTrue()
        assertThat(isLastOfSenderRun(theirs, mineAgain)).isTrue()
        assertThat(isLastOfSenderRun(mineAgain, null)).isTrue()
    }

    @Test
    fun `alternating senders show time on every message`() {
        val messages = listOf(
            msg(1, date = 1_000L, outgoing = true),
            msg(2, date = 2_000L, outgoing = false),
            msg(3, date = 3_000L, outgoing = true),
            msg(4, date = 4_000L, outgoing = false),
        )
        messages.forEachIndexed { index, message ->
            assertThat(isLastOfSenderRun(message, messages.getOrNull(index + 1))).isTrue()
        }
    }

    @Test
    fun `status shows only on the last outgoing message of a run`() {
        val m1 = msg(1, date = 1_000L, outgoing = true)
        val m2 = msg(2, date = 2_000L, outgoing = true)
        val m3 = msg(3, date = 3_000L, outgoing = true)
        val reply = msg(4, date = 4_000L, outgoing = false)
        assertThat(isLastOutgoingOfRun(m1, m2)).isFalse()
        assertThat(isLastOutgoingOfRun(m2, m3)).isFalse()
        assertThat(isLastOutgoingOfRun(m3, reply)).isTrue()
        assertThat(isLastOutgoingOfRun(m3, null)).isTrue()
        // Incoming messages never carry a delivery status.
        assertThat(isLastOutgoingOfRun(reply, null)).isFalse()
        assertThat(isLastOutgoingOfRun(reply, m1)).isFalse()
    }

    @Test
    fun `incoming messages from two people in a group end each others run`() {
        // Round 73 — Kristin: incoming group messages showed no timestamp at
        // all. The old direction-only rule merged consecutive incoming
        // messages from different people into one run, so only the very last
        // bubble got a time. Now the sender change ends the run, like the
        // group avatar rule ([isLastOfGroupSenderRun]).
        val marie = msg(1, date = 1_000L, outgoing = false, address = "+33611111111")
        val paul = msg(2, date = 2_000L, outgoing = false, address = "+33622222222")
        assertThat(isLastOfSenderRun(marie, paul)).isTrue()
        assertThat(isLastOfSenderRun(paul, null)).isTrue()
    }

    @Test
    fun `three back-to-back messages from one person in a group show time only on the last`() {
        // The run rule still holds within one sender: three in a row from the
        // same person → no timestamp or avatar except on the last one.
        val m1 = msg(1, date = 1_000L, outgoing = false, address = "+33611111111")
        val m2 = msg(2, date = 2_000L, outgoing = false, address = "+33611111111")
        val m3 = msg(3, date = 3_000L, outgoing = false, address = "+33611111111")
        val other = msg(4, date = 4_000L, outgoing = false, address = "+33622222222")
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, m3)).isFalse()
        assertThat(isLastOfSenderRun(m3, other)).isTrue()
        assertThat(isLastOfSenderRun(other, null)).isTrue()
    }

    @Test
    fun `same sender in plus-one and no-plus-one form is one run`() {
        val m1 = msg(1, date = 1_000L, outgoing = false, address = "+15551234567")
        val m2 = msg(2, date = 2_000L, outgoing = false, address = "5551234567")
        assertThat(isLastOfSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfSenderRun(m2, null)).isTrue()
    }

    @Test
    fun `group run ends on own reply and on end of thread`() {
        val theirs = msg(1, date = 1_000L, outgoing = false, address = "+33611111111")
        val mine = msg(2, date = 2_000L, outgoing = true)
        assertThat(isLastOfSenderRun(theirs, mine)).isTrue()
        assertThat(isLastOfSenderRun(mine, null)).isTrue()
        val only = msg(3, date = 3_000L, outgoing = false, address = "+33611111111")
        assertThat(isLastOfSenderRun(only, null)).isTrue()
    }
}
