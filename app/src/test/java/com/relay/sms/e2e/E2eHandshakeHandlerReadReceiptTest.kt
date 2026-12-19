/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.e2e

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.MessageEntity
import com.relay.sms.domain.model.MessageDirection
import com.relay.sms.domain.repository.ConversationRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Round 68 — read receipts (receive side): a 1:1 receipt
 * stamps `read_at` on the sender's outgoing messages dated
 * at or before its "read up to" timestamp — and nothing else
 * happens: no message, no notification, no notice, no
 * error-log entry. The packet is decoded before the handshake
 * dispatch, so the `0x07` type never reaches the handshake
 * decoder's UNKNOWN_TYPE failure.
 *
 * The stamp itself is [com.relay.sms.data.local.db.dao
 * .MessageDao.markOutgoingReadUpTo]'s contract (first read
 * only, outgoing only, `date <=` the receipt) — the DAO is a
 * Room interface, so the handler test verifies the call, not
 * the SQL.
 */
class E2eHandshakeHandlerReadReceiptTest {

    private fun oneToOneHarness(
        conversationId: Long?,
        marked: Int = 2,
    ): E2eHandshakeHandlerHarness {
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns conversationId
        val harness = E2eHandshakeHandlerHarness(conversationRepo = repo)
        coEvery {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        } returns marked
        return harness
    }

    @Test
    fun `a receipt marks the sender's outgoing messages read`() = runTest {
        val harness = oneToOneHarness(HANDLER_CONV_ID)
        val readUpToMs = HANDLER_NOW - 60_000L

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            ReadReceiptPacket.encode(readUpToMs),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 1) {
            harness.messageDao.markOutgoingReadUpTo(HANDLER_CONV_ID, readUpToMs + 999L, HANDLER_NOW)
        }
    }

    @Test
    fun `a receipt with no conversation is handled and marks nothing`() = runTest {
        val harness = oneToOneHarness(conversationId = null)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            ReadReceiptPacket.encode(HANDLER_NOW),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 0) {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        }
    }

    @Test
    fun `a receipt from a blocked sender is dropped`() = runTest {
        val repo = mockk<ConversationRepository>()
        coEvery { repo.findOneToOneConversationId(HANDLER_BOB) } returns HANDLER_CONV_ID
        val harness = E2eHandshakeHandlerHarness(
            blocked = setOf(HANDLER_BOB),
            conversationRepo = repo,
        )

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            ReadReceiptPacket.encode(HANDLER_NOW),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isFalse()
        coVerify(exactly = 0) {
            harness.messageDao.markOutgoingReadUpTo(any(), any(), any())
        }
    }

    @Test
    fun `a receipt writes nothing to the error log`() = runTest {
        val harness = oneToOneHarness(HANDLER_CONV_ID)

        harness.handler.handleDataSms(
            HANDLER_BOB,
            ReadReceiptPacket.encode(HANDLER_NOW),
            3,
            HANDLER_NOW,
        )

        // A receipt per thread-open must never spam the log.
        io.mockk.verify(exactly = 0) { harness.recorder.recordEvent(any(), any()) }
    }

    @Test
    fun `an id receipt marks up to the exact outgoing row`() = runTest {
        val harness = oneToOneHarness(HANDLER_CONV_ID)
        val messageId = "123e4567-e89b-12d3-a456-426614174000"
        // Reader's watermark is the carrier second; our outgoing
        // row sits 437ms past it — the old date<=watermark match
        // missed it and Read never showed.
        val watermark = HANDLER_NOW - 60_000L
        val row = mockk<MessageEntity>()
        io.mockk.every { row.conversationId } returns HANDLER_CONV_ID
        io.mockk.every { row.direction } returns MessageDirection.OUTGOING
        io.mockk.every { row.date } returns watermark + 437L
        coEvery { harness.messageDao.findByE2eMessageId(messageId) } returns listOf(row)

        val handled = harness.handler.handleDataSms(
            HANDLER_BOB,
            ReadReceiptPacket.encode(watermark, messageId),
            3,
            HANDLER_NOW,
        )

        assertThat(handled).isTrue()
        coVerify(exactly = 1) {
            harness.messageDao.markOutgoingReadUpTo(
                HANDLER_CONV_ID,
                watermark + 437L,
                HANDLER_NOW,
            )
        }
    }
}
