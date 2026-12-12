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
 * state with the synced state wholesale, and a
 * `set_conversation_categories` write-back applies through the
 * source and re-broadcasts on the same collector.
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
            // license_entitlement, scheduled_messages, then the
            // custom categories last.
            assertThat(types.indexOf("custom_categories"))
                .isEqualTo(types.indexOf("sync_complete") + 5)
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

    @Test fun `set_conversation_categories applies, echoes the conversation, and broadcasts`() = runTest {
        val source = FakeSyncMessageSource()
        source.customCategoriesSnapshot = sampleState()
        runEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            assertThat(sent).isEmpty()

            engine.onSetConversationCategories(
                SyncProtocol.SetConversationCategories(
                    conversationId = "123",
                    categories = listOf("builtin:personal", "custom:12"),
                ),
            )
            advanceUntilIdle()
            assertThat(source.conversationCategorySets).containsExactly(
                ConversationCategorySetCall(123L, listOf("builtin:personal", "custom:12")),
            )

            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["action"]?.jsonPrimitive?.content)
                .isEqualTo("set_conversation_categories")
            assertThat(result["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")

            // The apply updated the category state, so the
            // collector broadcast the full state back to this
            // session — the confirmation every device converges on.
            val frame = sent.first { it.frameType() == "custom_categories" }.asObject()
            val assignments = frame["assignments"]!!.jsonArray.map { it.jsonObject }
            assertThat(assignments).hasSize(1)
            assertThat(assignments[0]["conversation_id"]?.jsonPrimitive?.content)
                .isEqualTo("123")
            val keys = assignments[0]["categories"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertThat(keys).containsExactly("builtin:personal", "custom:12").inOrder()
        }
    }

    @Test fun `a refused set_conversation_categories answers ok false and broadcasts nothing`() = runTest {
        val source = FakeSyncMessageSource()
        source.conversationCategoryResult = ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.INVALID_REQUEST,
            message = "Unknown category.",
        )
        runEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()

            engine.onSetConversationCategories(
                SyncProtocol.SetConversationCategories(
                    conversationId = "123",
                    categories = listOf("custom:99"),
                ),
            )
            advanceUntilIdle()
            assertThat(source.conversationCategorySets).containsExactly(
                ConversationCategorySetCall(123L, listOf("custom:99")),
            )
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["action"]?.jsonPrimitive?.content)
                .isEqualTo("set_conversation_categories")
            assertThat(result["conversation_id"]?.jsonPrimitive?.content).isEqualTo("123")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("invalid_request")
            assertThat(sent.map { it.frameType() }).doesNotContain("custom_categories")
        }
    }

    @Test fun `set_conversation_categories with an unparseable id answers unknown_conversation`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.onSetConversationCategories(
                SyncProtocol.SetConversationCategories(
                    conversationId = "not-an-id",
                    categories = listOf("builtin:otp"),
                ),
            )
            advanceUntilIdle()
            assertThat(source.conversationCategorySets).isEmpty()
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["action"]?.jsonPrimitive?.content)
                .isEqualTo("set_conversation_categories")
            assertThat(result["conversation_id"]?.jsonPrimitive?.content)
                .isEqualTo("not-an-id")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content)
                .isEqualTo("unknown_conversation")
        }
    }

    // -- Relay Pro: custom filters + recurring schedules ---------

    private fun sampleFilters() = SyncProtocol.CustomFilters(
        rules = listOf(
            SyncProtocol.CustomFilterWire(
                id = "42",
                name = "Invoices",
                enabled = true,
                kind = "keyword",
                pattern = "invoice",
                targetCategoryKey = "builtin:transactions",
                sortOrder = 0,
            ),
        ),
    )

    @Test fun `a sync sends custom_filters after custom_categories`() = runTest {
        val source = FakeSyncMessageSource()
        source.snapshot = listOf(sampleConversation(id = 1, messageCount = 0))
        source.customFiltersSnapshot = sampleFilters()
        runEngine(source) { engine, sent ->
            engine.onSyncRequest(SyncProtocol.SyncRequest(mode = "full"))
            advanceUntilIdle()
            val types = sent.map { it.frameType() }
            assertThat(types.indexOf("custom_filters"))
                .isEqualTo(types.indexOf("custom_categories") + 1)
            val frame = sent.first { it.frameType() == "custom_filters" }.asObject()
            val rules = frame["rules"]!!.jsonArray.map { it.jsonObject }
            assertThat(rules).hasSize(1)
            assertThat(rules[0]["kind"]?.jsonPrimitive?.content).isEqualTo("keyword")
            assertThat(rules[0]["target_category_key"]?.jsonPrimitive?.content)
                .isEqualTo("builtin:transactions")
        }
    }

    @Test fun `set_custom_filters answers action_result then the snapshot`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            engine.onSetCustomFilters(
                SyncProtocol.SetCustomFilters(rules = sampleFilters().rules),
            )
            advanceUntilIdle()
            assertThat(source.setCustomFiltersCalls).hasSize(1)
            val types = sent.map { it.frameType() }
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["action"]?.jsonPrimitive?.content)
                .isEqualTo("set_custom_filters")
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("true")
            // The snapshot acknowledgement follows the ack (the
            // collector broadcast may add another; at least one
            // snapshot carrying the rule must land after it).
            val ackIndex = types.indexOf("action_result")
            assertThat(types.drop(ackIndex + 1)).contains("custom_filters")
        }
    }

    @Test fun `a refused set_custom_filters still sends the authoritative snapshot`() = runTest {
        val source = FakeSyncMessageSource()
        source.customFiltersSnapshot = sampleFilters()
        source.setCustomFiltersResult = ActionResult(
            ok = false,
            code = SyncProtocol.MessageFailed.PRO_REQUIRED,
            message = "Custom filters are Relay Pro.",
        )
        runEngine(source) { engine, sent ->
            engine.start()
            advanceUntilIdle()
            engine.onSetCustomFilters(SyncProtocol.SetCustomFilters(rules = emptyList()))
            advanceUntilIdle()
            val result = sent.first { it.frameType() == "action_result" }.asObject()
            assertThat(result["ok"]?.jsonPrimitive?.content).isEqualTo("false")
            assertThat(result["code"]?.jsonPrimitive?.content).isEqualTo("pro_required")
            val frame = sent.last { it.frameType() == "custom_filters" }.asObject()
            assertThat(frame["rules"]!!.jsonArray).hasSize(1)
        }
    }

    @Test fun `schedule_message recurrence echoes in message_scheduled`() = runTest {
        val source = FakeSyncMessageSource()
        runEngine(source) { engine, sent ->
            engine.onScheduleMessage(
                SyncProtocol.ScheduleMessage(
                    clientMessageId = "k1",
                    conversationId = "123",
                    body = "Rent is due",
                    sendAt = 1_800_000_000_000L,
                    recurrence = SyncProtocol.RecurrenceWire(
                        freq = "monthly",
                        interval = 1,
                        untilMs = 1_900_000_000_000L,
                    ),
                ),
            )
            advanceUntilIdle()
            val frame = sent.first { it.frameType() == "message_scheduled" }.asObject()
            val recurrence = frame["recurrence"]!!.jsonObject
            assertThat(recurrence["freq"]?.jsonPrimitive?.content).isEqualTo("monthly")
            assertThat(recurrence["until_ms"]?.jsonPrimitive?.content)
                .isEqualTo("1900000000000")
            assertThat(source.schedules[0].recurrence?.freq).isEqualTo("monthly")
        }
    }
}
