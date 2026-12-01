/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.entity.ConversationEntity
import io.mockk.coEvery
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test

/**
 * Round 71 item 3 — the tablet's `send_read_receipt` frame, driven
 * without a socket (see [ClientActionSenderHarness]): the frame
 * carries the hub conversation id and the read watermark, a
 * conversation with no hub id sends nothing, an offline channel
 * returns false, and the send is fire-and-forget. Split out of
 * [ClientActionSenderTest] when that class crossed Detekt's
 * LargeClass threshold.
 */
class ClientActionSenderReadReceiptTest {

    // -- Round 71 item 3: send read receipt ---------------------------

    @Test fun `sendReadReceipt sends a send_read_receipt frame with the hub id and watermark`() = runTest {
        val h = harness()

        val result = h.sender.sendReadReceipt(7L, 1732800000000L)

        assertThat(result).isTrue()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("send_read_receipt")
        assertThat(frame["conversation_id"]?.jsonPrimitive?.content).isEqualTo("7")
        assertThat(frame["read_up_to"]?.jsonPrimitive?.long).isEqualTo(1732800000000L)
    }

    @Test fun `sendReadReceipt returns false without a frame when the conversation has no hub id`() = runTest {
        val h = harness()
        coEvery { h.conversationDao.findById(8L) } returns ConversationEntity(
            id = 8L,
            threadId = null,
            addressesCsv = "+33612345678",
            displayName = null,
            hubConversationId = null,
            lastMessageAt = 1000L,
            lastMessagePreview = null,
        )

        val result = h.sender.sendReadReceipt(8L, 1732800000000L)

        assertThat(result).isFalse()
        assertThat(h.channel.sent).isEmpty()
    }

    @Test fun `an offline sendReadReceipt returns false`() = runTest {
        val h = harness(channelOnline = false)

        val result = h.sender.sendReadReceipt(7L, 1732800000000L)

        assertThat(result).isFalse()
    }

    @Test fun `sendReadReceipt is fire-and-forget, a second send goes out too`() = runTest {
        val h = harness()

        assertThat(h.sender.sendReadReceipt(7L, 1732800000000L)).isTrue()
        assertThat(h.sender.sendReadReceipt(7L, 1732800001000L)).isTrue()

        assertThat(h.channel.sent).hasSize(2)
        val frames = h.channel.sent.map { it.asActionObject() }
        assertThat(frames.map { it.actionType() }).containsExactly("send_read_receipt", "send_read_receipt")
        assertThat(frames[1]["read_up_to"]?.jsonPrimitive?.long).isEqualTo(1732800001000L)
    }

    // -- Gap 4c: send group read receipt -------------------------------

    @Test fun `sendGroupReadReceipt sends a send_group_read_receipt frame with the hub id and watermark`() =
        runTest {
            val h = harness()

            val result = h.sender.sendGroupReadReceipt(7L, 1732800000000L)

            assertThat(result).isTrue()
            val frame = sentFrame(h)
            assertThat(frame.actionType()).isEqualTo("send_group_read_receipt")
            assertThat(frame["conversation_id"]?.jsonPrimitive?.content).isEqualTo("7")
            assertThat(frame["read_up_to"]?.jsonPrimitive?.long).isEqualTo(1732800000000L)
        }

    @Test fun `sendGroupReadReceipt returns false without a frame when the conversation has no hub id`() =
        runTest {
            val h = harness()
            coEvery { h.conversationDao.findById(8L) } returns ConversationEntity(
                id = 8L,
                threadId = null,
                addressesCsv = "+33612345678",
                displayName = null,
                hubConversationId = null,
                lastMessageAt = 1000L,
                lastMessagePreview = null,
            )

            val result = h.sender.sendGroupReadReceipt(8L, 1732800000000L)

            assertThat(result).isFalse()
            assertThat(h.channel.sent).isEmpty()
        }

    @Test fun `an offline sendGroupReadReceipt returns false`() = runTest {
        val h = harness(channelOnline = false)

        val result = h.sender.sendGroupReadReceipt(7L, 1732800000000L)

        assertThat(result).isFalse()
    }

    @Test fun `sendGroupReadReceipt is fire-and-forget, a second send goes out too`() = runTest {
        val h = harness()

        assertThat(h.sender.sendGroupReadReceipt(7L, 1732800000000L)).isTrue()
        assertThat(h.sender.sendGroupReadReceipt(7L, 1732800001000L)).isTrue()

        assertThat(h.channel.sent).hasSize(2)
        val frames = h.channel.sent.map { it.asActionObject() }
        assertThat(frames.map { it.actionType() })
            .containsExactly("send_group_read_receipt", "send_group_read_receipt")
        assertThat(frames[1]["read_up_to"]?.jsonPrimitive?.long).isEqualTo(1732800001000L)
    }
}
