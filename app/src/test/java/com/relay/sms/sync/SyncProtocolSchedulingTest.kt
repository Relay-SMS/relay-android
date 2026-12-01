/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Phase 2 — the scheduled-send wire types: `schedule_message` parses
 * (the desktop's request) and `message_scheduled` encodes (the
 * phone's ack). The frame shapes are the contract the desktop
 * schedules against, so the field names and the required fields are
 * pinned here.
 */
class SyncProtocolSchedulingTest {

    @Test fun `schedule_message parses with all fields`() {
        val frame = """{"type":"schedule_message","client_message_id":"$CLIENT_KEY","conversation_id":"123",""" +
            """"body":"Happy birthday!","send_at":1800000000000}"""
        assertThat(SyncProtocol.parse(frame)).isEqualTo(
            SyncProtocol.Parsed.ScheduleMessage(
                SyncProtocol.ScheduleMessage(
                    clientMessageId = CLIENT_KEY,
                    conversationId = "123",
                    body = "Happy birthday!",
                    sendAt = 1_800_000_000_000L,
                ),
            ),
        )
    }

    @Test fun `schedule_message without send_at is malformed`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"schedule_message","client_message_id":"$CLIENT_KEY","conversation_id":"123","body":"Hi"}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `schedule_message without a client key is malformed`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"schedule_message","conversation_id":"123","body":"Hi","send_at":1800000000000}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `schedule_message without a body is malformed`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"schedule_message","client_message_id":"$CLIENT_KEY","conversation_id":"123","send_at":1800000000000}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `schedule_message with a non-numeric send_at is malformed`() {
        val frame = """{"type":"schedule_message","client_message_id":"$CLIENT_KEY","conversation_id":"123",""" +
            """"body":"Hi","send_at":"tomorrow"}"""
        assertThat(SyncProtocol.parse(frame)).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `message_scheduled encodes type and all fields`() {
        val json = SyncProtocol.encodeMessageScheduled(
            SyncProtocol.MessageScheduled(
                clientMessageId = CLIENT_KEY,
                messageId = "4242",
                conversationId = "123",
                sendAt = 1_800_000_000_000L,
            ),
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("message_scheduled")
        assertThat(obj["client_message_id"]?.jsonPrimitive?.content).isEqualTo(CLIENT_KEY)
        assertThat(obj["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        assertThat(obj["send_at"]?.jsonPrimitive?.content).isEqualTo("1800000000000")
    }

    @Test fun `cancel_scheduled parses with the client key`() {
        assertThat(
            SyncProtocol.parse("""{"type":"cancel_scheduled","client_message_id":"$CLIENT_KEY"}"""),
        ).isEqualTo(
            SyncProtocol.Parsed.CancelScheduled(
                SyncProtocol.CancelScheduled(clientMessageId = CLIENT_KEY),
            ),
        )
    }

    @Test fun `cancel_scheduled without a client key is malformed`() {
        assertThat(SyncProtocol.parse("""{"type":"cancel_scheduled"}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `schedule_cancelled encodes type and the client key`() {
        val json = SyncProtocol.encodeScheduleCancelled(
            SyncProtocol.ScheduleCancelled(clientMessageId = CLIENT_KEY),
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("schedule_cancelled")
        assertThat(obj["client_message_id"]?.jsonPrimitive?.content).isEqualTo(CLIENT_KEY)
        // A key ack carries no row id.
        assertThat(obj["message_id"]).isNull()
    }

    // -- Round 71: scheduled listing + cancel by row id --------------

    @Test fun `cancel_scheduled_by_id parses with the row id`() {
        assertThat(
            SyncProtocol.parse("""{"type":"cancel_scheduled_by_id","message_id":"4242"}"""),
        ).isEqualTo(
            SyncProtocol.Parsed.CancelScheduledById(
                SyncProtocol.CancelScheduledById(messageId = "4242"),
            ),
        )
    }

    @Test fun `cancel_scheduled_by_id without a message id is malformed`() {
        assertThat(SyncProtocol.parse("""{"type":"cancel_scheduled_by_id"}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `scheduled_messages encodes type and entries`() {
        val json = SyncProtocol.encodeScheduledMessages(
            SyncProtocol.ScheduledMessages(
                listOf(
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
                ),
            ),
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("scheduled_messages")
        val entries = obj["entries"]!!.jsonArray.map { it.jsonObject }
        assertThat(entries).hasSize(2)
        assertThat(entries[0]["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
        assertThat(entries[0]["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        assertThat(entries[0]["body"]?.jsonPrimitive?.content).isEqualTo("Happy birthday!")
        assertThat(entries[0]["send_at"]?.jsonPrimitive?.content).isEqualTo("1800000000000")
        assertThat(entries[0]["state"]?.jsonPrimitive?.content).isEqualTo("pending")
        // A text entry carries no attachment flag.
        assertThat(entries[0]["has_attachments"]).isNull()
        assertThat(entries[1]["message_id"]?.jsonPrimitive?.content).isEqualTo("4243")
        assertThat(entries[1]["body"]?.jsonPrimitive?.content).isEqualTo("")
        assertThat(entries[1]["has_attachments"]?.jsonPrimitive?.content).isEqualTo("true")
    }

    @Test fun `scheduled_messages encodes an empty list`() {
        val json = SyncProtocol.encodeScheduledMessages(SyncProtocol.ScheduledMessages(emptyList()))
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("scheduled_messages")
        assertThat(obj["entries"]!!.jsonArray).isEmpty()
    }

    @Test fun `schedule_cancelled with a row id encodes only that id`() {
        val json = SyncProtocol.encodeScheduleCancelled(
            SyncProtocol.ScheduleCancelled(messageId = "4242"),
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("schedule_cancelled")
        assertThat(obj["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
        // A by-id ack carries no client key.
        assertThat(obj["client_message_id"]).isNull()
    }

    @Test fun `message_failed with a row id encodes it for a by-id cancel failure`() {
        val json = SyncProtocol.encodeMessageFailed(
            SyncProtocol.MessageFailed(
                clientMessageId = "",
                conversationId = "",
                code = SyncProtocol.MessageFailed.INTERNAL,
                message = "The scheduled message could not be cancelled.",
                messageId = "4242",
            ),
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("message_failed")
        assertThat(obj["client_message_id"]?.jsonPrimitive?.content).isEqualTo("")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("")
        assertThat(obj["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
    }

    // -- Round 72: live scheduled updates ---------------------------

    @Test fun `scheduled_message_new encodes type and all fields, no attachment flag`() {
        val json = SyncProtocol.encodeScheduledMessageNew(
            SyncProtocol.ScheduledMessageNew(
                messageId = "4242",
                conversationId = "123",
                body = "Happy birthday!",
                sendAt = 1_800_000_000_000L,
                state = "pending",
            ),
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("scheduled_message_new")
        assertThat(obj["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        assertThat(obj["body"]?.jsonPrimitive?.content).isEqualTo("Happy birthday!")
        assertThat(obj["send_at"]?.jsonPrimitive?.content).isEqualTo("1800000000000")
        assertThat(obj["state"]?.jsonPrimitive?.content).isEqualTo("pending")
        // The live frame carries no attachment flag (the snapshot corrects it).
        assertThat(obj["has_attachments"]).isNull()
    }

    @Test fun `scheduled_message_cancelled encodes type and the row id only`() {
        val json = SyncProtocol.encodeScheduledMessageCancelled(
            SyncProtocol.ScheduledMessageCancelled(messageId = "4242"),
        )
        val obj = Json.parseToJsonElement(json).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("scheduled_message_cancelled")
        assertThat(obj["message_id"]?.jsonPrimitive?.content).isEqualTo("4242")
        assertThat(obj.size).isEqualTo(2)
    }

    private companion object {
        private const val CLIENT_KEY = "3f2a1b00-0000-4000-8000-00000000c41d"
    }
}
