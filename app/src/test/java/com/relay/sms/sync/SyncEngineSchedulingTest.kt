/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Phase 2 — the engine's scheduled-send handler, driven without a
 * socket: the fake source records the schedule call and answers from
 * a configurable result, and the harness records every outbound
 * frame. The routing and the ack shape are the contract the desktop
 * schedules against, so they are pinned here. The dedup and the
 * validation live in the glue
 * ([com.relay.sms.system.sync.RepositorySyncMessageSource]) and
 * are pinned in its own tests — the engine only forwards.
 */
class SyncEngineSchedulingTest {

    @Test fun `schedule_message routes to the source and answers message_scheduled`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.onScheduleMessage(
                SyncProtocol.ScheduleMessage(
                    clientMessageId = CLIENT_KEY,
                    conversationId = "123",
                    body = "Happy birthday!",
                    sendAt = 1_800_000_000_000L,
                ),
            )
            advanceUntilIdle()
            assertThat(source.schedules).containsExactly(
                ScheduleCall(CLIENT_KEY, 123L, "Happy birthday!", 1_800_000_000_000L),
            )
            assertThat(sent.map { it.frameType() }).containsExactly("message_scheduled")
            val ack = sent.first().asObject()
            assertThat(ack["client_message_id"]?.jsonPrimitive?.content).isEqualTo(CLIENT_KEY)
            assertThat(ack["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
            assertThat(ack["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(ack["send_at"]?.jsonPrimitive?.content).isEqualTo("1800000000000")
        }
    }

    @Test fun `a refused schedule answers message_failed with the source code`() = runTest {
        val source = FakeSyncMessageSource()
        source.scheduleResult = ScheduleResult.Failed(
            code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
            message = "Conversation not found.",
        )
        runEngine(source) { engine, sent ->
            engine.onScheduleMessage(
                SyncProtocol.ScheduleMessage(
                    clientMessageId = CLIENT_KEY,
                    conversationId = "999",
                    body = "Hi",
                    sendAt = 1_800_000_000_000L,
                ),
            )
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("message_failed")
            val failed = sent.first().asObject()
            assertThat(failed["client_message_id"]?.jsonPrimitive?.content).isEqualTo(CLIENT_KEY)
            assertThat(failed["conversation_id"]?.jsonPrimitive?.content).isEqualTo("999")
            assertThat(failed["code"]?.jsonPrimitive?.content).isEqualTo("unknown_conversation")
        }
    }

    @Test fun `schedule_message with an unparseable conversation id never reaches the source`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.onScheduleMessage(
                SyncProtocol.ScheduleMessage(
                    clientMessageId = CLIENT_KEY,
                    conversationId = "not-a-number",
                    body = "Hi",
                    sendAt = 1_800_000_000_000L,
                ),
            )
            advanceUntilIdle()
            assertThat(source.schedules).isEmpty()
            assertThat(sent.map { it.frameType() }).containsExactly("message_failed")
            val failed = sent.first().asObject()
            assertThat(failed["code"]?.jsonPrimitive?.content)
                .isEqualTo(SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION)
        }
    }

    @Test fun `a throwing source answers message_failed internal and keeps the socket up`() = runTest {
        val source = FakeSyncMessageSource()
        source.scheduleError = IllegalStateException("boom")
        runEngine(source) { engine, sent ->
            engine.onScheduleMessage(
                SyncProtocol.ScheduleMessage(
                    clientMessageId = CLIENT_KEY,
                    conversationId = "123",
                    body = "Hi",
                    sendAt = 1_800_000_000_000L,
                ),
            )
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("message_failed")
            val failed = sent.first().asObject()
            assertThat(failed["code"]?.jsonPrimitive?.content)
                .isEqualTo(SyncProtocol.MessageFailed.INTERNAL)
            // The message stays generic — never the exception text.
            assertThat(failed["message"]?.jsonPrimitive?.content).doesNotContain("boom")
        }
    }

    // -- Phase 2: scheduled cancel --------------------------------------

