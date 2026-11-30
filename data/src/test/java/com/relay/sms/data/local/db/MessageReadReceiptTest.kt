/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.MessageStateRow
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.data.local.db.mapper.toDomain
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.model.MessageStatus
import com.relay.sms.domain.model.MessageType
import org.junit.jupiter.api.Test

/**
 * Round 68 — read receipts (Relay-to-Relay, 1:1): the
 * `read_at` column on `messages` — the peer's first-read
 * timestamp for an outgoing message — and the mapper
 * threading it to the domain [com.relay.sms.domain.model
 * .Message], where the bubble renders "Read 2:34 PM" from it.
 *
 * The stamp query itself ([com.relay.sms.data.local.db.dao
 * .MessageDao.markOutgoingReadUpTo]) is a Room `@Query` — its
 * SQL is validated by Room's annotation processor in CI, not
 * by these JVM tests — so this suite covers the default and
 * the mapping, and the handler suite covers the call.
 *
 * Every test ends with a void assertion — JUnit silently skips a `@Test` whose
 * body returns a value.
 */
class MessageReadReceiptTest {

    private fun message(readAt: Long? = null) = MessageEntity(
        conversationId = 1L,
        telephonyUri = null,
        address = "+33612345678",
        body = "salut",
        type = MessageType.SMS,
        direction = MessageDirection.OUTGOING,
        date = 1_700_000_000_000L,
        dateSent = null,
        status = MessageStatus.DELIVERED,
        readAt = readAt,
    )

    @Test
    fun `new message rows default to never read`() {
        val entity = message()

        assertThat(entity.readAt).isNull()
    }

    @Test
    fun `a read timestamp threads through to the domain model`() {
        val domain = message(readAt = 1_700_000_100_000L).toDomain()

        assertThat(domain.readAt).isEqualTo(1_700_000_100_000L)
    }

    @Test
    fun `an unread message keeps a null read timestamp in the domain model`() {
        val domain = message().toDomain()

        assertThat(domain.readAt).isNull()
    }

    // Round 69 — the states watch projects the same column, so a
    // receipt landing reaches `message_updated` as `read_at`.

    @Test
    fun `a states row threads read_at through to the domain state`() {
        val row = MessageStateRow(
            id = 789L,
            conversationId = 1L,
            status = MessageStatus.DELIVERED,
            reactionEmoji = null,
            reactionByAddress = null,
            reactionIsOwn = false,
            read = true,
            starred = false,
            readAt = 1_700_000_100_000L,
        )

        assertThat(row.toDomain().readAt).isEqualTo(1_700_000_100_000L)
    }

    @Test
    fun `a states row without read_at maps to a never-read domain state`() {
        val row = MessageStateRow(
            id = 789L,
            conversationId = 1L,
            status = MessageStatus.DELIVERED,
            reactionEmoji = null,
            reactionByAddress = null,
            reactionIsOwn = false,
            read = true,
            starred = false,
        )

        assertThat(row.toDomain().readAt).isNull()
    }
}
