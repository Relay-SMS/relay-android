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
import com.relay.sms.data.local.db.entity.PendingMmsDownloadEntity
import com.relay.sms.data.local.db.entity.PendingMmsDownloadState
import kotlinx.coroutines.flow.Flow

/**
 * DAO for [PendingMmsDownloadEntity] — the persisted MMS downloads awaiting
 * (or retrying) retrieval from the carrier. All state decisions live in the
 * retry manager; this DAO only reads and writes rows.
 */
@Dao
interface PendingMmsDownloadDao {

    /** Returns the new row id, or -1 when the dedupe key already exists. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: PendingMmsDownloadEntity): Long

    @Query("SELECT * FROM pending_mms_downloads WHERE id = :id")
    suspend fun byId(id: Long): PendingMmsDownloadEntity?

    @Query("SELECT * FROM pending_mms_downloads WHERE dedupe_key = :dedupeKey")
    suspend fun byDedupeKey(dedupeKey: String): PendingMmsDownloadEntity?

    /** Every live row, oldest first — the bubble matcher reads this. */
    @Query("SELECT * FROM pending_mms_downloads ORDER BY created_at ASC")
    fun observeAll(): Flow<List<PendingMmsDownloadEntity>>

    @Query(
        "UPDATE pending_mms_downloads SET state = :state, attempts = :attempts, " +
            "updated_at = :updatedAt WHERE id = :id",
    )
    suspend fun updateState(
        id: Long,
        state: PendingMmsDownloadState,
        attempts: Int,
        updatedAt: Long,
    )

    /**
     * A repeated WAP push can carry a fresher carrier URL and expiry for the
     * same MMS; the retry must use those, not the stale first ones.
     */
    @Query(
        "UPDATE pending_mms_downloads SET content_location = :contentLocation, " +
            "expiry_at = :expiryAt, updated_at = :updatedAt WHERE id = :id",
    )
    suspend fun updateTarget(
        id: Long,
        contentLocation: String,
        expiryAt: Long,
        updatedAt: Long,
    )

    @Query("DELETE FROM pending_mms_downloads WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** Rows whose carrier expiry has passed; the caller notifies, then deletes. */
    @Query("SELECT * FROM pending_mms_downloads WHERE expiry_at <= :now")
    suspend fun expired(now: Long): List<PendingMmsDownloadEntity>
}
