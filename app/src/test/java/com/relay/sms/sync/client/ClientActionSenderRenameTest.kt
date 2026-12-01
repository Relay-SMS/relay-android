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
import org.junit.jupiter.api.Test

/**
 * Round 72 — the tablet's `rename_conversation` frame, driven
 * without a socket (see [ClientActionSenderHarness]): the frame
 * carries the hub conversation id and the new name, a blank name
 * clears (null, never an empty string), a conversation with no
 * hub id sends nothing, an offline channel returns false, and
 * the send is fire-and-forget. Split out of
 * [ClientActionSenderTest] when that class crossed Detekt's
 * LargeClass threshold — the same split as the read-receipt
 * suite ([ClientActionSenderReadReceiptTest]).
 */
class ClientActionSenderRenameTest {

    // -- Round 72: rename conversation --------------------------------

    @Test fun `renameConversation sends a rename_conversation frame with the hub id and name`() = runTest {
        val h = harness()

        val result = h.sender.renameConversation(7L, "Family")

        assertThat(result).isTrue()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("rename_conversation")
        assertThat(frame["conversation_id"]?.jsonPrimitive?.content).isEqualTo("7")
        assertThat(frame["custom_name"]?.jsonPrimitive?.content).isEqualTo("Family")
    }

    @Test fun `renameConversation normalizes a long name to 40 characters`() = runTest {
        val h = harness()

        val result = h.sender.renameConversation(7L, "A".repeat(50))

        assertThat(result).isTrue()
        val frame = sentFrame(h)
        assertThat(frame["custom_name"]?.jsonPrimitive?.content).isEqualTo("A".repeat(40))
    }

    @Test fun `renameConversation clears the name for a blank name, never sending an empty string`() = runTest {
        val h = harness()

        val result = h.sender.renameConversation(7L, "   ")

        assertThat(result).isTrue()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("rename_conversation")
        // Null is omitted on encode (encodeDefaults = false):
        // the frame carries no `custom_name` at all, which the
        // phone reads as "clear the name".
        assertThat(frame["custom_name"]).isNull()
    }

    @Test fun `renameConversation returns false without a frame when the conversation has no hub id`() = runTest {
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

        val result = h.sender.renameConversation(8L, "Family")

        assertThat(result).isFalse()
        assertThat(h.channel.sent).isEmpty()
    }

    @Test fun `an offline renameConversation returns false`() = runTest {
        val h = harness(channelOnline = false)

        val result = h.sender.renameConversation(7L, "Family")

        assertThat(result).isFalse()
    }

    @Test fun `renameConversation is fire-and-forget, a second rename goes out too`() = runTest {
        val h = harness()

        assertThat(h.sender.renameConversation(7L, "Family")).isTrue()
        assertThat(h.sender.renameConversation(7L, "Hiking")).isTrue()

        assertThat(h.channel.sent).hasSize(2)
        val frames = h.channel.sent.map { it.asActionObject() }
        assertThat(frames.map { it.actionType() })
            .containsExactly("rename_conversation", "rename_conversation")
        assertThat(frames[1]["custom_name"]?.jsonPrimitive?.content).isEqualTo("Hiking")
    }
}
