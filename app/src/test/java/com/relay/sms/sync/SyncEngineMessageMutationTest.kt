/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * E2E edit/delete — the hub engine's half: `edit_message` /
 * `delete_message` are answered with `action_result` and the
 * applied change is broadcast to every session (originator
 * included); the states watch carries hub/peer edits and
 * deletions to connected sessions; a reconnect sync replays
 * tombstones and edited state.
 */
class SyncEngineMessageMutationTest {

    @Test fun `edit_message answers and broadcasts the update to every session`() = runTest {
        val source = FakeSyncMessageSource()
        source.editResult = MessageMutationResult(
            result = ActionResult(ok = true),
            conversationId = 123L,
            updated = SyncProtocol.MessageUpdated(
                messageId = "789",
                conversationId = "123",
                body = "See you at 7",
                editedAt = 1_700_000_000_000L,
                editRevision = 1,
                e2eMessageId = "e2e-uuid",
            ),
        )
        val broadcast = mutableListOf<String>()
        runMutationEngine(source, broadcast) { engine, sent ->
            engine.onMessageCommand(SyncProtocol.Parsed.EditMessage(SyncProtocol.EditMessage("789", "See you at 7")))
            advanceUntilIdle()
            assertThat(source.edits).containsExactly(789L to "See you at 7")
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("edit_message")
            assertThat(result["message_id"]?.jsonPrimitive?.content).isEqualTo("789")
            assertThat(result["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            val update = broadcast.first { it.frameType() == "message_updated" }.asObject()
            assertThat(update["body"]?.jsonPrimitive?.content).isEqualTo("See you at 7")
            assertThat(update["edit_revision"]?.jsonPrimitive?.content).isEqualTo("1")
        }
    }

    @Test fun `delete_message answers and broadcasts the deletion`() = runTest {
        val source = FakeSyncMessageSource()
        source.deleteResult = MessageMutationResult(
            result = ActionResult(ok = true),
            conversationId = 123L,
            deleted = SyncProtocol.MessageDeleted("789", "123"),
        )
        val broadcast = mutableListOf<String>()
        runMutationEngine(source, broadcast) { engine, sent ->
            engine.onMessageCommand(SyncProtocol.Parsed.DeleteMessage(SyncProtocol.DeleteMessage("789", "everyone")))
            advanceUntilIdle()
            assertThat(source.deletes).containsExactly(789L to "everyone")
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["action"]?.jsonPrimitive?.content).isEqualTo("delete_message")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            val deleted = broadcast.first { it.frameType() == "message_deleted" }.asObject()
            assertThat(deleted["message_id"]?.jsonPrimitive?.content).isEqualTo("789")
            assertThat(deleted["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        }
    }

    @Test fun `a refused edit answers ok false and broadcasts nothing`() = runTest {
        val source = FakeSyncMessageSource()
        source.editResult = MessageMutationResult(
            result = ActionResult(
                ok = false,
                code = SyncProtocol.MessageFailed.INVALID_REQUEST,
                message = "This message couldn't be edited.",
            ),
            conversationId = 123L,
        )
        val broadcast = mutableListOf<String>()
        runMutationEngine(source, broadcast) { engine, sent ->
            engine.onMessageCommand(SyncProtocol.Parsed.EditMessage(SyncProtocol.EditMessage("789", "new")))
            advanceUntilIdle()
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("invalid_request")
            assertThat(broadcast).isEmpty()
        }
    }

    @Test fun `an unparseable message id never reaches the source`() = runTest {
        val source = FakeSyncMessageSource()
        val broadcast = mutableListOf<String>()
        runMutationEngine(source, broadcast) { engine, sent ->
            engine.onMessageCommand(SyncProtocol.Parsed.DeleteMessage(SyncProtocol.DeleteMessage("nope", "me")))
            advanceUntilIdle()
            assertThat(source.deletes).isEmpty()
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
        }
    }

    @Test fun `states watch pushes an edit and a deletion for watched ids`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 2))
        source.store(sampleMessage(id = 11, conversationId = 1, body = "before"))
        source.store(sampleMessage(id = 12, conversationId = 1, body = "gone soon"))
        source.statesFlow.value = mapOf(
            11L to MessageState(
                id = 11L,
                conversationId = 1L,
                status = "received",
                reaction = null,
                read = false,
                starred = false,
                body = "before",
            ),
            12L to MessageState(
                id = 12L,
                conversationId = 1L,
                status = "received",
                reaction = null,
                read = false,
                starred = false,
                body = "gone soon",
            ),
        )
        runEngine(source) { engine, sent ->
            engine.start()
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            sent.clear()
            // The edit lands on the hub and message 12 is deleted:
            // the watch emission carries the new revision for 11
            // and no row at all for 12.
            source.statesFlow.value = mapOf(
                11L to MessageState(
                    id = 11L,
                    conversationId = 1L,
                    status = "received",
                    reaction = null,
                    read = false,
                    starred = false,
                    body = "after",
                    editedAt = 1_700_000_000_000L,
                    editRevision = 1,
                    e2eMessageId = "e2e-uuid",
                ),
            )
            advanceUntilIdle()
            val update = sent.first { it.frameType() == "message_updated" }.asObject()
            assertThat(update["message_id"]?.jsonPrimitive?.content).isEqualTo("11")
            assertThat(update["body"]?.jsonPrimitive?.content).isEqualTo("after")
            assertThat(update["edit_revision"]?.jsonPrimitive?.content).isEqualTo("1")
            val deleted = sent.first { it.frameType() == "message_deleted" }.asObject()
            assertThat(deleted["message_id"]?.jsonPrimitive?.content).isEqualTo("12")
            assertThat(deleted["conversation_id"]?.jsonPrimitive?.content).isEqualTo("1")
        }
    }

    @Test fun `reconnect sync replays tombstones and edited state`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 1))
        source.store(
            sampleMessage(id = 11, conversationId = 1, body = "after").copy(
                e2eMessageId = "e2e-uuid",
                editedAt = 1_700_000_000_000L,
                editRevision = 1,
            ),
        )
        source.tombstones = listOf(SyncProtocol.MessageDeleted("12", "1"))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(
                SyncProtocol.SyncRequest(mode = "full", sinceMessageId = "11"),
            )
            advanceUntilIdle()
            val deleted = sent.first { it.frameType() == "message_deleted" }.asObject()
            assertThat(deleted["message_id"]?.jsonPrimitive?.content).isEqualTo("12")
            val update = sent.first { it.frameType() == "message_updated" }.asObject()
            assertThat(update["message_id"]?.jsonPrimitive?.content).isEqualTo("11")
            assertThat(update["body"]?.jsonPrimitive?.content).isEqualTo("after")
            assertThat(update["edit_revision"]?.jsonPrimitive?.content).isEqualTo("1")
        }
    }

    /** Like [runEngine], with the broadcast recorded separately. */
    private suspend fun TestScope.runMutationEngine(
        source: FakeSyncMessageSource,
        broadcast: MutableList<String>,
        block: suspend TestScope.(SyncEngine, MutableList<String>) -> Unit,
    ) {
        val sent = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { sent += it },
            wakelock = NoOpSyncWakelock,
            broadcastFrame = { broadcast += it },
        )
        try {
            block(engine, sent)
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }
}
