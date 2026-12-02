/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Round 74 — offline-read backfill: a peer's read that lands while a
 * linked device is offline never reaches it (the reconnect delta only
 * carries NEW messages, and the live states watch only sees ids
 * pushed this session), so after a FULL-mode delta the phone pushes
 * one `message_updated` per conversation carrying the last outgoing
 * message's current `read_at` + status ([OfflineReadBackfill]).
 *
 * Covers: the read last-outgoing below the cursor is backfilled (and
 * lands before `sync_complete`); never-read, fresh-sync, `new_only`
 * and incoming-only conversations send nothing; the newest outgoing
 * below the cursor wins; an outgoing above the cursor rides the
 * delta itself; the page cap bounds the scan.
 */
class SyncEngineOfflineReadBackfillTest {

    private fun readOutgoing(id: Long, conversationId: Long, readAt: Long) =
        sampleMessage(id = id, conversationId = conversationId).copy(
            direction = "outgoing",
            status = "delivered",
            readAt = readAt,
        )

    private fun unreadOutgoing(id: Long, conversationId: Long) =
        sampleMessage(id = id, conversationId = conversationId).copy(
            direction = "outgoing",
            status = "delivered",
        )

    @Test fun `delta backfills the read last-outgoing below the cursor`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 3))
        source.store(readOutgoing(id = 1, conversationId = 1, readAt = 5_000L))
        source.store(sampleMessage(id = 2, conversationId = 1))
        source.store(sampleMessage(id = 3, conversationId = 1))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full", sinceMessageId = "3"))
            advanceUntilIdle()
            val updates = sent.filter { it.frameType() == "message_updated" }.map { it.asObject() }
            assertThat(updates).hasSize(1)
            assertThat(updates[0]["message_id"]?.jsonPrimitive?.content).isEqualTo("1")
            assertThat(updates[0]["conversation_id"]?.jsonPrimitive?.content).isEqualTo("1")
            assertThat(updates[0]["read_at"]?.jsonPrimitive?.content).isEqualTo("5000")
            assertThat(updates[0]["status"]?.jsonPrimitive?.content).isEqualTo("delivered")
            // Only the current state rides: no reaction / read / starred fields.
            assertThat(updates[0].containsKey("reaction")).isFalse()
            assertThat(updates[0].containsKey("read")).isFalse()
            assertThat(updates[0].containsKey("starred")).isFalse()
            // The backfill lands inside the stream, before sync_complete.
            val types = sent.map { it.frameType() }
            assertThat(types.indexOf("message_updated")).isLessThan(types.indexOf("sync_complete"))
        }
    }

    @Test fun `no backfill when the last outgoing was never read`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 2))
        source.store(unreadOutgoing(id = 1, conversationId = 1))
        source.store(sampleMessage(id = 2, conversationId = 1))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full", sinceMessageId = "2"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).doesNotContain("message_updated")
        }
    }

    @Test fun `no backfill on a fresh sync`() = runTest {
        // sinceId == 0: every message streams with its current read_at already.
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 1))
        source.store(readOutgoing(id = 1, conversationId = 1, readAt = 5_000L))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).doesNotContain("message_updated")
            val batch = sent.first { it.frameType() == "messages_batch" }.asObject()
            val messages = batch["messages"]!!.jsonArray
            assertThat(messages).hasSize(1)
            assertThat(messages[0].jsonObject["read_at"]?.jsonPrimitive?.content)
                .isEqualTo("5000")
        }
    }

    @Test fun `no backfill in new_only mode`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 1))
        source.store(readOutgoing(id = 1, conversationId = 1, readAt = 5_000L))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "new_only", sinceMessageId = "1"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).doesNotContain("message_updated")
        }
    }

    @Test fun `incoming-only conversations send nothing, others still backfill`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(
            sampleConversation(id = 1, messageCount = 2),
            sampleConversation(id = 2, messageCount = 1),
        )
        source.store(sampleMessage(id = 11, conversationId = 1))
        source.store(sampleMessage(id = 12, conversationId = 1))
        source.store(readOutgoing(id = 21, conversationId = 2, readAt = 7_000L))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full", sinceMessageId = "21"))
            advanceUntilIdle()
            val updates = sent.filter { it.frameType() == "message_updated" }.map { it.asObject() }
            assertThat(updates).hasSize(1)
            assertThat(updates[0]["message_id"]?.jsonPrimitive?.content).isEqualTo("21")
            assertThat(updates[0]["conversation_id"]?.jsonPrimitive?.content).isEqualTo("2")
        }
    }

    @Test fun `backfill picks the newest outgoing below the cursor`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 3))
        source.store(readOutgoing(id = 1, conversationId = 1, readAt = 1_000L))
        source.store(readOutgoing(id = 2, conversationId = 1, readAt = 2_000L))
        source.store(sampleMessage(id = 3, conversationId = 1))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full", sinceMessageId = "3"))
            advanceUntilIdle()
            val updates = sent.filter { it.frameType() == "message_updated" }.map { it.asObject() }
            assertThat(updates).hasSize(1)
            assertThat(updates[0]["message_id"]?.jsonPrimitive?.content).isEqualTo("2")
            assertThat(updates[0]["read_at"]?.jsonPrimitive?.content).isEqualTo("2000")
        }
    }

    @Test fun `an outgoing above the cursor rides the delta, not the backfill`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 2))
        source.store(sampleMessage(id = 1, conversationId = 1))
        source.store(readOutgoing(id = 5, conversationId = 1, readAt = 9_000L))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full", sinceMessageId = "3"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).doesNotContain("message_updated")
            val batch = sent.first { it.frameType() == "messages_batch" }.asObject()
            val messages = batch["messages"]!!.jsonArray
            assertThat(messages).hasSize(1)
            assertThat(messages[0].jsonObject["id"]?.jsonPrimitive?.content).isEqualTo("5")
            assertThat(messages[0].jsonObject["read_at"]?.jsonPrimitive?.content)
                .isEqualTo("9000")
        }
    }

    @Test fun `backfill stops at the page cap`() = runTest {
        // 601 incoming messages above the one outgoing: three 200-row
        // pages cover 600 of them, the outgoing sits below the cap, so
        // no frame goes out (the live path still covers future reads).
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 602))
        source.store(readOutgoing(id = 1, conversationId = 1, readAt = 5_000L))
        for (id in 2..602) source.store(sampleMessage(id = id.toLong(), conversationId = 1))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full", sinceMessageId = "602"))
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).doesNotContain("message_updated")
        }
    }
}
