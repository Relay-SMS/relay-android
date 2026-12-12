/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.google.common.truth.Truth.assertThat
import com.relay.sms.R
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import org.junit.jupiter.api.Test

/**
 * Round 64 — the custom-category tab/filter rules: the effective
 * selection (stale ids fall back to All), the per-category id sets,
 * the custom filter, and the tab row (empty categories get no tab,
 * unread counts sum, muted state comes from the id set). Round 67 —
 * the explicit-assignment override (a saved assignment replaces
 * the classifier category, for built-ins and customs alike) and
 * the management list (built-ins + customs in the persisted
 * order, renamed built-ins carry their description).
 */
class CustomCategoryFilterTest {

    private val categories = listOf(
        CustomCategory(id = 10L, name = "Family", sortOrder = 0, colorArgb = null),
        CustomCategory(id = 11L, name = "Work", sortOrder = 1, colorArgb = 0xFF1E4FD8.toInt()),
        CustomCategory(id = 12L, name = "Empty", sortOrder = 2, colorArgb = null),
    )
    private val assignments = mapOf(
        10L to listOf(1L, 2L),
        11L to listOf(2L),
        12L to emptyList(),
    )
    private val matched = listOf(
        conversation(id = 1L, unreadCount = 2),
        conversation(id = 2L, unreadCount = 3),
        conversation(id = 3L, unreadCount = 0),
    )

    @Test
    fun `effective selection stays while the category exists and holds a conversation`() {
        assertThat(effectiveSelectedCustomCategory(10L, categories, assignments)).isEqualTo(10L)
    }

    @Test
    fun `effective selection falls back to All for a deleted category`() {
        assertThat(effectiveSelectedCustomCategory(99L, categories, assignments)).isNull()
    }

    @Test
    fun `effective selection falls back to All for an emptied category`() {
        assertThat(effectiveSelectedCustomCategory(12L, categories, assignments)).isNull()
    }

    @Test
    fun `effective selection is null when nothing is selected`() {
        assertThat(effectiveSelectedCustomCategory(null, categories, assignments)).isNull()
    }

    @Test
    fun `id sets are restricted to the visible list`() {
        val ids = customCategoryConversationIds(matched, assignments)
        assertThat(ids[10L]).containsExactly(1L, 2L).inOrder()
        assertThat(ids[11L]).containsExactly(2L)
        // The empty category has no ids and is absent.
        assertThat(ids).doesNotContainKey(12L)
    }

    @Test
    fun `id sets drop ids outside the visible list`() {
        val ids = customCategoryConversationIds(
            matched,
            mapOf(10L to listOf(1L, 99L)),
        )
        assertThat(ids[10L]).containsExactly(1L)
    }

    @Test
    fun `custom filter keeps only the assigned conversations in list order`() {
        val visible = applyCustomCategoryFilter(matched, 10L, assignments)
        assertThat(visible.map { it.id }).containsExactly(1L, 2L).inOrder()
    }

    @Test
    fun `custom filter with no selection keeps the whole list`() {
        assertThat(applyCustomCategoryFilter(matched, null, assignments)).isEqualTo(matched)
    }

    @Test
    fun `tabs skip empty categories and sum unread counts`() {
        val ids = customCategoryConversationIds(matched, assignments)
        val tabs = buildCustomCategoryTabs(categories, ids, matched, mutedIds = emptySet())
        assertThat(tabs.map { it.id }).containsExactly(10L, 11L).inOrder()
        assertThat(tabs.first { it.id == 10L }.unreadCount).isEqualTo(5)
        assertThat(tabs.first { it.id == 11L }.unreadCount).isEqualTo(3)
        assertThat(tabs.first { it.id == 11L }.colorArgb).isEqualTo(0xFF1E4FD8.toInt())
    }

    @Test
    fun `tabs carry the muted state from the id set`() {
        val ids = customCategoryConversationIds(matched, assignments)
        val tabs = buildCustomCategoryTabs(categories, ids, matched, mutedIds = setOf(11L))
        assertThat(tabs.first { it.id == 10L }.muted).isFalse()
        assertThat(tabs.first { it.id == 11L }.muted).isTrue()
    }

    // Round 67 — the explicit-assignment override. The fixture below
    // is a stranger (no display name), so the sticky category is what
    // the classifier returns; the override then replaces it.

    @Test
    fun `explicit assignment to a custom category only removes the classifier tab`() {
        val stranger = conversation(id = 1L, unreadCount = 0, displayName = null)

        val effective = effectiveBuiltinCategories(
            stranger,
            explicitBuiltins = emptyMap(),
            explicitCustomIds = setOf(1L),
        )

        assertThat(effective).isEmpty()
    }

    @Test
    fun `explicit assignment to several built-ins replaces the classifier category`() {
        val stranger = conversation(id = 1L, unreadCount = 0, displayName = null)

        val effective = effectiveBuiltinCategories(
            stranger,
            explicitBuiltins = mapOf(1L to setOf(MessageCategory.OTP, MessageCategory.TRANSACTIONS)),
            explicitCustomIds = emptySet(),
        )

        assertThat(effective).containsExactly(MessageCategory.OTP, MessageCategory.TRANSACTIONS)
    }

    @Test
    fun `no explicit assignment keeps the classifier category`() {
        val stranger = conversation(id = 1L, unreadCount = 0, displayName = null)

        val effective = effectiveBuiltinCategories(
            stranger,
            explicitBuiltins = emptyMap(),
            explicitCustomIds = emptySet(),
        )

        assertThat(effective).containsExactly(MessageCategory.PERSONAL)
    }

