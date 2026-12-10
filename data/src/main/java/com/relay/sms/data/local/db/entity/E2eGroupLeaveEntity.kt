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

/** Tombstone for an E2E group that ended by Leave (schema v45). First leave wins. */
@Entity(tableName = "e2e_group_leaves")
data class E2eGroupLeaveEntity(
    @PrimaryKey @ColumnInfo(name = "group_id") val groupId: String,
    @ColumnInfo(name = "leaver_address") val leaverAddress: String,
    @ColumnInfo(name = "members_csv") val membersCsv: String,
    @ColumnInfo(name = "left_at") val leftAt: Long,
)
