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
 * Round 67 item 14 — custom category sync: the engine's half.
 * The full state rides after every snapshot (last, after the E2E
 * sets), and changes on the phone push the full state live. The
 * phone is the source of truth — the client replaces its own
 * state with the synced state wholesale. View-only: there is no
 * client → server write for categories.
 */
class SyncEngineCustomCategoriesTest {

    private fun sampleState() = SyncProtocol.CustomCategories(
        categories = listOf(
            SyncProtocol.SyncedCustomCategory(
                id = "12",
                name = "Family",
                color = "#1E4FD8",
                sortOrder = 0,
            ),
        ),
        assignments = listOf(
            SyncProtocol.SyncedCategoryAssignment(
                conversationId = "123",
                categories = listOf("builtin:otp", "custom:12"),
            ),
        ),
    )

    @Test fun `a sync sends the full custom state last after sync_complete`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        source.customCategoriesSnapshot = sampleState()
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types).contains("custom_categories")
            // After sync_complete: category_mutes, maps_provider,
            // scheduled_messages, then the custom categories last.
            assertThat(types.indexOf("custom_categories"))
                .isEqualTo(types.indexOf("sync_complete") + 4)
            val frame = sent.first { it.frameType() == "custom_categories" }.asObject()
            val categories = frame["categories"]!!.jsonArray.map { it.jsonObject }
            assertThat(categories).hasSize(1)
            assertThat(categories[0]["id"]?.jsonPrimitive?.content).isEqualTo("12")
            assertThat(categories[0]["name"]?.jsonPrimitive?.content).isEqualTo("Family")
            assertThat(categories[0]["color"]?.jsonPrimitive?.content).isEqualTo("#1E4FD8")
            val assignments = frame["assignments"]!!.jsonArray.map { it.jsonObject }
            assertThat(assignments).hasSize(1)
            assertThat(assignments[0]["conversation_id"]?.jsonPrimitive?.content)
                .isEqualTo("123")
            val keys = assignments[0]["categories"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertThat(keys).containsExactly("builtin:otp", "custom:12").inOrder()
        }
    }

    @Test fun `a sync sends an empty custom state when the phone has no custom categories`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val frame = sent.first { it.frameType() == "custom_categories" }.asObject()
            assertThat(frame["categories"]!!.jsonArray).isEmpty()
            assertThat(frame["assignments"]!!.jsonArray).isEmpty()
        }
    }

    @Test fun `a category change on the phone pushes the full state`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            assertThat(source.customCategoriesFlow.tryEmit(sampleState())).isTrue()
            advanceUntilIdle()
            assertThat(sent.map { it.frameType() }).containsExactly("custom_categories")
            val frame = sent.first().asObject()
            assertThat(frame["categories"]!!.jsonArray).hasSize(1)
            assertThat(frame["assignments"]!!.jsonArray).hasSize(1)
        }
    }

    @Test fun `re-emitting an unchanged state sends nothing`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            assertThat(source.customCategoriesFlow.tryEmit(sampleState())).isTrue()
            advanceUntilIdle()
            assertThat(sent).hasSize(1)

            // An equal state, re-emitted (an unrelated conversation
            // write re-emits the flow upstream) — the collector
            // dedupes it.
            assertThat(source.customCategoriesFlow.tryEmit(sampleState())).isTrue()
            advanceUntilIdle()
            assertThat(sent).hasSize(1)
        }
    }
}
