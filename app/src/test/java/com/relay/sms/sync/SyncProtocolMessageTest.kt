/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Slice 1 — the wire protocol, message frames: `message_new` and
 * `message_updated` encode with their `type` field and parse back
 * to the same value.
 *
 * Split out of [SyncProtocolTest] in round 69: that suite had grown
 * past Detekt's LargeClass threshold.
 */
class SyncProtocolMessageTest {

    @Test fun `message_new encodes the message with explicit nulls and attachment metadata`() {
        val message = sampleMessage(id = 789, conversationId = 123).copy(
            attachments = listOf(
                SyncedAttachment(
                    id = "12",
                    mimeType = "image/jpeg",
                    fileName = "photo.jpg",
                    sizeBytes = 412000,
                    width = 4032,
                    height = 3024,
                    durationMs = null,
                ),
            ),
        )
        val encoded = SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(message))
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("message_new")
        val payload = obj["message"]!!.jsonObject
        // §3.3 shows explicit nulls for absent optional fields.
        assertThat(payload["date_sent"] is JsonNull).isTrue()
        assertThat(payload["error_code"] is JsonNull).isTrue()
        assertThat(payload["reaction"] is JsonNull).isTrue()
        val attachment = payload["attachments"]!!.jsonArray[0].jsonObject
        assertThat(attachment["mime_type"]?.jsonPrimitive?.content).isEqualTo("image/jpeg")
        assertThat(attachment["file_name"]?.jsonPrimitive?.content).isEqualTo("photo.jpg")
        assertThat(attachment["size_bytes"]?.jsonPrimitive?.content).isEqualTo("412000")
        assertThat(attachment["duration_ms"] is JsonNull).isTrue()
    }

    @Test fun `message_new carries read_at when the message was read and omits it when unread`() {
        val read = sampleMessage(id = 789, conversationId = 123).copy(readAt = 1_700_000_100_000L)
        val encodedRead = SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(read))
        val payloadRead = Json.parseToJsonElement(encodedRead).jsonObject["message"]!!.jsonObject
        assertThat(payloadRead["read_at"]?.jsonPrimitive?.content).isEqualTo("1700000100000")

        // Unread: the field has a default, so `encodeDefaults =
        // false` omits it — an older client never sees the key.
        val unread = sampleMessage(id = 789, conversationId = 123)
        val encodedUnread = SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(unread))
        val payloadUnread =
            Json.parseToJsonElement(encodedUnread).jsonObject["message"]!!.jsonObject
        assertThat(payloadUnread.containsKey("read_at")).isFalse()

        // And a frame from an older hub (no `read_at` key) still
        // decodes, with a null read time.
        val decoded = SyncProtocol.json.decodeFromString<SyncProtocol.MessageNew>(encodedUnread)
        assertThat(decoded.message.readAt).isNull()
    }

    @Test fun `message_updated encodes only the changed fields`() {
        val encoded = SyncProtocol.encodeMessageUpdated(
            SyncProtocol.MessageUpdated(messageId = "789", conversationId = "123", status = "delivered"),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("message_updated")
        assertThat(obj["status"]?.jsonPrimitive?.content).isEqualTo("delivered")
        assertThat(obj.containsKey("reaction")).isFalse()
        assertThat(obj.containsKey("reaction_removed")).isFalse()
        assertThat(obj.containsKey("read")).isFalse()
        assertThat(obj.containsKey("read_at")).isFalse()
        assertThat(obj.containsKey("starred")).isFalse()
    }

    @Test fun `message_updated encodes read_at when a receipt landed`() {
        val encoded = SyncProtocol.encodeMessageUpdated(
            SyncProtocol.MessageUpdated(
                messageId = "789",
                conversationId = "123",
                readAt = 1_700_000_100_000L,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("message_updated")
        assertThat(obj["read_at"]?.jsonPrimitive?.content).isEqualTo("1700000100000")
        assertThat(obj.containsKey("status")).isFalse()
        assertThat(obj.containsKey("read")).isFalse()
        assertThat(obj.containsKey("starred")).isFalse()

        // A frame from an older hub (no `read_at` key) still
        // decodes, with a null read time.
        val oldFrame =
            """{"type":"message_updated","message_id":"789","conversation_id":"123","status":"delivered"}"""
        val decoded =
            SyncProtocol.json.decodeFromString<SyncProtocol.MessageUpdated>(oldFrame)
        assertThat(decoded.readAt).isNull()
    }

    @Test fun `via_direct rides message_new and message_updated only when true`() {
        val direct = sampleMessage(id = 789, conversationId = 123).copy(viaDirect = true)
        val payload = Json.parseToJsonElement(
            SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(direct)),
        ).jsonObject["message"]!!.jsonObject
        assertThat(payload["via_direct"]?.jsonPrimitive?.content).isEqualTo("true")

        val fallback = sampleMessage(id = 789, conversationId = 123)
        val payloadFallback = Json.parseToJsonElement(
            SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(fallback)),
        ).jsonObject["message"]!!.jsonObject
        assertThat(payloadFallback.containsKey("via_direct")).isFalse()

        val updated = Json.parseToJsonElement(
            SyncProtocol.encodeMessageUpdated(
                SyncProtocol.MessageUpdated(
                    messageId = "789",
                    conversationId = "123",
                    status = "delivered",
                    viaDirect = true,
                ),
            ),
        ).jsonObject
        assertThat(updated["via_direct"]?.jsonPrimitive?.content).isEqualTo("true")

        // Older hub frame without the key decodes as no bolt.
        val oldFrame =
            """{"type":"message_updated","message_id":"789","conversation_id":"123"}"""
        val decoded =
            SyncProtocol.json.decodeFromString<SyncProtocol.MessageUpdated>(oldFrame)
        assertThat(decoded.viaDirect).isNull()
    }

    @Test fun `message_updated encodes a removed reaction as a flag`() {
        val encoded = SyncProtocol.encodeMessageUpdated(
            SyncProtocol.MessageUpdated(
                messageId = "789",
                conversationId = "123",
                reactionRemoved = true,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj.containsKey("reaction")).isFalse()
        assertThat(obj["reaction_removed"]?.jsonPrimitive?.content).isEqualTo("true")
    }

    @Test fun `message_new carries client_message_id only when present`() {
        val withKey = sampleMessage(id = 789, conversationId = 123, clientMessageId = CLIENT_KEY)
        val encoded = SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(withKey))
        val payload = Json.parseToJsonElement(encoded).jsonObject["message"]!!.jsonObject
        assertThat(payload["client_message_id"]?.jsonPrimitive?.content).isEqualTo(CLIENT_KEY)

        val withoutKey = sampleMessage(id = 790, conversationId = 123)
        val encodedPlain = SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(withoutKey))
        val plainPayload = Json.parseToJsonElement(encodedPlain).jsonObject["message"]!!.jsonObject
        assertThat(plainPayload.containsKey("client_message_id")).isFalse()
    }

    companion object {
        private const val CLIENT_KEY = "3f2a1b00-0000-4000-8000-00000000c41d"
    }
}
