/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.sync

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.categories.MessageCategory
import org.junit.jupiter.api.Test

/**
 * Categories overhaul — the `set_custom_categories` whole-set
 * validation: all five built-ins exactly once, known custom
 * ids, sender-created customs by client id, no chat both
 * included and excluded, and the storage/wire key conversions.
 */
class CategoryManageWireTest {

    private fun builtin(wire: String, name: String) =
        SyncProtocol.ManagedCategoryWire(
            key = "builtin:$wire",
            kind = "builtin",
            builtin = wire,
            name = name,
        )

    private fun builtins() = listOf(
        builtin("personal", "Personal"),
        builtin("otp", "OTP"),
        builtin("promotional", "Promotional"),
        builtin("transactions", "Transactions"),
        builtin("other", "Other"),
    )

    @Test
    fun `a full set parses in pill order`() {
        val custom = SyncProtocol.ManagedCategoryWire(
            key = "custom:7",
            kind = "custom",
            id = "7",
            name = "Family",
            color = "#C2185B",
            onlyUnread = true,
            includeMuted = false,
            includedConversationIds = listOf("123"),
            excludedConversationIds = listOf("124"),
        )
        val entries = parseManagedCategories(
            listOf(custom) + builtins(),
            knownCustomIds = setOf(7L),
        )
        assertThat(entries).hasSize(6)
        val first = entries?.first() as ManagedCategoryEntry.Custom
        assertThat(first.id).isEqualTo(7L)
        assertThat(first.onlyUnread).isTrue()
        assertThat(first.includeMuted).isFalse()
        assertThat(first.includedIds).containsExactly(123L)
        assertThat(first.excludedIds).containsExactly(124L)
    }

    @Test
    fun `a set missing a built-in is refused whole`() {
        val entries = parseManagedCategories(
            builtins().drop(1),
            knownCustomIds = emptySet(),
        )
        assertThat(entries).isNull()
    }

    @Test
    fun `an unknown custom id is refused`() {
        val custom = SyncProtocol.ManagedCategoryWire(
            key = "custom:99",
            kind = "custom",
            id = "99",
            name = "Ghost",
        )
        assertThat(
            parseManagedCategories(builtins() + custom, knownCustomIds = setOf(7L)),
        ).isNull()
    }

    @Test
    fun `a sender-created custom carries its client id`() {
        val custom = SyncProtocol.ManagedCategoryWire(
            key = "custom:local-abc",
            kind = "custom",
            id = null,
            clientId = "local-abc",
            name = "New category",
        )
        val entries = parseManagedCategories(builtins() + custom, emptySet())
        val created = entries?.last() as ManagedCategoryEntry.Custom
        assertThat(created.id).isNull()
        assertThat(created.clientId).isEqualTo("local-abc")
    }

    @Test
    fun `a chat both included and excluded is refused`() {
        val custom = SyncProtocol.ManagedCategoryWire(
            key = "custom:7",
            kind = "custom",
            id = "7",
            name = "Family",
            includedConversationIds = listOf("123"),
            excludedConversationIds = listOf("123"),
        )
        assertThat(
            parseManagedCategories(builtins() + custom, knownCustomIds = setOf(7L)),
        ).isNull()
    }

    @Test
    fun `storage and wire keys convert both ways`() {
        assertThat(
            MessageCategory.PROMOTIONAL.categoryStorageKey(),
        ).isEqualTo("builtin:PROMOTIONAL")
        assertThat(categoryStorageKeyToWire("builtin:PROMOTIONAL"))
            .isEqualTo("builtin:promotional")
        assertThat(categoryWireKeyToStorage("builtin:promotional"))
            .isEqualTo("builtin:PROMOTIONAL")
        assertThat(categoryStorageKeyToWire("custom:7")).isEqualTo("custom:7")
        assertThat(categoryWireKeyToStorage("custom:7")).isEqualTo("custom:7")
        assertThat(categoryWireKeyToStorage("builtin:spam")).isNull()
        assertThat(categoryStorageKeyToWire("nonsense")).isNull()
    }
}
