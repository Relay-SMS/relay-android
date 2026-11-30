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
 * Round 62, item 13 — the chat-color protocol tests, split out of
 * [SyncProtocolTest] so that suite stays under the Detekt LargeClass
 * threshold (one test method per frame behavior; the coverage is the
 * size). Covers the `set_chat_color` write-back frame, the `#RRGGBB`
 * hex helpers, and the `chat_color` field on `conversation_updated`.
 */
class SyncProtocolChatColorTest {
    @Test fun `set_chat_color parses a color and a clear`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_chat_color","conversation_id":"123","color":"#C2185B"}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetChatColor(
                SyncProtocol.SetChatColor(conversationId = "123", color = "#C2185B"),
            ),
        )
        // Clear: explicit null and absent are the same — both parse to null.
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_chat_color","conversation_id":"123","color":null}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetChatColor(
                SyncProtocol.SetChatColor(conversationId = "123", color = null),
            ),
        )
        assertThat(
            SyncProtocol.parse("""{"type":"set_chat_color","conversation_id":"123"}"""),
        ).isEqualTo(
            SyncProtocol.Parsed.SetChatColor(
                SyncProtocol.SetChatColor(conversationId = "123", color = null),
            ),
        )
    }

    @Test fun `set_chat_color parses a gradient pick`() {
        // Round 71 item 14 — a gradient pick sends no colour and
        // the preset id; absent is null, like the colour.
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_chat_color","conversation_id":"123","gradient":"olive"}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetChatColor(
                SyncProtocol.SetChatColor(conversationId = "123", gradient = "olive"),
            ),
        )
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_chat_color","conversation_id":"123","color":"#C2185B"}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetChatColor(
                SyncProtocol.SetChatColor(conversationId = "123", color = "#C2185B"),
            ),
        )
    }

    @Test fun `set_chat_color without a conversation id is malformed`() {
        assertThat(SyncProtocol.parse("""{"type":"set_chat_color","color":"#C2185B"}"""))
            .isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `chat color hex round-trips and rejects malformed values`() {
        assertThat(0xFFC2185B.toInt().toChatColorHex()).isEqualTo("#C2185B")
        assertThat("#C2185B".parseChatColorArgb()).isEqualTo(0xFFC2185B.toInt())
        // Lowercase input parses to the same opaque ARGB.
        assertThat("#c2185b".parseChatColorArgb()).isEqualTo(0xFFC2185B.toInt())
        // The alpha is dropped on encode and forced opaque on parse.
        assertThat(0x801E4FD8.toInt().toChatColorHex()).isEqualTo("#1E4FD8")
        assertThat("#1E4FD8".parseChatColorArgb()).isEqualTo(0xFF1E4FD8.toInt())
        // Not a `#RRGGBB` color: the `#RGB` shorthand, a bare name,
        // a wrong length, and a non-hex digit all parse to null.
        assertThat("#FFF".parseChatColorArgb()).isNull()
        assertThat("red".parseChatColorArgb()).isNull()
        assertThat("#C2185".parseChatColorArgb()).isNull()
        assertThat("#C2185G".parseChatColorArgb()).isNull()
        val nullColor: String? = null
        assertThat(nullColor.parseChatColorArgb()).isNull()
    }

    @Test fun `conversation_updated carries chat_color when set and omits it when null`() {
        val encoded = SyncProtocol.encodeConversationUpdated(
            SyncProtocol.ConversationUpdated(
                sampleConversation(id = 123).copy(chatColor = "#C2185B"),
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["conversation"]!!.jsonObject["chat_color"]?.jsonPrimitive?.content)
            .isEqualTo("#C2185B")
        val cleared = SyncProtocol.encodeConversationUpdated(
            SyncProtocol.ConversationUpdated(sampleConversation(id = 123)),
        )
        val clearedObj = Json.parseToJsonElement(cleared).jsonObject
        assertThat(clearedObj["conversation"]!!.jsonObject.containsKey("chat_color")).isFalse()
    }

    @Test fun `conversation_updated carries chat_gradient when set and omits it when null`() {
        // Round 71 item 14 — the gradient id rides the same frame
        // as the colour, and the two are mutually exclusive: a row
        // with a gradient carries no chat_color.
        val encoded = SyncProtocol.encodeConversationUpdated(
            SyncProtocol.ConversationUpdated(
                sampleConversation(id = 123).copy(chatColor = null, chatGradient = "olive"),
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["conversation"]!!.jsonObject["chat_gradient"]?.jsonPrimitive?.content)
            .isEqualTo("olive")
        assertThat(obj["conversation"]!!.jsonObject.containsKey("chat_color")).isFalse()
        val cleared = SyncProtocol.encodeConversationUpdated(
            SyncProtocol.ConversationUpdated(sampleConversation(id = 123)),
        )
        val clearedObj = Json.parseToJsonElement(cleared).jsonObject
        assertThat(clearedObj["conversation"]!!.jsonObject.containsKey("chat_gradient")).isFalse()
    }
}
