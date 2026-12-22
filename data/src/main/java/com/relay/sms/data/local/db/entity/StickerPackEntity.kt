/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey
import com.relay.sms.domain.stickers.StickerPackSource

/**
 * Round A (schema v38) — one installed custom sticker pack.
 *
 * The built-in Relay Mix pack is NOT a row here: its artwork
 * ships in the app and the UI builds a synthetic pack for it.
 * The pack id is the random UUID assigned at
 * import (stable per device, the dedup key): installing a pack whose
 * id already exists reports "already installed" instead of duplicating.
 *
 * Files live in `filesDir/sticker_packs/<id>/` (sticker files +
 * `manifest.json`); this row carries metadata only. Sticker Round B
 * mirrors the hub phone's packs to linked devices as PHONE rows.
 */
@Entity(tableName = "sticker_packs")
data class StickerPackEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "author") val author: String?,
    @ColumnInfo(name = "cover_file") val coverFile: String,
    /** [StickerPackSource] name: BUILTIN / IMPORTED / RECEIVED / PHONE. */
    @ColumnInfo(name = "source") val source: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "sticker_count") val stickerCount: Int,
)

/**
 * Round A (schema v38) — one sticker inside a pack. The parent row is
 * deleted with `ForeignKey.CASCADE`, so removing a pack never orphans
 * items; the `(pack_id, sort_order)` index keeps the grid order cheap.
 */
@Entity(
    tableName = "sticker_pack_items",
    primaryKeys = ["pack_id", "file"],
    foreignKeys = [
        androidx.room.ForeignKey(
            entity = StickerPackEntity::class,
            parentColumns = ["id"],
            childColumns = ["pack_id"],
            onDelete = androidx.room.ForeignKey.CASCADE,
        ),
    ],
    indices = [androidx.room.Index(value = ["pack_id", "sort_order"])],
)
data class StickerPackItemEntity(
    @ColumnInfo(name = "pack_id") val packId: String,
    /** File name inside the pack dir, e.g. `0.webp`. Never a path. */
    @ColumnInfo(name = "file") val file: String,
    /** The single emoji mapped to this sticker. */
    @ColumnInfo(name = "emoji") val emoji: String,
    @ColumnInfo(name = "sort_order") val sortOrder: Int,
)
