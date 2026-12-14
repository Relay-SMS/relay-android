/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.relay.sms.data.local.db.entity.RelayAnnouncementEntity
import com.relay.sms.data.local.db.entity.RelayAnnouncementStateEntity
import com.relay.sms.data.local.db.entity.RelayAnnouncementTombstoneEntity
import kotlinx.coroutines.flow.Flow

/**
 * The Relay Official conversation's tables (schema v50). Only
 * [com.relay.sms.data.announcements.RelayAnnouncementsRepositoryImpl]
 * calls this — the UI goes through the domain repository.
 */
@Dao
interface RelayAnnouncementDao {

    @Query("SELECT * FROM relay_announcements ORDER BY published_at ASC, id ASC")
    fun observeAll(): Flow<List<RelayAnnouncementEntity>>

    @Query("SELECT * FROM relay_announcements ORDER BY published_at ASC, id ASC")
    suspend fun all(): List<RelayAnnouncementEntity>

    @Query("SELECT id FROM relay_announcement_tombstones")
    suspend fun tombstonedIds(): List<String>

    /**
     * Inserts newly seeded built-in announcements. IGNORE, never
     * REPLACE: an already-visible row keeps its local read flag and
     * its original seed date instead of being reset to unread (and
     * re-dated to today) by every list open.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(announcements: List<RelayAnnouncementEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertTombstones(tombstones: List<RelayAnnouncementTombstoneEntity>)

    @Query("DELETE FROM relay_announcements")
    suspend fun deleteAllVisible()

    @Query("UPDATE relay_announcements SET read = 1 WHERE read = 0")
    suspend fun markAllRead()

    @Query("SELECT * FROM relay_announcement_state WHERE id = 1")
    fun observeState(): Flow<RelayAnnouncementStateEntity?>

    @Query("SELECT * FROM relay_announcement_state WHERE id = 1")
    suspend fun state(): RelayAnnouncementStateEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertState(state: RelayAnnouncementStateEntity)

    /**
     * Deletes the conversation atomically: tombstone every visible
     * id, then clear the visible rows — a crash between the two
     * must not leave a deleted announcement able to reappear. The
     * mute/block/category state row is deliberately kept.
     */
    @Transaction
    suspend fun deleteConversation(deletedAt: Long) {
        insertTombstones(all().map { RelayAnnouncementTombstoneEntity(it.id, deletedAt) })
        deleteAllVisible()
    }
}
