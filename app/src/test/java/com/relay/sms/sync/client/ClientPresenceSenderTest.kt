/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync.client

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.ConversationDao
import com.relay.sms.data.local.db.entity.ConversationEntity
import com.relay.sms.e2e.PresenceSignal
import com.relay.sms.e2e.PresenceState
import com.relay.sms.sync.SyncProtocol
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test

/**
 * Round 72 — tablet presence send, driven without a socket: a fake
 * channel records every outbound frame and a mock DAO resolves the
 * local conversation id to its hub id. The mirror of
 * [ClientTypingSenderTest], one frame per call.
 */
class ClientPresenceSenderTest {

    private class FakeChannel : ClientSyncChannel {
        override val state: StateFlow<ClientConnectionState> =
            MutableStateFlow(ClientConnectionState.Disconnected)
        override val frames: SharedFlow<ServerFrame> =
            MutableSharedFlow(extraBufferCapacity = 64)
        val sent = mutableListOf<String>()
        var sendResult = true

        override suspend fun send(text: String): Boolean {
            sent += text
            return sendResult
        }
    }

    private class Harness(
        val sender: ClientPresenceSender,
        val channel: FakeChannel,
    )

    private fun harness(channelOnline: Boolean = true): Harness {
        val channel = FakeChannel().also { it.sendResult = channelOnline }
        val conversationDao = mockk<ConversationDao>(relaxed = true)
        coEvery { conversationDao.findById(7L) } returns ConversationEntity(
            id = 7L,
            threadId = null,
            addressesCsv = "+33612345678",
            displayName = null,
            hubConversationId = 42L,
            lastMessageAt = 1000L,
            lastMessagePreview = null,
        )
        coEvery { conversationDao.findById(8L) } returns ConversationEntity(
            id = 8L,
            threadId = null,
            addressesCsv = "+33612345678",
            displayName = null,
            hubConversationId = null,
            lastMessageAt = 1000L,
            lastMessagePreview = null,
        )
        // An unknown conversation: the DAO answers null. This
        // must be stubbed explicitly — a relaxed mock would
        // answer a mock entity instead, and the "unknown sends
        // nothing" case would never be exercised.
        coEvery { conversationDao.findById(9L) } returns null
        return Harness(ClientPresenceSender(channel, conversationDao), channel)
    }

    private fun frameObj(json: String): JsonObject =
        SyncProtocol.json.parseToJsonElement(json).jsonObject

    @Test fun `VIEWING sends send_presence with the hub conversation id and timestamp`() = runTest {
        val h = harness()
        assertThat(h.sender.sendPresence(7L, true, 1732800000000L)).isTrue()
        assertThat(h.channel.sent).hasSize(1)
        val obj = frameObj(h.channel.sent.single())
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("send_presence")
        assertThat(obj["conversation_id"]?.jsonPrimitive?.content).isEqualTo("42")
        assertThat(obj["viewing"]?.jsonPrimitive?.boolean).isTrue()
        assertThat(obj["t"]?.jsonPrimitive?.long).isEqualTo(1732800000000L)
        // The frame the tablet sends is the frame the phone parses:
        // the client encoder and the server parser agree on the
        // round trip.
        val parsed = SyncProtocol.parse(h.channel.sent.single())
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.SendPresence(
                SyncProtocol.SendPresence(
                    "42",
                    true,
                    1732800000000L,
                    state = "bottom",
                ),
            ),
        )
    }

    @Test fun `STOP sends send_presence with viewing false`() = runTest {
        val h = harness()
        assertThat(h.sender.sendPresence(7L, false, 1732800000000L)).isTrue()
        assertThat(h.channel.sent).hasSize(1)
        val obj = frameObj(h.channel.sent.single())
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("send_presence")
        assertThat(obj["viewing"]?.jsonPrimitive?.boolean).isFalse()
    }

    @Test fun `a scrolled signal carries state and read claim`() = runTest {
        val h = harness()
        val id = "123e4567-e89b-12d3-a456-426614174000"
        assertThat(
            h.sender.sendPresence(
                7L,
                PresenceSignal(PresenceState.ViewingScrolled, 1732800000000L, id),
                1732800001000L,
            ),
        ).isTrue()
        val obj = frameObj(h.channel.sent.single())
        assertThat(obj["viewing"]?.jsonPrimitive?.boolean).isTrue()
        assertThat(obj["state"]?.jsonPrimitive?.content).isEqualTo("scrolled")
        assertThat(obj["read_up_to"]?.jsonPrimitive?.long).isEqualTo(1732800000000L)
        assertThat(obj["e2e_message_id"]?.jsonPrimitive?.content).isEqualTo(id)
        val parsed = SyncProtocol.parse(h.channel.sent.single())
        assertThat(parsed).isEqualTo(
            SyncProtocol.Parsed.SendPresence(
                SyncProtocol.SendPresence(
                    "42",
                    true,
                    1732800001000L,
                    state = "scrolled",
                    readUpTo = 1732800000000L,
                    e2eMessageId = id,
                ),
            ),
        )
    }

    @Test fun `an unknown conversation sends nothing and returns false`() = runTest {
        val h = harness()
        assertThat(h.sender.sendPresence(9L, true, 1732800000000L)).isFalse()
        assertThat(h.channel.sent).isEmpty()
    }

    @Test fun `a conversation without a hub id sends nothing and returns false`() = runTest {
        val h = harness()
        assertThat(h.sender.sendPresence(8L, true, 1732800000000L)).isFalse()
        assertThat(h.channel.sent).isEmpty()
    }

    @Test fun `an offline channel returns false`() = runTest {
        val h = harness(channelOnline = false)
        assertThat(h.sender.sendPresence(7L, true, 1732800000000L)).isFalse()
        // The frame was still attempted: the channel records the
        // attempt and answers false (no live session).
        assertThat(h.channel.sent).hasSize(1)
    }
}
