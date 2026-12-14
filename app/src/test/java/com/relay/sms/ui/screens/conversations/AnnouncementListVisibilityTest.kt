/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.ui.screens.conversations

import com.google.common.truth.Truth.assertThat
import com.relay.sms.announcements.announcementVisibleInList
import com.relay.sms.announcements.sanitizedCustomCategory
import com.relay.sms.domain.announcements.RelayAnnouncementsSummary
import com.relay.sms.domain.categories.MessageCategory
import org.junit.jupiter.api.Test

/**
 * Relay Official — where the row may appear in the active list:
 * All plus its one assigned category (Personal by default, a
 * built-in or a custom category, single assignment like a note),
 * never another category, never archived, never while blocked
 * (the Blocked section owns it then). Search matches on
 * "Relay Official" or the newest title.
 */
class AnnouncementListVisibilityTest {

    private val summary = RelayAnnouncementsSummary(
        lastPublishedAt = 1_800_000_000_000L,
        preview = "Welcome to Relay 1.0.0",
        unreadCount = 1,
    )

    private fun visible(
        summary: RelayAnnouncementsSummary = this.summary,
        archived: Boolean = false,
        category: MessageCategory? = null,
        customId: Long? = null,
        query: String = "",
    ): Boolean = announcementVisibleInList(summary, archived, category, customId, query)

    @Test
    fun `default home is All and Personal only`() {
        assertThat(visible()).isTrue()
        assertThat(visible(category = MessageCategory.PERSONAL)).isTrue()
        assertThat(visible(category = MessageCategory.PROMOTIONAL)).isFalse()
        assertThat(visible(customId = 7L)).isFalse()
        assertThat(visible(archived = true)).isFalse()
    }

    @Test
    fun `assigned built-in category replaces Personal`() {
        val moved = summary.copy(category = MessageCategory.OTP)
        assertThat(visible(moved)).isTrue()
        assertThat(visible(moved, category = MessageCategory.OTP)).isTrue()
        assertThat(visible(moved, category = MessageCategory.PERSONAL)).isFalse()
        assertThat(visible(moved, customId = 7L)).isFalse()
    }

    @Test
    fun `assigned custom category replaces every built-in`() {
        val moved = summary.copy(customCategoryId = 7L)
        assertThat(visible(moved)).isTrue()
        assertThat(visible(moved, customId = 7L)).isTrue()
        assertThat(visible(moved, customId = 8L)).isFalse()
        assertThat(visible(moved, category = MessageCategory.PERSONAL)).isFalse()
    }

    @Test
    fun `dangling custom category falls back to Personal`() {
        val moved = summary.copy(customCategoryId = 7L)
        val sanitized = moved.sanitizedCustomCategory(setOf(8L))
        assertThat(sanitized.customCategoryId).isNull()
        assertThat(visible(sanitized, category = MessageCategory.PERSONAL)).isTrue()
        // A known custom id is kept.
        assertThat(moved.sanitizedCustomCategory(setOf(7L)).customCategoryId)
            .isEqualTo(7L)
    }

    @Test
    fun `blocked and empty never join the active list`() {
        assertThat(visible(summary.copy(blocked = true))).isFalse()
        assertThat(
            visible(summary.copy(blocked = true, hasAnnouncements = false)),
        ).isFalse()
        assertThat(visible(summary.copy(hasAnnouncements = false))).isFalse()
    }

    @Test
    fun `search matches Relay Official and the newest title`() {
        assertThat(visible(query = "relay")).isTrue()
        assertThat(visible(query = "official")).isTrue()
        assertThat(visible(query = "welcome")).isTrue()
        assertThat(visible(query = "mom")).isFalse()
    }
}
