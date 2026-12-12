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
import androidx.room.Update
import com.relay.sms.data.local.db.entity.CustomFilterRuleEntity
import kotlinx.coroutines.flow.Flow

/**
 * Relay Pro (schema v48) — the filter-rule table. Split out of
 * [CustomCategoryDao] (Detekt's TooManyFunctions cap, the same
 * reason [CustomCategorySyncDao] exists): rules are their own
 * CRUD plus the wholesale replace the sync mirror uses.
 */
@Dao
interface CustomFilterRuleDao {

    /** Every rule in creation order (the order they are tried in). */
    @Query("SELECT * FROM custom_filter_rules ORDER BY sort_order ASC, id ASC")
    fun observeAll(): Flow<List<CustomFilterRuleEntity>>

    /** The highest sort order in use, or null while no rule exists. */
    @Query("SELECT MAX(sort_order) FROM custom_filter_rules")
    suspend fun maxSortOrder(): Int?

    @Insert
    suspend fun insert(rule: CustomFilterRuleEntity): Long

    @Update
    suspend fun update(rule: CustomFilterRuleEntity)

    @Query("SELECT * FROM custom_filter_rules WHERE id = :id")
    suspend fun findById(id: Long): CustomFilterRuleEntity?

    @Query("DELETE FROM custom_filter_rules WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM custom_filter_rules")
    suspend fun deleteAll()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(rules: List<CustomFilterRuleEntity>)

    /**
     * Wholesale replace in one transaction: the hub applying a
     * linked device's rule set, and the tablet mirroring the hub's.
     * Ids ride along verbatim (they are the keys every device
     * renders); sort orders are rewritten dense in list order.
     */
    @Transaction
    suspend fun replaceAll(rules: List<CustomFilterRuleEntity>) {
        deleteAll()
        insertAll(rules.mapIndexed { index, rule -> rule.copy(sortOrder = index) })
    }
}
