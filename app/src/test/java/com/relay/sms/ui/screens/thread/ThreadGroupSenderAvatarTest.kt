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
 * Round 73 — the group sender avatar shows only on the LAST bubble
 * of a consecutive run from the same sender (Kristin, testing the
 * round-72 APK: 4 consecutive "AR" bubbles each carried the avatar,
 * overlapping the text). [isLastOfGroupSenderRun] keys on the
 * SENDER (canonical address), not the direction: before round 73 the
 * timestamp rule ([isLastOfSenderRun]) was direction-only, so two
 * different people texting in turn would share one timestamp run while
 * each needs their own avatar on their last bubble. Round 73 aligned
 * the timestamp rule with this one, so the two now agree on incoming
 * group runs. A time gap or a day
 * boundary does NOT split the avatar run — the avatar marks the
 * run's last bubble, and a gap alone never inserts another
 * sender's bubble in between.
 */
class ThreadGroupSenderAvatarTest {

    private fun msg(
        id: Long,
        date: Long,
        outgoing: Boolean,
        address: String = if (outgoing) "me" else "+15551234567",
        encrypted: Boolean = false,
        type: Message.Type = Message.Type.SMS,
    ) = Message(
        id = id,
        conversationId = 1L,
        address = address,
        body = "msg $id",
        type = type,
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
        encrypted = encrypted,
    )

    @Test
    fun `four consecutive bubbles from one sender avatar only the last`() {
        // Kristin's round-72 screenshot: 4 consecutive "AR" bubbles,
        // each with the avatar. Only the last keeps it.
        val m1 = msg(1, date = 1_000L, outgoing = false)
        val m2 = msg(2, date = 2_000L, outgoing = false)
        val m3 = msg(3, date = 3_000L, outgoing = false)
        val m4 = msg(4, date = 4_000L, outgoing = false)
        assertThat(isLastOfGroupSenderRun(m1, m2)).isFalse()
        assertThat(isLastOfGroupSenderRun(m2, m3)).isFalse()
        assertThat(isLastOfGroupSenderRun(m3, m4)).isFalse()
        assertThat(isLastOfGroupSenderRun(m4, null)).isTrue()
    }

    @Test
    fun `sender change ends the run`() {
        // Two people texting in turn: each message is the last of
        // its own sender's run, so each keeps its avatar — unlike
        // the direction-only timestamp rule, which would merge them.
        val alice = msg(1, date = 1_000L, outgoing = false, address = "+15551111111")
        val bob = msg(2, date = 2_000L, outgoing = false, address = "+15552222222")
        val aliceAgain = msg(3, date = 3_000L, outgoing = false, address = "+15551111111")
        assertThat(isLastOfGroupSenderRun(alice, bob)).isTrue()
        assertThat(isLastOfGroupSenderRun(bob, aliceAgain)).isTrue()
        assertThat(isLastOfGroupSenderRun(aliceAgain, null)).isTrue()
    }

    @Test
    fun `last message in the thread ends the run`() {
        val only = msg(1, date = 1_000L, outgoing = false)
        assertThat(isLastOfGroupSenderRun(only, null)).isTrue()
    }

    @Test
    fun `own reply ends the incoming run`() {
        val theirs = msg(1, date = 1_000L, outgoing = false)
        val mine = msg(2, date = 2_000L, outgoing = true)
        assertThat(isLastOfGroupSenderRun(theirs, mine)).isTrue()
    }

    @Test
    fun `own reply carrying the sender as its address still ends the run`() {
        // An imported outgoing group MMS stores the first TO
        // recipient as its address: when that recipient is the
        // sender above, the address alone reads as one run and
        // her last bubble lost its avatar (Kristin's group
        // screenshots). Direction breaks the run regardless.
        val theirs = msg(1, date = 1_000L, outgoing = false, address = "+15551234567")
        val mine = msg(2, date = 2_000L, outgoing = true, address = "5551234567")
        assertThat(isLastOfGroupSenderRun(theirs, mine)).isTrue()
    }

    @Test
    fun `same sender in plus-one and no-plus-one form is one run`() {
        val m1 = msg(1, date = 1_000L, outgoing = false, address = "+15551234567")
        val m2 = msg(2, date = 2_000L, outgoing = false, address = "5551234567")
        assertThat(isLastOfGroupSenderRun(m1, m2)).isFalse()
    }

    @Test
    fun `time gap alone does not end the run`() {
        // No other sender in between: the earlier bubble is still
        // mid-run even hours later, so it carries no avatar.
        val m1 = msg(1, date = 1_000L, outgoing = false)
        val m2 = msg(2, date = 10_000_000L, outgoing = false)
        assertThat(isLastOfGroupSenderRun(m1, m2)).isFalse()
    }
}
