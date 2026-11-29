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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Round 66 — the `typing` frame: the hub forwards peer typing
 * state to linked devices. Split out of [SyncProtocolTest],
 * which is at Detekt's LargeClass threshold — a separate file
 * for the new frame, like the other per-frame suites.
 */
class SyncProtocolTypingTest {

    @Test fun `typing encodes and decodes the frame fields`() {
        val encoded = SyncProtocol.encodeTyping(
            SyncProtocol.Typing(
                conversationId = "123",
                sender = "+14845551234",
                typing = true,
                t = 1_732_800_000_000L,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("typing")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        assertThat(obj["sender"]?.jsonPrimitive?.content).isEqualTo("+14845551234")
        assertThat(obj["typing"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(obj["t"]?.jsonPrimitive?.content).isEqualTo("1732800000000")
        // The `type` field is routing, not payload — the decoder ignores it.
        val decoded = SyncProtocol.json.decodeFromString<SyncProtocol.Typing>(encoded)
        assertThat(decoded).isEqualTo(
            SyncProtocol.Typing(
                conversationId = "123",
                sender = "+14845551234",
                typing = true,
                t = 1_732_800_000_000L,
            ),
        )
    }

    @Test fun `typing encodes a STOP frame`() {
        val encoded = SyncProtocol.encodeTyping(
            SyncProtocol.Typing(
                conversationId = "123",
                sender = "+14845551234",
                typing = false,
                t = 1_732_800_000_001L,
            ),
        )
        val decoded = SyncProtocol.json.decodeFromString<SyncProtocol.Typing>(encoded)
        assertThat(decoded.typing).isFalse()
        assertThat(decoded.t).isEqualTo(1_732_800_000_001L)
    }
}
