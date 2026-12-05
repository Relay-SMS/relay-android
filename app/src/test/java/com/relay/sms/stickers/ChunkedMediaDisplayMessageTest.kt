/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.stickers

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.model.Message
import org.junit.jupiter.api.Test

/**
 * Reacting to a chunked HD video looked like nothing happened:
 * the reaction is stored on the leader chunk (the menu target),
 * but the completed bubble displayed the last chunk's reaction.
 */
class ChunkedMediaDisplayMessageTest {

    private fun message(
        id: Long,
        body: String = "",
        date: Long = id,
        reactionEmoji: String? = null,
        reactionByAddress: String? = null,
        reactionIsOwn: Boolean = false,
    ) = Message(
        id = id,
        conversationId = 1L,
        address = "+15551234567",
        body = body,
        type = Message.Type.MMS,
        direction = Message.Direction.INCOMING,
        date = date,
        dateSent = null,
        read = true,
        starred = false,
        status = Message.Status.DELIVERED,
        errorCode = null,
        attachmentsCount = 1,
        subId = null,
        scheduledAt = null,
        reactionEmoji = reactionEmoji,
        reactionByAddress = reactionByAddress,
        reactionIsOwn = reactionIsOwn,
        encrypted = true,
    )

    @Test
    fun `display copy carries leader caption and reaction, last chunk time`() {
        val leader = message(
            id = 10L,
            body = "caption",
            reactionEmoji = "❤️",
            reactionIsOwn = true,
        )
        val last = message(id = 25L, date = 999L)

        val display = chunkedMediaDisplayMessage(leader, last)

        assertThat(display.id).isEqualTo(25L)
        assertThat(display.date).isEqualTo(999L)
        assertThat(display.body).isEqualTo("caption")
        assertThat(display.reactionEmoji).isEqualTo("❤️")
        assertThat(display.reactionIsOwn).isTrue()
    }

    @Test
    fun `display copy carries peer reaction ownership`() {
        val leader = message(
            id = 10L,
            reactionEmoji = "👍",
            reactionByAddress = "+15551234567",
        )
        val last = message(id = 25L, reactionEmoji = "😂", reactionIsOwn = true)

        val display = chunkedMediaDisplayMessage(leader, last)

        assertThat(display.reactionEmoji).isEqualTo("👍")
        assertThat(display.reactionByAddress).isEqualTo("+15551234567")
        assertThat(display.reactionIsOwn).isFalse()
    }
}
