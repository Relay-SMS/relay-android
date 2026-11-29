/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/**
 * Round 67 item 14 — custom category sync: the wire shape of
 * `custom_categories`. The phone is the source of truth for the
 * custom categories + their effective membership; the client
 * replaces its own state wholesale. View-only: there is no
 * client → server write for categories.
 */
class SyncProtocolCustomCategoriesTest {

    private fun sampleState() = SyncProtocol.CustomCategories(
        categories = listOf(
            SyncProtocol.SyncedCustomCategory(
                id = "12",
                name = "Family",
                color = "#1E4FD8",
                sortOrder = 0,
            ),
            SyncProtocol.SyncedCustomCategory(
                id = "7",
                name = "Work",
                color = null,
                sortOrder = 1,
            ),
        ),
        assignments = listOf(
            SyncProtocol.SyncedCategoryAssignment(
                conversationId = "123",
                categories = listOf("custom:12", "builtin:otp"),
            ),
            SyncProtocol.SyncedCategoryAssignment(
                conversationId = "456",
                categories = listOf("custom:7"),
            ),
        ),
    )

    @Test fun `custom_categories encodes categories and assignments`() {
        val encoded = SyncProtocol.encodeCustomCategories(sampleState())
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("custom_categories")
        val categories = obj["categories"]!!.jsonArray.map { it.jsonObject }
        assertThat(categories).hasSize(2)
        assertThat(categories[0]["id"]?.jsonPrimitive?.content).isEqualTo("12")
        assertThat(categories[0]["name"]?.jsonPrimitive?.content).isEqualTo("Family")
        assertThat(categories[0]["color"]?.jsonPrimitive?.content).isEqualTo("#1E4FD8")
        assertThat(categories[0]["sort_order"]?.jsonPrimitive?.content).isEqualTo("0")
        assertThat(categories[1]["id"]?.jsonPrimitive?.content).isEqualTo("7")
        // A null colour is the default, so `encodeDefaults = false`
        // omits the key entirely — the client reads that as no colour.
        assertThat(categories[1].containsKey("color")).isFalse()
        val assignments = obj["assignments"]!!.jsonArray.map { it.jsonObject }
        assertThat(assignments).hasSize(2)
        assertThat(assignments[0]["conversation_id"]?.jsonPrimitive?.content)
            .isEqualTo("123")
        val keys = assignments[0]["categories"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertThat(keys).containsExactly("custom:12", "builtin:otp").inOrder()
        assertThat(assignments[1]["categories"]!!.jsonArray.map { it.jsonPrimitive.content })
            .containsExactly("custom:7")
    }

    @Test fun `custom_categories encodes an empty state`() {
        val encoded = SyncProtocol.encodeCustomCategories(
            SyncProtocol.CustomCategories(emptyList(), emptyList()),
        )
        val obj = Json.parseToJsonElement(encoded).jsonObject
        assertThat(obj["type"]?.jsonPrimitive?.content).isEqualTo("custom_categories")
        assertThat(obj["categories"]!!.jsonArray).isEmpty()
        assertThat(obj["assignments"]!!.jsonArray).isEmpty()
    }

    @Test fun `custom_categories from the client side is unknown`() {
        // The phone only SENDS `custom_categories` — an inbound one
        // is not a frame the server accepts.
        assertThat(
            SyncProtocol.parse(
                """{"type":"custom_categories","categories":[],"assignments":[]}""",
            ),
        ).isEqualTo(SyncProtocol.Parsed.Unknown("custom_categories"))
    }
}
