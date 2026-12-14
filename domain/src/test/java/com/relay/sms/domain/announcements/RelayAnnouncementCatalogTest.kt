/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.domain.announcements

import com.google.common.truth.Truth.assertThat
import com.relay.sms.domain.categories.MessageCategory
import org.junit.jupiter.api.Test

/**
 * The built-in Relay Official catalog: shipped in the app (no
 * fetch), one entry for the current version, and the seeding rule
 * (tombstones never resurrect, blocked suppresses seeding).
 */
class RelayAnnouncementCatalogTest {

    @Test
    fun `catalog ships the current version entry only`() {
        assertThat(RelayAnnouncementCatalog.entries.map { it.id })
            .containsExactly("relay-1.0.0")
        val entry = RelayAnnouncementCatalog.entries.single()
        assertThat(entry.title).isNotEmpty()
        assertThat(entry.body).contains("support@getrelaysms.com")
    }

    @Test
    fun `catalog ids are unique and text is non-blank`() {
        val entries = RelayAnnouncementCatalog.entries
        assertThat(entries.map { it.id }.toSet()).hasSize(entries.size)
        entries.forEach {
            assertThat(it.id).isNotEmpty()
            assertThat(it.title).isNotEmpty()
            assertThat(it.body).isNotEmpty()
        }
    }

    @Test
    fun `deleted entries never seed again, a new version does`() {
        val catalog = listOf(
            RelayAnnouncementCatalog.Entry("relay-1.0.0", "Old", "Body"),
            RelayAnnouncementCatalog.Entry("relay-1.1.0", "New", "Body"),
        )
        val seedable = RelayAnnouncementCatalog.seedableEntries(
            tombstonedIds = setOf("relay-1.0.0"),
            blocked = false,
            catalog = catalog,
        )
        assertThat(seedable.map { it.id }).containsExactly("relay-1.1.0")
    }

    @Test
    fun `blocked suppresses seeding entirely`() {
        val seedable = RelayAnnouncementCatalog.seedableEntries(
            tombstonedIds = emptySet(),
            blocked = true,
        )
        assertThat(seedable).isEmpty()
    }

    @Test
    fun `summary category is single assignment, Personal by default`() {
        val base = RelayAnnouncementsSummary(
            lastPublishedAt = 1L,
            preview = "Title",
            unreadCount = 0,
        )
        assertThat(base.effectiveBuiltinCategory)
            .isEqualTo(MessageCategory.PERSONAL)
        assertThat(
            base.copy(category = MessageCategory.OTP).effectiveBuiltinCategory,
        ).isEqualTo(MessageCategory.OTP)
        // A custom home means no built-in tab, the note rule.
        assertThat(base.copy(customCategoryId = 7L).effectiveBuiltinCategory)
            .isNull()
    }
}
