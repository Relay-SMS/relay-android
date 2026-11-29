/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.categories.CustomCategory
import com.relay.sms.domain.model.Conversation
import com.relay.sms.domain.model.PhoneAddress
import org.junit.jupiter.api.Test

/**
 * Round 64 — the custom-category tab/filter rules: the effective
 * selection (stale ids fall back to All), the per-category id sets,
 * the custom filter, and the tab row (empty categories get no tab,
 * unread counts sum, muted state comes from the id set).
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
}
