/*
 * Copyright 2026 Relay Messaging. All rights reserved.
 *
 * This file is proprietary to Relay Messaging and is not licensed under the
 * Apache License 2.0. See LICENSE-RELAY for the terms.
 */

package com.relay.sms.data.local.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One visible built-in Relay announcement in the Relay Official
 * conversation (schema v50). Its own table, deliberately NOT a
 * `conversations` / `messages` row: no address, no thread id, no
 * telephony counterpart — so probing, presence, sending, smart
 * filters, backup and device sync, which all walk those tables, can
 * never see it. The built-in catalog id (`relay-<version>`) is the
 * primary key and the tombstone key. [publishedAt] is the local
 * seed time, not a server date (there is no server).
 */
@Entity(
    tableName = "relay_announcements",
    indices = [Index(value = ["published_at"])],
)
data class RelayAnnouncementEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "title") val title: String,
    @ColumnInfo(name = "body") val body: String,
    @ColumnInfo(name = "published_at") val publishedAt: Long,
    @ColumnInfo(name = "read", defaultValue = "0") val read: Boolean = false,
)

/**
 * A deleted announcement id (schema v50). Deleting the Relay
 * Official conversation tombstones every visible id, so seeding the
 * built-in catalog on the next list open never resurrects what the
 * user deleted. A future app version's announcement has a new id
 * and recreates the conversation on its own.
 */
@Entity(tableName = "relay_announcement_tombstones")
data class RelayAnnouncementTombstoneEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: String,
    @ColumnInfo(name = "deleted_at") val deletedAt: Long,
)

/**
 * Singleton Relay Official conversation state (schema v50, row id
 * 1): the normal-conversation controls — mute, block, and the
 * single category assignment (built-in wire key OR custom category
 * id, mutually exclusive like a note; both null = Personal). The
 * state survives deleting the announcements: a future version's
 * entry recreates the conversation with the same mute/category,
 * and while [blocked] seeding is suppressed entirely (the row
 * stays reachable in the Blocked section for unblocking).
 */
@Entity(tableName = "relay_announcement_state")
data class RelayAnnouncementStateEntity(
    @PrimaryKey @ColumnInfo(name = "id") val id: Int = 1,
    @ColumnInfo(name = "muted", defaultValue = "0") val muted: Boolean = false,
    @ColumnInfo(name = "blocked", defaultValue = "0") val blocked: Boolean = false,
    /** MessageCategory wire key (`personal`, …); null = no explicit built-in. */
    @ColumnInfo(name = "category") val category: String? = null,
    @ColumnInfo(name = "custom_category_id") val customCategoryId: Long? = null,
)
