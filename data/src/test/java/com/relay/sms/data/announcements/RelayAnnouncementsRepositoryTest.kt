/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.announcements

import com.google.common.truth.Truth.assertThat
import com.relay.sms.data.local.db.dao.RelayAnnouncementDao
import com.relay.sms.data.local.db.entity.RelayAnnouncementEntity
import com.relay.sms.data.local.db.entity.RelayAnnouncementStateEntity
import com.relay.sms.data.local.db.entity.RelayAnnouncementTombstoneEntity
import com.relay.sms.domain.announcements.RelayAnnouncementCatalog
import com.relay.sms.domain.categories.MessageCategory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/**
 * Relay Official without a database (and without a network — there
 * is none): built-in seeding is idempotent, tombstoned deletions
 * never reappear, a future version's entry recreates the
 * conversation, blocked suppresses seeding while keeping the
 * unblock path, and mute/category behave like a normal
 * conversation's. The fake DAO mirrors the Room semantics that
 * matter (IGNORE inserts keep the stored row, delete tombstones
 * then clears, the state row is a singleton).
 */
class RelayAnnouncementsRepositoryTest {

    private class FakeDao : RelayAnnouncementDao {
        val rows = MutableStateFlow<List<RelayAnnouncementEntity>>(emptyList())
        val tombstones = mutableSetOf<String>()
        val stateFlow = MutableStateFlow<RelayAnnouncementStateEntity?>(null)

        override fun observeAll(): Flow<List<RelayAnnouncementEntity>> = rows
        override suspend fun all(): List<RelayAnnouncementEntity> = rows.value
        override suspend fun tombstonedIds(): List<String> = tombstones.toList()

        override suspend fun insertAll(announcements: List<RelayAnnouncementEntity>) {
            val known = rows.value.map { it.id }.toSet()
            rows.value = (rows.value + announcements.filter { it.id !in known })
                .sortedBy { it.publishedAt }
        }

        override suspend fun insertTombstones(
            tombstones: List<RelayAnnouncementTombstoneEntity>,
        ) {
            this.tombstones += tombstones.map { it.id }
        }

        override suspend fun deleteAllVisible() {
            rows.value = emptyList()
        }

        override suspend fun markAllRead() {
            rows.value = rows.value.map { it.copy(read = true) }
        }

        override fun observeState(): Flow<RelayAnnouncementStateEntity?> = stateFlow

        override suspend fun state(): RelayAnnouncementStateEntity? = stateFlow.value

        override suspend fun upsertState(state: RelayAnnouncementStateEntity) {
            stateFlow.value = state
        }

        override suspend fun deleteConversation(deletedAt: Long) {
            insertTombstones(all().map { RelayAnnouncementTombstoneEntity(it.id, deletedAt) })
            deleteAllVisible()
        }
    }

    private fun entry(id: String) =
        RelayAnnouncementCatalog.Entry(id, "Title $id", "Body $id")

    private fun repository(
        dao: FakeDao,
        catalog: List<RelayAnnouncementCatalog.Entry> = listOf(entry("relay-1.0.0")),
    ): RelayAnnouncementsRepositoryImpl =
        RelayAnnouncementsRepositoryImpl(dao, Dispatchers.Unconfined)
            .also { it.catalog = catalog }

    @Test
    fun `seeding is idempotent and shows the conversation unread`() = runTest {
        val dao = FakeDao()
        val repo = repository(dao)

        repo.seedBuiltInAnnouncements()
        val firstSeedAt = repo.observeAnnouncements().first().single().publishedAt
        repo.seedBuiltInAnnouncements()
        repo.seedBuiltInAnnouncements()

        val announcements = repo.observeAnnouncements().first()
        assertThat(announcements.map { it.id }).containsExactly("relay-1.0.0")
        // Re-seeding keeps the original seed date and read flag.
        assertThat(announcements.single().publishedAt).isEqualTo(firstSeedAt)
        val summary = repo.observeSummary().first()
        assertThat(summary?.preview).isEqualTo("Title relay-1.0.0")
        assertThat(summary?.unreadCount).isEqualTo(1)
        assertThat(summary?.muted).isFalse()
        assertThat(summary?.blocked).isFalse()
        assertThat(summary?.effectiveBuiltinCategory)
            .isEqualTo(MessageCategory.PERSONAL)

        repo.markAllRead()
        repo.seedBuiltInAnnouncements()
        assertThat(repo.observeSummary().first()?.unreadCount).isEqualTo(0)
    }

