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
import com.relay.sms.data.local.db.entity.StickerPackEntity
import com.relay.sms.data.local.db.entity.StickerPackItemEntity
import kotlinx.coroutines.flow.Flow

/**
 * Round A (schema v38) — DAO for `sticker_packs` + `sticker_pack_items`.
 *
 * All pack writes go through
 * [com.relay.sms.data.stickers.StickerPackRepositoryImpl] — never call
 * this DAO from the UI layer directly (the dedup check, the file-dir
 * write and the Room insert must land together, and removal must
 * delete rows AND files).
 */
@Dao
interface StickerPackDao {

    /** Every installed pack, newest first. */
    @Query("SELECT * FROM sticker_packs ORDER BY created_at DESC, id ASC")
    fun observeAllPacks(): Flow<List<StickerPackEntity>>

    /** Every item of every pack, for the joined observation below. */
    @Query("SELECT * FROM sticker_pack_items ORDER BY pack_id ASC, sort_order ASC")
    fun observeAllItems(): Flow<List<StickerPackItemEntity>>

    /** One-shot snapshot of every installed pack id, for dedup. */
    @Query("SELECT id FROM sticker_packs")
    suspend fun allPackIds(): List<String>

    @Query("SELECT * FROM sticker_packs WHERE id = :id LIMIT 1")
    suspend fun findPackById(id: String): StickerPackEntity?

    @Query("SELECT * FROM sticker_pack_items WHERE pack_id = :packId ORDER BY sort_order ASC")
    suspend fun itemsForPack(packId: String): List<StickerPackItemEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertPack(pack: StickerPackEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertItems(items: List<StickerPackItemEntity>)

    /**
     * Inserts a pack and its items in one transaction: a half-installed
     * pack (row without items, or items without a row) must never be
     * observable.
     */
    @Transaction
    suspend fun insertPackWithItems(pack: StickerPackEntity, items: List<StickerPackItemEntity>) {
        insertPack(pack)
        insertItems(items)
    }

    /** Deletes the pack row; the items follow via `ForeignKey.CASCADE`. */
    @Query("DELETE FROM sticker_packs WHERE id = :id")
    suspend fun deletePackById(id: String)
}
