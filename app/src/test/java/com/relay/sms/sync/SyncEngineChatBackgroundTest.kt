/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.util.Base64

/**
 * Round 72 — the engine's chat-background handler, driven without
 * a socket: the fake source records the apply and answers from a
 * configurable result, the harness records every outbound frame,
 * and the broadcast lambda records every relayed frame. The
 * routing, the ack shape, the relay, and the snapshot order are
 * the contract the desktop and the tablet set backgrounds
 * against, so they are pinned here. The file write and the Room
 * write live in the glue
 * ([com.relay.sms.system.sync.RepositorySyncMessageSource]) and
 * the store — the engine only validates, forwards, and relays.
 */
class SyncEngineChatBackgroundTest {

    /** Three JPEG-magic bytes plus a payload byte, as standard base64. */
    private val jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0x00.toByte())
    private val jpegB64 = Base64.getEncoder().encodeToString(jpegBytes)

    @Test fun `an image frame applies, acks ok, and relays to every session`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithBroadcast(source) { engine, sent, broadcast ->
            engine.onSetChatBackground(
                SyncProtocol.SetChatBackground(
                    conversationId = "123",
                    kind = "image",
                    imageB64 = jpegB64,
                    brightness = 75,
                ),
            )
            advanceUntilIdle()
            assertThat(source.backgroundSets).hasSize(1)
            assertThat(source.backgroundSets.first().conversationId).isEqualTo(123L)
            assertThat(source.backgroundSets.first().imageBytes).isEqualTo(jpegBytes)
            assertThat(source.backgroundSets.first().brightness).isEqualTo(0.75f)
            assertThat(sent.map { it.frameType() }).containsExactly("action_result")
            val ack = sent.first().asObject()
            assertThat(ack["action"]?.jsonPrimitive?.content).isEqualTo("set_chat_background")
            assertThat(ack["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(ack["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(broadcast.map { it.frameType() })
                .containsExactly("set_chat_background")
            val relayed = broadcast.first().asObject()
            assertThat(relayed["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(relayed["kind"]?.jsonPrimitive?.content).isEqualTo("image")
            assertThat(relayed["image_b64"]?.jsonPrimitive?.content).isEqualTo(jpegB64)
            assertThat(relayed["brightness"]?.jsonPrimitive?.content).isEqualTo("75")
        }
    }

    @Test fun `a colour frame applies and relays`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithBroadcast(source) { engine, sent, broadcast ->
            engine.onSetChatBackground(
                SyncProtocol.SetChatBackground(
                    conversationId = "123",
                    kind = "color",
                    color = "#C2185B",
                ),
            )
            advanceUntilIdle()
            assertThat(source.backgroundSets.first().colorArgb).isEqualTo(0xFFC2185B.toInt())
            assertThat(source.backgroundSets.first().imageBytes).isNull()
            assertThat(sent.first().asObject()["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(broadcast.first().asObject()["color"]?.jsonPrimitive?.content)
                .isEqualTo("#C2185B")
        }
    }

    @Test fun `a clear frame applies and relays`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithBroadcast(source) { engine, sent, broadcast ->
            engine.onSetChatBackground(
                SyncProtocol.SetChatBackground(conversationId = "123", kind = "clear"),
            )
            advanceUntilIdle()
            val call = source.backgroundSets.first()
            assertThat(call.imageBytes).isNull()
            assertThat(call.colorArgb).isNull()
            assertThat(call.brightness).isNull()
            assertThat(sent.first().asObject()["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            assertThat(broadcast.first().asObject()["kind"]?.jsonPrimitive?.content)
                .isEqualTo("clear")
        }
    }

    @Test fun `a refused apply acks ok false and relays nothing`() = runTest {
        val source = FakeSyncMessageSource()
        source.backgroundSetResult = ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.UNKNOWN_CONVERSATION,
            message = "Conversation not found.",
        )
        runEngineWithBroadcast(source) { engine, sent, broadcast ->
            engine.onSetChatBackground(
                SyncProtocol.SetChatBackground(conversationId = "123", kind = "clear"),
            )
            advanceUntilIdle()
            assertThat(source.backgroundSets).hasSize(1)
            assertThat(sent.map { it.frameType() }).containsExactly("action_result")
            val failed = sent.first().asObject()
            assertThat(failed["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(failed["code"]?.jsonPrimitive?.content).isEqualTo("unknown_conversation")
            assertThat(broadcast).isEmpty()
        }
    }

    @Test fun `a malformed colour answers invalid_request and never reaches the source`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithBroadcast(source) { engine, sent, broadcast ->
            engine.onSetChatBackground(
                SyncProtocol.SetChatBackground(conversationId = "123", kind = "color", color = "red"),
            )
            advanceUntilIdle()
            assertThat(source.backgroundSets).isEmpty()
            assertThat(sent.first().asObject()["code"]?.jsonPrimitive?.content)
                .isEqualTo("invalid_request")
            assertThat(broadcast).isEmpty()
        }
    }

    @Test fun `a non-JPEG image answers invalid_request and never reaches the source`() = runTest {
        val source = FakeSyncMessageSource()
        val png = Base64.getEncoder().encodeToString(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        runEngineWithBroadcast(source) { engine, sent, broadcast ->
            engine.onSetChatBackground(
                SyncProtocol.SetChatBackground(conversationId = "123", kind = "image", imageB64 = png),
            )
            advanceUntilIdle()
            assertThat(source.backgroundSets).isEmpty()
            assertThat(sent.first().asObject()["code"]?.jsonPrimitive?.content)
                .isEqualTo("invalid_request")
            assertThat(broadcast).isEmpty()
        }
    }

    @Test fun `a non-numeric conversation id answers unknown_conversation`() = runTest {
        val source = FakeSyncMessageSource()
        runEngineWithBroadcast(source) { engine, sent, broadcast ->
            engine.onSetChatBackground(
                SyncProtocol.SetChatBackground(conversationId = "abc", kind = "clear"),
            )
            advanceUntilIdle()
            assertThat(source.backgroundSets).isEmpty()
            val failed = sent.first().asObject()
            assertThat(failed["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(failed["code"]?.jsonPrimitive?.content).isEqualTo("unknown_conversation")
            assertThat(broadcast).isEmpty()
        }
    }

    @Test fun `a throwing source answers action_result internal and keeps the socket up`() = runTest {
        val source = FakeSyncMessageSource()
        source.actionError = IllegalStateException("boom")
        runEngineWithBroadcast(source) { engine, sent, broadcast ->
            engine.onSetChatBackground(
                SyncProtocol.SetChatBackground(conversationId = "123", kind = "clear"),
            )
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("action_result")
            val failed = sent.first().asObject()
            assertThat(failed["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(failed["code"]?.jsonPrimitive?.content).isEqualTo("internal")
            assertThat(failed["message"]?.jsonPrimitive?.content).doesNotContain("boom")
            assertThat(broadcast).isEmpty()
        }
    }

    @Test fun `a sync sends one background frame per background, last, after the snapshot`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        source.chatBackgroundEntries = listOf(
            ChatBackgroundEntry(123L, jpegBytes, null, 0.75f),
            ChatBackgroundEntry(124L, null, 0xFFC2185B.toInt(), null),
        )
        runEngineWithBroadcast(source) { engine, sent, _ ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).contains("custom_categories")
            val frames = sent.filter { it.frameType() == "set_chat_background" }
            assertThat(frames).hasSize(2)
            // The background frames ride last, after the custom
            // categories and the Relay Pro filter snapshot — the
            // last post-snapshot frames.
            assertThat(types.indexOf("set_chat_background"))
                .isEqualTo(types.indexOf("custom_filters") + 1)
            assertThat(types.last()).isEqualTo("set_chat_background")
            val image = frames[0].asObject()
            assertThat(image["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(image["kind"]?.jsonPrimitive?.content).isEqualTo("image")
            assertThat(image["image_b64"]?.jsonPrimitive?.content).isEqualTo(jpegB64)
            assertThat(image["brightness"]?.jsonPrimitive?.content).isEqualTo("75")
            val color = frames[1].asObject()
            assertThat(color["conversation_id"]?.jsonPrimitive?.content).isEqualTo("124")
            assertThat(color["kind"]?.jsonPrimitive?.content).isEqualTo("color")
            assertThat(color["color"]?.jsonPrimitive?.content).isEqualTo("#C2185B")
        }
    }

    @Test fun `a sync with no backgrounds sends no background frames`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        runEngineWithBroadcast(source) { engine, sent, _ ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).doesNotContain("set_chat_background")
        }
    }

    @Test fun `a failed background read skips those frames but the sync still completes`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        source.chatBackgroundsError = IllegalStateException("store unreadable")
        runEngineWithBroadcast(source) { engine, sent, _ ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("sync_complete")
            assertThat(types).contains("custom_categories")
            assertThat(types).doesNotContain("set_chat_background")
            assertThat(types).doesNotContain("sync_error")
        }
    }

    /**
     * The [runEngine] harness, plus the server broadcast: the
     * relayed frames land in [broadcast] instead of a socket,
     * so the hub relay is pinned without a server.
     */
    private suspend fun TestScope.runEngineWithBroadcast(
        source: FakeSyncMessageSource,
        block: suspend TestScope.(SyncEngine, MutableList<String>, MutableList<String>) -> Unit,
    ) {
        val sent = mutableListOf<String>()
        val broadcast = mutableListOf<String>()
        val engine = SyncEngine(
            source,
            this,
            send = { sent += it },
            wakelock = NoOpSyncWakelock,
            broadcastFrame = { broadcast += it },
        )
        try {
            block(engine, sent, broadcast)
        } finally {
            engine.stop()
            advanceUntilIdle()
        }
    }
}
