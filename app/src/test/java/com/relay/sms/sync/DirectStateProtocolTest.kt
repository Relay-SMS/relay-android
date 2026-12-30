/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.sync.client.ClientFrames
import com.relay.sms.sync.client.ServerFrame
import com.relay.sms.sync.client.ServerFrameParser
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Direct-state sync (2026-12-29) — the `direct_state` /
 * `direct_retry` wire shapes, exact field names included,
 * and the old-build behavior both directions: an unknown
 * frame type parses as unknown (connection kept), never
 * malformed.
 */
class DirectStateProtocolTest {

    @Test
    fun `direct_state encodes the exact fields with a retry bound`() {
        val encoded = SyncProtocol.encodeDirectState(
            SyncProtocol.DirectState(
                conversationId = "123",
                address = "+33612345678",
                state = SyncProtocol.DirectState.RECONNECTING,
                retryAfterSeconds = 240L,
                directEnabled = true,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj.keys).containsExactly(
            "type",
            "conversation_id",
            "address",
            "state",
            "retry_after_seconds",
            "direct_enabled",
        )
        assertThat(obj["type"]?.jsonPrimitive?.content)
            .isEqualTo("direct_state")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content)
            .isEqualTo("123")
        assertThat(obj["address"]?.jsonPrimitive?.content)
            .isEqualTo("+33612345678")
        assertThat(obj["state"]?.jsonPrimitive?.content)
            .isEqualTo("reconnecting")
        assertThat(obj["retry_after_seconds"]?.jsonPrimitive?.content)
            .isEqualTo("240")
        assertThat(obj["direct_enabled"]?.jsonPrimitive?.content)
            .isEqualTo("true")
    }

    @Test
    fun `direct_state always carries retry_after_seconds, null when idle`() {
        val encoded = SyncProtocol.encodeDirectState(
            SyncProtocol.DirectState(
                conversationId = "123",
                address = "+33612345678",
                state = SyncProtocol.DirectState.CONNECTED,
                retryAfterSeconds = null,
                directEnabled = true,
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["retry_after_seconds"]).isEqualTo(JsonNull)
        // The toggle-off tombstone keeps direct_enabled false
        // on the wire (never dropped as a default).
        val off = SyncProtocol.encodeDirectState(
            SyncProtocol.DirectState(
                conversationId = "123",
                address = "+33612345678",
                state = SyncProtocol.DirectState.NOT_CONNECTED,
                retryAfterSeconds = null,
                directEnabled = false,
            ),
        )
        val offObj = Json.parseToJsonElement(off).jsonObject
        assertThat(offObj["direct_enabled"]?.jsonPrimitive?.content)
            .isEqualTo("false")
    }

    @Test
    fun `direct_retry encodes and parses to the E2E command`() {
        val encoded = ClientFrames.encodeDirectRetry(
            SyncProtocol.DirectRetry(
                conversationId = "123",
                address = "+33612345678",
            ),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj.keys).containsExactly(
            "type",
            "conversation_id",
            "address",
        )
        assertThat(obj["type"]?.jsonPrimitive?.content)
            .isEqualTo("direct_retry")
        assertThat(SyncProtocol.parse(encoded)).isEqualTo(
            SyncProtocol.Parsed.DirectRetry(
                SyncProtocol.DirectRetry("123", "+33612345678"),
            ),
        )
    }

    @Test
    fun `client parses direct_state and ignores unknown frame types`() {
        val parsed = ServerFrameParser.parse(
            """{"type":"direct_state","conversation_id":"123",""" +
                """"address":"+33612345678","state":"connected",""" +
                """"retry_after_seconds":null,"direct_enabled":true}""",
        )
        assertThat(parsed).isEqualTo(
            ServerFrame.DirectState(
                SyncProtocol.DirectState(
                    conversationId = "123",
                    address = "+33612345678",
                    state = "connected",
                    retryAfterSeconds = null,
                    directEnabled = true,
                ),
            ),
        )
        // A future hub frame an old client does not know:
        // unknown, not malformed — the connection stays up
        // and the frame is dropped.
        assertThat(
            ServerFrameParser.parse("""{"type":"future_frame","x":1}"""),
        ).isEqualTo(ServerFrame.Unknown("future_frame"))
    }

    @Test
    fun `hub parses an unknown client frame as unknown, not malformed`() {
        // The old-hub half: a newer client's frame type the
        // hub does not know answers `error` and keeps the
        // connection (SyncSessionHandler.onUnknown) — it must
        // never read as a protocol violation.
        assertThat(
            SyncProtocol.parse("""{"type":"future_action","x":1}"""),
        ).isEqualTo(SyncProtocol.Parsed.Unknown("future_action"))
    }
}