    @Test
    fun `shipped catalog seeds the 1_0_0 entry`() = runTest {
        val dao = FakeDao()
        val repo = RelayAnnouncementsRepositoryImpl(dao, Dispatchers.Unconfined)

        repo.seedBuiltInAnnouncements()

        assertThat(repo.observeAnnouncements().first().map { it.id })
            .containsExactly("relay-1.0.0")
    }

    @Test
    fun `deleted conversation never reappears, new version recreates it`() = runTest {
        val dao = FakeDao()
        val repo = repository(dao)
        repo.seedBuiltInAnnouncements()

        repo.deleteConversation()
        assertThat(repo.observeSummary().first()).isNull()

        // The catalog still ships relay-1.0.0: it stays deleted.
        repo.seedBuiltInAnnouncements()
        assertThat(repo.observeSummary().first()).isNull()

        // A future app version's entry recreates the conversation,
        // with only itself — the deleted one stays deleted.
        repo.catalog = listOf(entry("relay-1.0.0"), entry("relay-1.1.0"))
        repo.seedBuiltInAnnouncements()
        assertThat(repo.observeAnnouncements().first().map { it.id })
            .containsExactly("relay-1.1.0")
        assertThat(repo.observeSummary().first()?.unreadCount).isEqualTo(1)
    }

    @Test
    fun `mute and category persist across deletion and recreation`() = runTest {
        val dao = FakeDao()
        val repo = repository(dao)
        repo.seedBuiltInAnnouncements()

        repo.setMuted(true)
        repo.setCategory(MessageCategory.OTP, null)
        var summary = repo.observeSummary().first()
        assertThat(summary?.muted).isTrue()
        assertThat(summary?.effectiveBuiltinCategory).isEqualTo(MessageCategory.OTP)
        assertThat(summary?.customCategoryId).isNull()

        // Single assignment: a custom pick clears the built-in.
        repo.setCategory(null, 42L)
        summary = repo.observeSummary().first()
        assertThat(summary?.category).isNull()
        assertThat(summary?.customCategoryId).isEqualTo(42L)
        assertThat(summary?.effectiveBuiltinCategory).isNull()

        // Personal clears both (the default home).
        repo.setCategory(null, null)
        summary = repo.observeSummary().first()
        assertThat(summary?.effectiveBuiltinCategory)
            .isEqualTo(MessageCategory.PERSONAL)

        repo.setMuted(true)
        repo.setCategory(MessageCategory.TRANSACTIONS, null)
        repo.deleteConversation()
        repo.catalog = listOf(entry("relay-1.0.0"), entry("relay-1.1.0"))
        repo.seedBuiltInAnnouncements()
        summary = repo.observeSummary().first()
        assertThat(summary?.muted).isTrue()
        assertThat(summary?.effectiveBuiltinCategory)
            .isEqualTo(MessageCategory.TRANSACTIONS)
    }

    @Test
    fun `blocked hides seeding, keeps the unblock path, unblock reseeds`() = runTest {
        val dao = FakeDao()
        val repo = repository(dao)
        repo.seedBuiltInAnnouncements()

        repo.setBlocked(true)
        var summary = repo.observeSummary().first()
        assertThat(summary?.blocked).isTrue()
        assertThat(summary?.hasAnnouncements).isTrue()

        // Deleted while blocked: no announcements, but the summary
        // stays present so the Blocked section can offer unblock.
        repo.deleteConversation()
        summary = repo.observeSummary().first()
        assertThat(summary?.blocked).isTrue()
        assertThat(summary?.hasAnnouncements).isFalse()

        // A new version arriving while blocked is not seeded.
        repo.catalog = listOf(entry("relay-1.0.0"), entry("relay-1.1.0"))
        repo.seedBuiltInAnnouncements()
        assertThat(repo.observeAnnouncements().first()).isEmpty()
        assertThat(repo.observeSummary().first()?.hasAnnouncements).isFalse()

        // Unblocking reseeds on the next list open (the new entry;
        // the deleted one stays tombstoned).
        repo.setBlocked(false)
        assertThat(repo.observeSummary().first()).isNull()
        repo.seedBuiltInAnnouncements()
        assertThat(repo.observeAnnouncements().first().map { it.id })
            .containsExactly("relay-1.1.0")
        assertThat(repo.observeSummary().first()?.blocked).isFalse()
    }
}