    @Test fun `cancel_scheduled routes to the source and answers schedule_cancelled`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.onCancelScheduled(SyncProtocol.CancelScheduled(clientMessageId = CLIENT_KEY))
            advanceUntilIdle()
            assertThat(source.cancels).containsExactly(CLIENT_KEY)
            assertThat(sent.map { it.frameType() }).containsExactly("schedule_cancelled")
            val ack = sent.first().asObject()
            assertThat(ack["client_message_id"]?.jsonPrimitive?.content).isEqualTo(CLIENT_KEY)
        }
    }

    @Test fun `a failed cancel answers message_failed with an empty conversation id`() = runTest {
        val source = FakeSyncMessageSource()
        source.cancelResult = CancelResult.Failed(
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The scheduled message could not be cancelled.",
        )
        runEngine(source) { engine, sent ->
            engine.onCancelScheduled(SyncProtocol.CancelScheduled(clientMessageId = CLIENT_KEY))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("message_failed")
            val failed = sent.first().asObject()
            assertThat(failed["client_message_id"]?.jsonPrimitive?.content).isEqualTo(CLIENT_KEY)
            // A cancel carries no conversation — the desktop matches
            // a cancel failure by client_message_id.
            assertThat(failed["conversation_id"]?.jsonPrimitive?.content).isEqualTo("")
            assertThat(failed["code"]?.jsonPrimitive?.content)
                .isEqualTo(SyncProtocol.MessageFailed.INTERNAL)
        }
    }

    @Test fun `a throwing source on cancel answers message_failed internal and keeps the socket up`() = runTest {
        val source = FakeSyncMessageSource()
        source.cancelError = IllegalStateException("boom")
        runEngine(source) { engine, sent ->
            engine.onCancelScheduled(SyncProtocol.CancelScheduled(clientMessageId = CLIENT_KEY))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("message_failed")
            val failed = sent.first().asObject()
            assertThat(failed["code"]?.jsonPrimitive?.content)
                .isEqualTo(SyncProtocol.MessageFailed.INTERNAL)
            assertThat(failed["message"]?.jsonPrimitive?.content).doesNotContain("boom")
        }
    }

    // -- Round 71: cancel by row id -------------------------------------

    @Test fun `cancel_scheduled_by_id routes to the source and answers schedule_cancelled with the row id`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.onCancelScheduledById(SyncProtocol.CancelScheduledById(messageId = "4242"))
            advanceUntilIdle()
            assertThat(source.cancelByIds).containsExactly(4242L)
            assertThat(sent.map { it.frameType() }).containsExactly("schedule_cancelled")
            val ack = sent.first().asObject()
            assertThat(ack["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
            // A by-id ack carries no client key.
            assertThat(ack["client_message_id"]).isNull()
        }
    }

    @Test fun `cancel_scheduled_by_id with a non-numeric id acks without reaching the source`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.onCancelScheduledById(SyncProtocol.CancelScheduledById(messageId = "not-a-number"))
            advanceUntilIdle()
            assertThat(source.cancelByIds).isEmpty()
            assertThat(sent.map { it.frameType() }).containsExactly("schedule_cancelled")
            val ack = sent.first().asObject()
            assertThat(ack["message_id"]?.jsonPrimitive?.content).isEqualTo("not-a-number")
        }
    }

    @Test fun `a failed cancel by id answers message_failed with the row id and empty keys`() = runTest {
        val source = FakeSyncMessageSource()
        source.cancelByIdResult = CancelResult.Failed(
            code = SyncProtocol.MessageFailed.INTERNAL,
            message = "The scheduled message could not be cancelled.",
        )
        runEngine(source) { engine, sent ->
            engine.onCancelScheduledById(SyncProtocol.CancelScheduledById(messageId = "4242"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("message_failed")
            val failed = sent.first().asObject()
            // A cancel by row id carries no client key — the desktop
            // matches the failure by its outstanding request, via
            // `message_id` — and no conversation.
            assertThat(failed["client_message_id"]?.jsonPrimitive?.content).isEqualTo("")
            assertThat(failed["conversation_id"]?.jsonPrimitive?.content).isEqualTo("")
            assertThat(failed["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
            assertThat(failed["code"]?.jsonPrimitive?.content)
                .isEqualTo(SyncProtocol.MessageFailed.INTERNAL)
        }
    }

    @Test fun `a throwing source on cancel by id answers message_failed internal and keeps the socket up`() = runTest {
        val source = FakeSyncMessageSource()
        source.cancelByIdError = IllegalStateException("boom")
        runEngine(source) { engine, sent ->
            engine.onCancelScheduledById(SyncProtocol.CancelScheduledById(messageId = "4242"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("message_failed")
            val failed = sent.first().asObject()
            assertThat(failed["code"]?.jsonPrimitive?.content)
                .isEqualTo(SyncProtocol.MessageFailed.INTERNAL)
            assertThat(failed["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
            assertThat(failed["message"]?.jsonPrimitive?.content).doesNotContain("boom")
        }
    }

    // -- Round 71: scheduled_messages snapshot ---------------------------

    @Test fun `a sync sends the pending schedules after the snapshot`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        source.pendingScheduled = listOf(
            SyncProtocol.ScheduledMessageEntry(
                messageId = "4242",
                conversationId = "123",
                body = "Happy birthday!",
                sendAt = 1_800_000_000_000L,
                state = "pending",
            ),
            SyncProtocol.ScheduledMessageEntry(
                messageId = "4243",
                conversationId = "124",
                body = "",
                sendAt = 1_800_000_001_000L,
                state = "pending",
                hasAttachments = true,
            ),
        )
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).contains("scheduled_messages")
            // The snapshot rides after the snapshot and before the
            // custom categories, which stay the last post-snapshot
            // frame.
            assertThat(types.indexOf("scheduled_messages"))
                .isEqualTo(types.indexOf("custom_categories") - 1)
            val frame = sent.first { it.frameType() == "scheduled_messages" }.asObject()
            val entries = frame["entries"]!!.jsonArray.map { it.jsonObject }
            assertThat(entries).hasSize(2)
            assertThat(entries[0]["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
            assertThat(entries[0]["body"]?.jsonPrimitive?.content).isEqualTo("Happy birthday!")
            assertThat(entries[1]["message_id"]?.jsonPrimitive?.content).isEqualTo("4243")
            assertThat(entries[1]["has_attachments"]?.jsonPrimitive?.content).isEqualTo("true")
        }
    }

    @Test fun `a sync sends an empty scheduled snapshot when nothing is pending`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            // An empty snapshot is a real state — the receiver
            // clears its phone-originated entries — so the frame
            // still goes out.
            val frame = sent.first { it.frameType() == "scheduled_messages" }.asObject()
            assertThat(frame["entries"]!!.jsonArray).isEmpty()
        }
    }

    @Test fun `a failed scheduled read skips that frame but the sync still completes`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        source.pendingScheduledError = IllegalStateException("store unreadable")
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).contains("custom_categories")
            assertThat(types).doesNotContain("scheduled_messages")
            assertThat(types).doesNotContain("sync_error")
        }
    }

    private companion object {
        private const val CLIENT_KEY = "3f2a1b00-0000-4000-8000-00000000c41d"
    }
}
