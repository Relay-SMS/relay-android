/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.announcements

import com.relay.sms.data.local.db.dao.RelayAnnouncementDao
import com.relay.sms.data.local.db.entity.RelayAnnouncementEntity
import com.relay.sms.data.local.db.entity.RelayAnnouncementStateEntity
import com.relay.sms.di.IoDispatcher
import com.relay.sms.domain.announcements.RelayAnnouncement
import com.relay.sms.domain.announcements.RelayAnnouncementCatalog
import com.relay.sms.domain.announcements.RelayAnnouncementsSummary
import com.relay.sms.domain.categories.MessageCategory
import com.relay.sms.domain.repository.RelayAnnouncementsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Relay Official: the built-in announcement conversation (major
 * features, important improvements and significant announcements
 * only).
 *
 * Privacy shape, by construction: the announcements are compiled
 * into the app ([RelayAnnouncementCatalog]) and seeded locally —
 * there is NO network fetch, no admin feed, no daily check, no
 * account and no identifier; updating the app is how a new
 * announcement arrives. Stored in its own tables, never in
 * `conversations` / `messages`, so no SMS path (probe, presence,
 * send, smart filter, backup, device sync) can touch it. Each
 * Android device keeps its own local copy; nothing syncs.
 *
 * Deleting the conversation tombstones every visible announcement
 * id: deleted announcements never reappear, and a future version's
 * entry recreates the conversation with only the never-deleted
 * items. Mute, block and category state lives in the singleton
 * state row and survives deletion; while blocked, seeding is
 * suppressed.
 *
 * The catalog is a constructor seam (defaulting to the shipped
 * one) so tests can seed a future version's entry without a
 * network or a new app build.
 */
@Singleton
class RelayAnnouncementsRepositoryImpl @Inject constructor(
    private val dao: RelayAnnouncementDao,
    @IoDispatcher private val io: CoroutineDispatcher,
) : RelayAnnouncementsRepository {

    /** Test seam: the catalog this instance seeds from. */
    internal var catalog: List<RelayAnnouncementCatalog.Entry> =
        RelayAnnouncementCatalog.entries

    /** Serializes seeding/state writes: two list opens must not race. */
    private val mutex = Mutex()

    override fun observeAnnouncements(): Flow<List<RelayAnnouncement>> =
        dao.observeAll().map { rows -> rows.map { it.toDomain() } }

    override fun observeSummary(): Flow<RelayAnnouncementsSummary?> =
        combine(observeAnnouncements(), dao.observeState()) { announcements, state ->
            val blocked = state?.blocked == true
            val newest = announcements.maxByOrNull { it.publishedAt }
            when {
                newest != null -> RelayAnnouncementsSummary(
                    lastPublishedAt = newest.publishedAt,
                    preview = newest.title,
                    unreadCount = announcements.count { !it.read },
                    muted = state?.muted == true,
                    blocked = blocked,
                    category = MessageCategory.fromWireKey(state?.category),
                    customCategoryId = state?.customCategoryId,
                )
                // Blocked with nothing visible (deleted while
                // blocked, or a new version suppressed by the
                // block): the summary stays present so the Blocked
                // section row can offer unblocking. Without this
                // the block would be a one-way door.
                blocked -> RelayAnnouncementsSummary(
                    lastPublishedAt = 0L,
                    preview = "",
                    unreadCount = 0,
                    muted = state.muted,
                    blocked = true,
                    category = MessageCategory.fromWireKey(state.category),
                    customCategoryId = state.customCategoryId,
                    hasAnnouncements = false,
                )
                else -> null
            }
        }

    override suspend fun seedBuiltInAnnouncements() {
        mutex.withLock {
            withContext(io) {
                val seedable = RelayAnnouncementCatalog.seedableEntries(
                    tombstonedIds = dao.tombstonedIds().toSet(),
                    blocked = dao.state()?.blocked == true,
                    catalog = catalog,
                )
                if (seedable.isNotEmpty()) {
                    // Stamp the seed time, +1ms per entry so a
                    // fresh install seeding several versions keeps
                    // catalog order (oldest first) in the thread.
                    // IGNORE keeps an existing row's original date
                    // and read flag, so this is idempotent.
                    val now = System.currentTimeMillis()
                    dao.insertAll(
                        seedable.mapIndexed { index, entry ->
                            RelayAnnouncementEntity(
                                id = entry.id,
                                title = entry.title,
                                body = entry.body,
                                publishedAt = now + index,
                            )
                        },
                    )
                }
            }
        }
    }

    override suspend fun markAllRead() {
        withContext(io) { dao.markAllRead() }
    }

    override suspend fun deleteConversation() {
        mutex.withLock {
            withContext(io) { dao.deleteConversation(System.currentTimeMillis()) }
        }
    }

    override suspend fun setMuted(muted: Boolean) {
        updateState { it.copy(muted = muted) }
    }

    override suspend fun setBlocked(blocked: Boolean) {
        updateState { it.copy(blocked = blocked) }
    }

    override suspend fun setCategory(
        category: MessageCategory?,
        customCategoryId: Long?,
    ) {
        // Single assignment, mutually exclusive like a note: a
        // custom pick clears the built-in and vice versa. Both
        // null (Personal, the default home) stores both null.
        updateState {
            if (customCategoryId != null) {
                it.copy(category = null, customCategoryId = customCategoryId)
            } else {
                it.copy(category = category?.wireKey, customCategoryId = null)
            }
        }
    }

    private suspend fun updateState(
        transform: (RelayAnnouncementStateEntity) -> RelayAnnouncementStateEntity,
    ) {
        mutex.withLock {
            withContext(io) {
                dao.upsertState(transform(dao.state() ?: RelayAnnouncementStateEntity()))
            }
        }
    }

    private fun RelayAnnouncementEntity.toDomain(): RelayAnnouncement =
        RelayAnnouncement(
            id = id,
            title = title,
            body = body,
            publishedAt = publishedAt,
            read = read,
        )
}