    @Test
    fun `effective builtin map honors the explicit assignment`() {
        val stranger = conversation(id = 1L, unreadCount = 0, displayName = null)
        val contact = conversation(id = 2L, unreadCount = 0)

        val map = effectiveBuiltinCategoryMap(
            listOf(stranger, contact),
            explicitBuiltins = mapOf(1L to setOf(MessageCategory.OTP)),
            explicitCustomIds = emptySet(),
        )

        assertThat(map[MessageCategory.OTP]).containsExactly(1L)
        // The explicitly assigned conversation (1) left Personal;
        // the unassigned one (2) still classifies there.
        assertThat(map[MessageCategory.PERSONAL]).containsExactly(2L)
    }

    // Round 67 — the management list: built-ins and customs in the
    // persisted order, renamed built-ins carry their description.

    @Test
    fun `management list follows the persisted order across built-ins and customs`() {
        val items = buildCategoryManageItems(
            customCategories = categories,
            builtinNames = emptyMap(),
            persistedKeys = listOf("custom:11", "builtin:OTP", "builtin:PERSONAL", "custom:10"),
            mutedCategories = emptySet(),
            mutedCustomIds = emptySet(),
            autoDeleteCategories = emptySet(),
            autoDeleteCustomIds = emptySet(),
        )

        // The persisted four lead; the missing built-ins follow in
        // enum order, then the missing custom in sort order.
        assertThat(items.map { it.key.storageKey() }).containsExactly(
            "custom:11",
            "builtin:OTP",
            "builtin:PERSONAL",
            "custom:10",
            "builtin:PROMOTIONAL",
            "builtin:TRANSACTIONS",
            "builtin:OTHER",
            "custom:12",
        ).inOrder()
    }

    @Test
    fun `renamed built-in shows its description, unrenamed shows none`() {
        val items = buildCategoryManageItems(
            customCategories = emptyList(),
            builtinNames = mapOf(MessageCategory.OTP to "Codes"),
            persistedKeys = listOf("builtin:OTP", "builtin:PERSONAL"),
            mutedCategories = emptySet(),
            mutedCustomIds = emptySet(),
            autoDeleteCategories = emptySet(),
            autoDeleteCustomIds = emptySet(),
        )

        val otp = items.first { it.builtin == MessageCategory.OTP }
        assertThat(otp.name).isEqualTo("Codes")
        assertThat(otp.descriptionRes).isEqualTo(R.string.category_otp_desc)
        assertThat(items.first { it.builtin == MessageCategory.PERSONAL }.descriptionRes).isNull()
    }

    @Test
    fun `management order drops stale keys and appends missing categories`() {
        val merged = mergeCategoryOrder(
            listOf("custom:99", "builtin:OTP"),
            categories,
        )

        assertThat(merged.map { it.storageKey() }).containsExactly(
            "builtin:OTP",
            "builtin:PERSONAL",
            "builtin:PROMOTIONAL",
            "builtin:TRANSACTIONS",
            "builtin:OTHER",
            "custom:10",
            "custom:11",
            "custom:12",
        ).inOrder()
    }

    @Test
    fun `built-in tab order follows the persisted order`() {
        assertThat(orderedBuiltinCategories(listOf("builtin:OTP", "builtin:PERSONAL")))
            .containsExactly(
                MessageCategory.OTP,
                MessageCategory.PERSONAL,
                MessageCategory.PROMOTIONAL,
                MessageCategory.TRANSACTIONS,
                MessageCategory.OTHER,
            ).inOrder()
    }

    @Test
    fun `only unread hides read chats and include muted off hides muted chats`() {
        val rows = listOf(
            conversation(id = 1L, unreadCount = 2),
            conversation(id = 2L, unreadCount = 0),
            conversation(id = 3L, unreadCount = 1).copy(muted = true),
        )
        assertThat(
            applyCategoryViewRules(rows, onlyUnread = true, includeMuted = true)
                .map { it.id },
        ).containsExactly(1L, 3L).inOrder()
        assertThat(
            applyCategoryViewRules(rows, onlyUnread = false, includeMuted = false)
                .map { it.id },
        ).containsExactly(1L, 2L).inOrder()
        assertThat(
            applyCategoryViewRules(rows, onlyUnread = false, includeMuted = true),
        ).isEqualTo(rows)
    }

    private fun conversation(id: Long, unreadCount: Int) = Conversation(
        id = id,
        threadId = id,
        addresses = listOf(PhoneAddress.of("+1555000$id")),
        displayName = "Contact $id",
        lastMessageAt = 1000L,
        lastMessagePreview = "hello",
        unreadCount = unreadCount,
        pinned = false,
        archived = false,
        muted = false,
        inVault = false,
        draft = null,
    )

    private fun conversation(id: Long, unreadCount: Int, displayName: String?) = Conversation(
        id = id,
        threadId = id,
        addresses = listOf(PhoneAddress.of("+1555000$id")),
        displayName = displayName,
        lastMessageAt = 1000L,
        lastMessagePreview = "hello",
        unreadCount = unreadCount,
        pinned = false,
        archived = false,
        muted = false,
        inVault = false,
        draft = null,
        // A stranger's sticky category is what the classifier
        // returns (the fresh "hello" from a regular number is
        // Personal too — the sticky pins it either way).
        stickyCategory = MessageCategory.PERSONAL,
    )
}
