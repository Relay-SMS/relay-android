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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Round 69 — the `presence` frame: the hub forwards peer presence
 * state to linked devices. Split out of [SyncProtocolTest],
 * which is at Detekt's LargeClass threshold — a separate file
 * for the new frame, like the other per-frame suites.
 */
class SyncProtocolPresenceTest {

    @Test fun `presence encodes and decodes the frame fields`() {
        val encoded = SyncProtocol.encodePresence(
            SyncProtocol.Presence(
                conversationId = "123",
                sender = "+33612345678",
                viewing = true,
                t = 1_732_800_000_000L,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("presence")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        assertThat(obj["sender"]?.jsonPrimitive?.content).isEqualTo("+33612345678")
        assertThat(obj["viewing"]?.jsonPrimitive?.content).isEqualTo("true")
        assertThat(obj["t"]?.jsonPrimitive?.content).isEqualTo("1732800000000")
        // The `type` field is routing, not payload — the decoder ignores it.
        val decoded = SyncProtocol.json.decodeFromString<SyncProtocol.Presence>(encoded)
        assertThat(decoded).isEqualTo(
            SyncProtocol.Presence(
                conversationId = "123",
                sender = "+33612345678",
                viewing = true,
                t = 1_732_800_000_000L,
            ),
        )
    }

    @Test fun `presence encodes a STOP frame`() {
        val encoded = SyncProtocol.encodePresence(
            SyncProtocol.Presence(
                conversationId = "123",
                sender = "+33612345678",
                viewing = false,
                t = 1_732_800_000_001L,
            ),
        )
        val decoded = SyncProtocol.json.decodeFromString<SyncProtocol.Presence>(encoded)
        assertThat(decoded.viewing).isFalse()
        assertThat(decoded.t).isEqualTo(1_732_800_000_001L)
    }

    @Test fun `send_read_receipt parses to the E2E command`() {
        val parsed = SyncProtocol.parse(
            """{"type":"send_read_receipt","conversation_id":"123","read_up_to":1732800000000}""",
        )
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.SendReadReceipt(
                SyncProtocol.SendReadReceipt(
                    conversationId = "123",
                    readUpToMs = 1_732_800_000_000L,
                ),
            ),
        )
    }

    @Test fun `send_read_receipt without read_up_to is malformed`() {
        val parsed = SyncProtocol.parse(
            """{"type":"send_read_receipt","conversation_id":"123"}""",
        )
        assertThat(parsed).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    // -- Round 73: send_group_read_receipt ------------------------------

    @Test fun `send_group_read_receipt parses to the E2E command`() {
        val parsed = SyncProtocol.parse(
            """{"type":"send_group_read_receipt","conversation_id":"123","read_up_to":1732800000000}""",
        )
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.SendGroupReadReceipt(
                SyncProtocol.SendGroupReadReceipt(
                    conversationId = "123",
                    readUpToMs = 1_732_800_000_000L,
                ),
            ),
        )
    }

    @Test fun `send_group_read_receipt without read_up_to is malformed`() {
        val parsed = SyncProtocol.parse(
            """{"type":"send_group_read_receipt","conversation_id":"123"}""",
        )
        assertThat(parsed).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    // -- Round 70: send_typing ------------------------------------------

    @Test fun `send_typing parses to the E2E command`() {
        val parsed = SyncProtocol.parse(
            """{"type":"send_typing","conversation_id":"123","typing":true}""",
        )
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.SendTyping(
                SyncProtocol.SendTyping(
                    conversationId = "123",
                    typing = true,
                ),
            ),
        )
    }

    @Test fun `send_typing parses a STOP frame`() {
        val parsed = SyncProtocol.parse(
            """{"type":"send_typing","conversation_id":"123","typing":false}""",
        )
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.SendTyping(
                SyncProtocol.SendTyping(
                    conversationId = "123",
                    typing = false,
                ),
            ),
        )
    }

    @Test fun `send_typing without typing is malformed`() {
        val parsed = SyncProtocol.parse(
            """{"type":"send_typing","conversation_id":"123"}""",
        )
        assertThat(parsed).isEqualTo(SyncProtocol.Parsed.Malformed)
    }

    // -- Round 71: presence_snapshot -----------------------------------

    @Test fun `presence_snapshot encodes the entries array`() {
        val encoded = SyncProtocol.encodePresenceSnapshot(
            SyncProtocol.PresenceSnapshot(
                entries = listOf(
                    SyncedPresenceEntry(conversationId = "123", lastSeen = 1_732_800_000_000L),
                    SyncedPresenceEntry(conversationId = "124", lastSeen = 1_732_800_000_100L),
                ),
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("presence_snapshot")
        val entries = obj["entries"]!!.jsonArray.map { it.jsonObject }
        assertThat(entries).hasSize(2)
        assertThat(entries[0]["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
        assertThat(entries[0]["last_seen"]?.jsonPrimitive?.content).isEqualTo("1732800000000")
        assertThat(entries[1]["conversation_id"]?.jsonPrimitive?.content).isEqualTo("124")
        assertThat(entries[1]["last_seen"]?.jsonPrimitive?.content).isEqualTo("1732800000100")
        // The `type` field is routing, not payload — the decoder ignores it.
        val decoded = SyncProtocol.json.decodeFromString<SyncProtocol.PresenceSnapshot>(encoded)
        assertThat(decoded).isEqualTo(
            SyncProtocol.PresenceSnapshot(
                entries = listOf(
                    SyncedPresenceEntry(conversationId = "123", lastSeen = 1_732_800_000_000L),
                    SyncedPresenceEntry(conversationId = "124", lastSeen = 1_732_800_000_100L),
                ),
            ),
        )
    }

    @Test fun `presence_snapshot encodes an empty snapshot`() {
        val encoded = SyncProtocol.encodePresenceSnapshot(
            SyncProtocol.PresenceSnapshot(entries = emptyList()),
        )
        val decoded = SyncProtocol.json.decodeFromString<SyncProtocol.PresenceSnapshot>(encoded)
        assertThat(decoded.entries).isEmpty()
    }
}
