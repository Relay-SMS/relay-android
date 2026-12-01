/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Round 72 — the `set_chat_background` protocol tests, split out
 * of [SyncProtocolTest] so that suite stays under the Detekt
 * LargeClass threshold (one test method per frame behavior; the
 * coverage is the size). Covers the frame in both directions,
 * the exact wire shape the desktop sets backgrounds against,
 * and the encode round-trip.
 */
class SyncProtocolChatBackgroundTest {

    /** Three JPEG-magic bytes plus a payload byte, as standard base64 (`/9j/AA==`). */
    private val jpegB64 =
        Base64.getEncoder().encodeToString(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00))

    @Test fun `set_chat_background parses an image with brightness`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_chat_background","conversation_id":"123","kind":"image",""" +
                    """"image_b64":"$jpegB64","brightness":75}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetChatBackground(
                SyncProtocol.SetChatBackground(
                    conversationId = "123",
                    kind = "image",
                    imageB64 = jpegB64,
                    brightness = 75,
                ),
            ),
        )
    }

    @Test fun `set_chat_background parses a colour`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_chat_background","conversation_id":"123","kind":"color","color":"#C2185B"}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetChatBackground(
                SyncProtocol.SetChatBackground(
                    conversationId = "123",
                    kind = "color",
                    color = "#C2185B",
                ),
            ),
        )
    }

    @Test fun `set_chat_background parses a clear`() {
        assertThat(
            SyncProtocol.parse(
                """{"type":"set_chat_background","conversation_id":"123","kind":"clear"}""",
            ),
        ).isEqualTo(
            SyncProtocol.Parsed.SetChatBackground(
                SyncProtocol.SetChatBackground(conversationId = "123", kind = "clear"),
            ),
        )
    }

    @Test fun `set_chat_background without a conversation id or kind is malformed`() {
        assertThat(
            SyncProtocol.parse("""{"type":"set_chat_background","kind":"clear"}"""),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
        assertThat(
            SyncProtocol.parse("""{"type":"set_chat_background","conversation_id":"123"}"""),
        ).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    @Test fun `set_chat_background encodes with its type and drops nulls`() {
        val encoded = SyncProtocol.encodeSetChatBackground(
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "color",
                color = "#C2185B",
            ),
        )
        assertThat(encoded).isEqualTo(
            """{"conversation_id":"123","kind":"color","color":"#C2185B","type":"set_chat_background"}""",
        )
        // And the encoded frame parses back to the same value.
        assertThat(SyncProtocol.parse(encoded)).isEqualTo(
            SyncProtocol.Parsed.SetChatBackground(
                SyncProtocol.SetChatBackground(
                    conversationId = "123",
                    kind = "color",
                    color = "#C2185B",
                ),
            ),
        )
    }

    @Test fun `set_chat_background encodes an image with its brightness`() {
        val encoded = SyncProtocol.encodeSetChatBackground(
            SyncProtocol.SetChatBackground(
                conversationId = "123",
                kind = "image",
                imageB64 = jpegB64,
                brightness = 75,
            ),
        )
        assertThat(SyncProtocol.parse(encoded)).isEqualTo(
            SyncProtocol.Parsed.SetChatBackground(
                SyncProtocol.SetChatBackground(
                    conversationId = "123",
                    kind = "image",
                    imageB64 = jpegB64,
                    brightness = 75,
                ),
            ),
        )
    }
}
