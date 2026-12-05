/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * E2E edit/delete — the wire shapes: `edit_message` /
 * `delete_message` parse as message commands, `message_deleted`
 * encodes with its ids, `message_updated` carries the edit
 * fields, and MESSAGE carries the identity + edited markers
 * (absent from an older hub, still parsing).
 */
class MessageMutationProtocolTest {

    @Test fun `edit_message round-trips`() {
        val edit = SyncProtocol.EditMessage(messageId = "789", body = "See you at 7")
        val parsed = SyncProtocol.parse(SyncProtocol.encodeEditMessage(edit))
        assertThat(parsed).isEqualTo(SyncProtocol.Parsed.EditMessage(edit))
    }

    @Test fun `delete_message round-trips both scopes`() {
        for (scope in listOf("me", "everyone")) {
            val delete = SyncProtocol.DeleteMessage(messageId = "789", scope = scope)
            val parsed = SyncProtocol.parse(SyncProtocol.encodeDeleteMessage(delete))
            assertThat(parsed).isEqualTo(SyncProtocol.Parsed.DeleteMessage(delete))
        }
    }

    @Test fun `edit_message without a body is malformed`() {
        val parsed = SyncProtocol.parse("""{"type":"edit_message","message_id":"789"}""")
        assertThat(parsed).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `message_deleted encodes type and ids`() {
        val encoded = SyncProtocol.encodeMessageDeleted(
            SyncProtocol.MessageDeleted(messageId = "789", conversationId = "123"),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("message_deleted")
        assertThat(obj["message_id"]?.jsonPrimitive?.content).isEqualTo("789")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
    }

    @Test fun `message_updated carries the edit fields`() {
        val encoded = SyncProtocol.encodeMessageUpdated(
            SyncProtocol.MessageUpdated(
                messageId = "789",
                conversationId = "123",
                body = "See you at 7",
                editedAt = 1_700_000_000_000L,
                editRevision = 2,
                e2eMessageId = "e2e-uuid",
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["body"]?.jsonPrimitive?.content).isEqualTo("See you at 7")
        assertThat(obj["edited_at"]?.jsonPrimitive?.content).isEqualTo("1700000000000")
        assertThat(obj["edit_revision"]?.jsonPrimitive?.content).isEqualTo("2")
        assertThat(obj["e2e_message_id"]?.jsonPrimitive?.content).isEqualTo("e2e-uuid")
    }

    @Test fun `message_updated without an edit omits the edit fields`() {
        val encoded = SyncProtocol.encodeMessageUpdated(
            SyncProtocol.MessageUpdated(
                messageId = "789",
                conversationId = "123",
                status = "delivered",
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj.containsKey("body")).isFalse()
        assertThat(obj.containsKey("edited_at")).isFalse()
        assertThat(obj.containsKey("edit_revision")).isFalse()
        assertThat(obj.containsKey("e2e_message_id")).isFalse()
    }

    @Test fun `synced message carries identity and edited markers`() {
        val message = sampleMessage(id = 11, conversationId = 1).copy(
            e2eMessageId = "e2e-uuid",
            editedAt = 1_700_000_000_000L,
            editRevision = 1,
        )
        val encoded = SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(message))
        val obj = Json.parseToJsonElement(encoded).jsonObject["message"]!!.jsonObject
        assertThat(obj["e2e_message_id"]?.jsonPrimitive?.content).isEqualTo("e2e-uuid")
        assertThat(obj["edited_at"]?.jsonPrimitive?.content).isEqualTo("1700000000000")
        assertThat(obj["edit_revision"]?.jsonPrimitive?.content).isEqualTo("1")
    }

    @Test fun `synced message defaults omit the edit fields`() {
        val message = sampleMessage(id = 11, conversationId = 1)
        assertThat(message.e2eMessageId).isNull()
        assertThat(message.editedAt).isNull()
        assertThat(message.editRevision).isEqualTo(0)
        val encoded = SyncProtocol.encodeMessageNew(SyncProtocol.MessageNew(message))
        val obj = Json.parseToJsonElement(encoded).jsonObject["message"]!!.jsonObject
        assertThat(obj.containsKey("e2e_message_id")).isFalse()
        assertThat(obj.containsKey("edited_at")).isFalse()
        assertThat(obj.containsKey("edit_revision")).isFalse()
    }
}
