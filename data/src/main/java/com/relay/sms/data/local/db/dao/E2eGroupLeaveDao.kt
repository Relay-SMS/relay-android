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
import com.relay.sms.data.local.db.entity.E2eGroupLeaveEntity

@Dao
interface E2eGroupLeaveDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: E2eGroupLeaveEntity): Long

    @Query("SELECT * FROM e2e_group_leaves WHERE group_id = :groupId LIMIT 1")
    suspend fun find(groupId: String): E2eGroupLeaveEntity?

    @Query("SELECT EXISTS(SELECT 1 FROM e2e_group_leaves WHERE group_id = :groupId)")
    suspend fun exists(groupId: String): Boolean

    @Query("DELETE FROM e2e_group_leaves WHERE group_id = :groupId")
    suspend fun delete(groupId: String)
}
