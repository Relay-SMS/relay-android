/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.core.result.AppError
import com.relay.sms.core.result.Outcome
import com.relay.sms.domain.clientmode.MessageDeleteScope
import com.relay.sms.sync.SyncProtocol
import com.relay.sms.sync.SyncedMessage
import io.mockk.coEvery
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * E2E edit/delete — the linked-device half: `message_deleted`
 * parses, the edit fields map wire → mirror, and the awaited
 * `edit_message` / `delete_message` sender completes on the
 * hub's `action_result` (success, refusal without a conversation
 * echo, offline).
 */
class MessageMutationClientTest {

    @Test fun `message_deleted parses`() {
        val frame = ServerFrameParser.parse(
            """{"type":"message_deleted","message_id":"789","conversation_id":"123"}""",
        )
        assertThat(frame).isInstanceOf(ServerFrame.MessageDeleted::class.java)
        val value = (frame as ServerFrame.MessageDeleted).value
        assertThat(value.messageId).isEqualTo("789")
        assertThat(value.conversationId).isEqualTo("123")
    }

    @Test fun `message_updated edit fields parse`() {
        val frame = ServerFrameParser.parse(
            """{"type":"message_updated","message_id":"789","conversation_id":"123",""" +
                """"body":"after","edited_at":1700000000000,"edit_revision":2,""" +
                """"e2e_message_id":"e2e-uuid"}""",
        )
        val value = (frame as ServerFrame.MessageUpdated).value
        assertThat(value.body).isEqualTo("after")
        assertThat(value.editedAt).isEqualTo(1_700_000_000_000L)
        assertThat(value.editRevision).isEqualTo(2)
        assertThat(value.e2eMessageId).isEqualTo("e2e-uuid")
    }

    @Test fun `wire mapper carries the edit fields`() {
        val data = SyncedMessage(
            id = "789",
            conversationId = "123",
            address = "+15551234567",
            body = "after",
            type = "sms",
            direction = "outgoing",
            date = 1_700_000_000_000L,
            dateSent = null,
            read = true,
            starred = false,
            status = "delivered",
            errorCode = null,
            replyToMessageId = null,
            reaction = null,
            attachments = emptyList(),
            e2eMessageId = "e2e-uuid",
            editedAt = 1_700_000_000_000L,
            editRevision = 2,
        ).toData()
        assertThat(data?.e2eMessageId).isEqualTo("e2e-uuid")
        assertThat(data?.editedAt).isEqualTo(1_700_000_000_000L)
        assertThat(data?.editRevision).isEqualTo(2)
    }

    @Test fun `edit_message sends hub id and body and completes on ok`() = runTest {
        val h = harness()
        val deferred = async { h.sender.editMessage(50L, "edited body") }
        runCurrent()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("edit_message")
        assertThat(frame["message_id"]?.jsonPrimitive?.content).isEqualTo("50")
        assertThat(frame["body"]?.jsonPrimitive?.content).isEqualTo("edited body")

        h.sender.onActionResult(
            SyncProtocol.ActionResult(
                action = "edit_message",
                conversationId = "7",
                messageId = "50",
                ok = true,
            ),
        )
        advanceUntilIdle()
        assertThat(deferred.await()).isEqualTo(Outcome.Success(Unit))
    }

    @Test fun `delete_message sends the scope and completes on ok`() = runTest {
        val h = harness()
        val deferred = async {
            h.sender.deleteMessage(50L, MessageDeleteScope.EVERYONE)
        }
        runCurrent()
        val frame = sentFrame(h)
        assertThat(frame.actionType()).isEqualTo("delete_message")
        assertThat(frame["message_id"]?.jsonPrimitive?.content).isEqualTo("50")
        assertThat(frame["scope"]?.jsonPrimitive?.content).isEqualTo("everyone")

        h.sender.onActionResult(
            SyncProtocol.ActionResult(
                action = "delete_message",
                conversationId = "7",
                messageId = "50",
                ok = true,
            ),
        )
        advanceUntilIdle()
        assertThat(deferred.await()).isEqualTo(Outcome.Success(Unit))
    }

    @Test fun `a refusal without a conversation echo still completes the waiter`() = runTest {
        val h = harness()
        val deferred = async { h.sender.editMessage(50L, "edited body") }
        runCurrent()
        // The hub could not resolve the message, so its refusal
        // echoes no conversation id — the waiter must still
        // complete (matched by action + message id).
        h.sender.onActionResult(
            SyncProtocol.ActionResult(
                action = "edit_message",
                messageId = "50",
                ok = false,
                code = "unknown_conversation",
                message = "This message couldn't be edited.",
            ),
        )
        advanceUntilIdle()
        assertThat(deferred.await()).isInstanceOf(Outcome.Failure::class.java)
    }

    @Test fun `an offline edit fails fast`() = runTest {
        val h = harness(channelOnline = false)
        val result = h.sender.editMessage(50L, "edited body")
        assertThat(result).isEqualTo(Outcome.Failure(AppError.ClientOffline))
    }

    @Test fun `an unsynced message fails without a frame`() = runTest {
        val h = harness()
        coEvery { h.messageDao.findById(999L) } returns null
        val result = h.sender.deleteMessage(999L, MessageDeleteScope.ME)
        assertThat(result).isInstanceOf(Outcome.Failure::class.java)
        assertThat(h.channel.sent).isEmpty()
    }
}
